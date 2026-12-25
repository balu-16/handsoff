// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.routines

import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
import android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
import android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
import android.view.WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.balarakesh.handsoff.accessibility.CoordinateMapper
import com.balarakesh.handsoff.input.SystemGuards
import com.balarakesh.handsoff.overlay.FloatingRecorderPill
import com.balarakesh.handsoff.service.ControlAccessibilityService
import com.balarakesh.handsoff.ui.RoutinesActivity
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure, unit-testable coalescing buffer for recorded user demonstrations.
 * Collapses keystroke-by-keystroke text changes, rapid scrolls, and double-fired taps
 * into crisp, replayable [RoutineStep] entries.
 */
class StepRecorderBuffer {
    private val items = mutableListOf<RoutineStep>()
    private var lastAppPkg: String = ""
    private var lastTapAtMs: Long = 0L
    private var lastTapKey: String = ""
    private var lastTypeAtMs: Long = 0L
    private var lastTypeKey: String = ""
    private var lastScrollAtMs: Long = 0L
    private var lastScrollDir: String = ""

    @Synchronized
    fun recordAppSwitch(packageName: String, appLabel: String): RoutineStep? {
        val pkg = packageName.trim()
        val label = appLabel.trim()
        if (pkg.isEmpty() || label.isEmpty()) return null
        if (pkg == lastAppPkg) return null
        lastAppPkg = pkg
        val step = RoutineStep(
            type = RoutineStepType.OPEN_APP,
            arg1 = label,
            arg2 = pkg,
            delayMs = 550L,
        )
        items += step
        return step
    }

    @Synchronized
    fun recordTap(selector: UiSelector, timestampMs: Long = System.currentTimeMillis()): RoutineStep? {
        val key = "${selector.packageName}|${selector.resourceId}|${selector.text}|${selector.contentDesc}|${selector.normX / 40},${selector.normY / 40}"
        if (key == lastTapKey && abs(timestampMs - lastTapAtMs) < 220L) {
            return null
        }
        lastTapKey = key
        lastTapAtMs = timestampMs
        val step = RoutineStep(
            type = RoutineStepType.TAP_UI,
            arg1 = selector.displayLabel(),
            arg2 = selector.packageName,
            delayMs = 350L,
            selector = selector,
        )
        items += step
        return step
    }

    @Synchronized
    fun recordTextInput(
        selector: UiSelector,
        finalText: String,
        timestampMs: Long = System.currentTimeMillis(),
    ): RoutineStep? {
        val cleaned = finalText.trim()
        if (cleaned.isEmpty()) return null
        val key = "${selector.packageName}|${selector.resourceId}|${selector.parentHint}|${selector.normX / 60},${selector.normY / 60}"
        val step = RoutineStep(
            type = RoutineStepType.TYPE_UI,
            arg1 = cleaned,
            arg2 = selector.packageName,
            delayMs = 250L,
            selector = selector,
        )
        val lastIdx = items.lastIndex
        if (lastIdx >= 0 && items[lastIdx].type == RoutineStepType.TYPE_UI &&
            key == lastTypeKey && abs(timestampMs - lastTypeAtMs) < 6_000L
        ) {
            items[lastIdx] = step
        } else {
            items += step
        }
        lastTypeKey = key
        lastTypeAtMs = timestampMs
        return step
    }

    @Synchronized
    fun recordScroll(
        selector: UiSelector?,
        direction: String,
        timestampMs: Long = System.currentTimeMillis(),
    ): RoutineStep? {
        val dir = if (direction.equals("up", true) || direction.equals("backward", true)) "up" else "down"
        val lastIdx = items.lastIndex
        if (lastIdx >= 0 && items[lastIdx].type == RoutineStepType.SCROLL_UI &&
            dir == lastScrollDir && abs(timestampMs - lastScrollAtMs) < 750L
        ) {
            lastScrollAtMs = timestampMs
            return null
        }
        lastScrollDir = dir
        lastScrollAtMs = timestampMs
        val step = RoutineStep(
            type = RoutineStepType.SCROLL_UI,
            arg1 = dir,
            arg2 = selector?.packageName.orEmpty(),
            delayMs = 300L,
            selector = selector,
        )
        items += step
        return step
    }

    @Synchronized
    fun undoLast(): RoutineStep? = if (items.isNotEmpty()) items.removeAt(items.lastIndex) else null

    @Synchronized
    fun steps(): List<RoutineStep> = items.toList()

    @Synchronized
    fun clear() {
        items.clear()
        lastAppPkg = ""
        lastTapAtMs = 0L
        lastTapKey = ""
        lastTypeAtMs = 0L
        lastTypeKey = ""
        lastScrollAtMs = 0L
        lastScrollDir = ""
    }
}

/**
 * Live "Record by Demonstration" controller attached to [ControlAccessibilityService].
 * Displays a compact floating pill (`● Rec`, counter, Undo, Done), ignores sensitive/password
 * fields and blocked banking packages, and hands clean steps back to [RoutinesActivity].
 */
object RoutineRecorder {
    private val IGNORED_PACKAGES = setOf(
        "com.android.systemui",
        "android",
    )
    private val LAUNCHER_MARKERS = listOf(
        "miui.home", "launcher", "trebuchet", "nexuslauncher", "quickstep", "oneui.home",
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val buffer = StepRecorderBuffer()

    @Volatile
    var isRecording: Boolean = false
        private set

    private var pillView: FloatingRecorderPill? = null
    private var pillParams: WindowManager.LayoutParams? = null
    private var activeService: ControlAccessibilityService? = null
    private var lastScrollY: Int = -1
    private var lastScrollFromIndex: Int = -1

    fun start(service: ControlAccessibilityService) {
        mainHandler.post {
            stopOverlayOnly()
            buffer.clear()
            lastScrollY = -1
            lastScrollFromIndex = -1
            activeService = service
            isRecording = true

            val wm = service.getSystemService(WindowManager::class.java) ?: return@post
            val safeTop = wm.maximumWindowMetrics.windowInsets
                .getInsetsIgnoringVisibility(WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout())
                .top
            val maxY = (wm.maximumWindowMetrics.bounds.height() - (96 * service.resources.displayMetrics.density).roundToInt())
                .coerceAtLeast(safeTop + 20)

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                TYPE_ACCESSIBILITY_OVERLAY,
                FLAG_NOT_FOCUSABLE or FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = safeTop + (10 * service.resources.displayMetrics.density).roundToInt()
                setFitInsetsTypes(0)
                layoutInDisplayCutoutMode = LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }

            val pill = FloatingRecorderPill(
                context = service,
                onDragDeltaY = { dy ->
                    val p = pillParams ?: return@FloatingRecorderPill
                    p.y = (p.y + dy).coerceIn(safeTop + 4, maxY)
                    pillView?.takeIf { it.parent != null }?.let { v ->
                        runCatching { wm.updateViewLayout(v, p) }
                    }
                },
                onUndo = {
                    buffer.undoLast()
                    updatePillUi(service)
                },
                onDone = {
                    finishAndReview(service)
                },
            )
            pillView = pill
            pillParams = params
            runCatching { wm.addView(pill, params) }
        }
    }

    fun stopAndCancel() {
        isRecording = false
        buffer.clear()
        mainHandler.post { stopOverlayOnly() }
    }

    fun onAccessibilityEvent(service: ControlAccessibilityService, event: AccessibilityEvent) {
        if (!isRecording) return
        val pkg = event.packageName?.toString().orEmpty()
        if (pkg.isBlank() || pkg == service.packageName || pkg in IGNORED_PACKAGES) return
        if (SystemGuards.isBlockedPackage(pkg)) return

        val now = System.currentTimeMillis()
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                if (isLauncherPackage(pkg)) return
                val appLabel = resolveAppLabel(service, pkg)
                if (buffer.recordAppSwitch(pkg, appLabel) != null) {
                    updatePillUi(service)
                }
            }
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                val src = runCatching { event.source }.getOrNull() ?: return
                if (src.isPassword || SystemGuards.isSensitiveInputType(src.inputType)) return
                val targetNode = climbToInteractive(src)
                val selector = extractSelector(service, targetNode, pkg, event)
                if (buffer.recordTap(selector, now) != null) {
                    updatePillUi(service)
                }
            }
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                val src = runCatching { event.source }.getOrNull() ?: return
                if (src.isPassword || SystemGuards.isSensitiveInputType(src.inputType)) return
                if (src.isShowingHintText) return
                val rawText = src.text?.toString()?.takeIf { it.isNotBlank() }
                    ?: event.text?.joinToString("") { it?.toString().orEmpty() }.orEmpty()
                if (rawText.isBlank()) return
                val selector = extractSelector(service, src, pkg, event)
                if (buffer.recordTextInput(selector, rawText, now) != null) {
                    updatePillUi(service)
                }
            }
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                val dir = inferScrollDirection(event)
                val src = runCatching { event.source }.getOrNull()
                val selector = if (src != null && !src.isPassword) {
                    extractSelector(service, src, pkg, event)
                } else {
                    UiSelector(packageName = pkg)
                }
                if (buffer.recordScroll(selector, dir, now) != null) {
                    updatePillUi(service)
                }
            }
        }
    }

    private fun inferScrollDirection(event: AccessibilityEvent): String {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            val dy = event.scrollDeltaY
            if (dy != 0) return if (dy > 0) "down" else "up"
        }
        val curY = event.scrollY
        val curIdx = event.fromIndex
        val dir = when {
            curY >= 0 && lastScrollY >= 0 && curY != lastScrollY ->
                if (curY > lastScrollY) "down" else "up"
            curIdx >= 0 && lastScrollFromIndex >= 0 && curIdx != lastScrollFromIndex ->
                if (curIdx > lastScrollFromIndex) "down" else "up"
            else -> "down"
        }
        if (curY >= 0) lastScrollY = curY
        if (curIdx >= 0) lastScrollFromIndex = curIdx
        return dir
    }

    private fun climbToInteractive(node: AccessibilityNodeInfo): AccessibilityNodeInfo {
        var cur: AccessibilityNodeInfo = node
        repeat(4) {
            if (cur.isClickable || cur.isCheckable || cur.isEditable) return cur
            val parent = runCatching { cur.parent }.getOrNull() ?: return cur
            cur = parent
        }
        return cur
    }

    private fun extractSelector(
        service: ControlAccessibilityService,
        node: AccessibilityNodeInfo,
        pkg: String,
        event: AccessibilityEvent,
    ): UiSelector {
        val bounds = Rect()
        runCatching { node.getBoundsInScreen(bounds) }
        val metrics = service.resources.displayMetrics
        val (nx, ny) = if (bounds.width() > 0 && bounds.height() > 0 && metrics.widthPixels > 1 && metrics.heightPixels > 1) {
            CoordinateMapper.screenToNorm1000(
                bounds.centerX(),
                bounds.centerY(),
                metrics.widthPixels,
                metrics.heightPixels,
            )
        } else {
            -1 to -1
        }
        val nodeText = node.text?.toString()?.trim().orEmpty()
            .ifBlank { event.text?.firstOrNull()?.toString()?.trim().orEmpty() }
            .take(64)
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
            .ifBlank { event.contentDescription?.toString()?.trim().orEmpty() }
            .take(64)
        val parent = runCatching { node.parent }.getOrNull()
        val parentHint = listOfNotNull(
            parent?.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() },
            parent?.text?.toString()?.trim()?.takeIf { it.isNotEmpty() },
            parent?.viewIdResourceName?.substringAfterLast('/')?.takeIf { it.isNotEmpty() },
        ).firstOrNull().orEmpty().take(48)

        return UiSelector(
            packageName = pkg,
            resourceId = node.viewIdResourceName.orEmpty(),
            text = nodeText,
            contentDesc = desc,
            className = node.className?.toString().orEmpty(),
            parentHint = parentHint,
            normX = nx,
            normY = ny,
        )
    }

    private fun finishAndReview(service: ControlAccessibilityService) {
        isRecording = false
        val captured = buffer.steps()
        buffer.clear()
        stopOverlayOnly()

        val json = RoutineStep.listToJson(captured)
        val intent = Intent(service, RoutinesActivity::class.java)
            .putExtra(RoutinesActivity.EXTRA_RECORDED_STEPS_JSON, json)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        runCatching { service.startActivity(intent) }
    }

    private fun updatePillUi(context: Context) {
        val current = buffer.steps()
        val isAr = context.resources.configuration.locales[0]?.language == "ar"
        val label = current.lastOrNull()?.describe(isAr).orEmpty()
        mainHandler.post {
            pillView?.update(current.size, label)
        }
    }

    private fun stopOverlayOnly() {
        val svc = activeService
        val v = pillView
        pillView = null
        pillParams = null
        activeService = null
        if (svc != null && v != null && v.parent != null) {
            val wm = svc.getSystemService(WindowManager::class.java)
            runCatching { wm?.removeViewImmediate(v) }
        }
    }

    private fun isLauncherPackage(packageName: String): Boolean {
        val lower = packageName.lowercase()
        return LAUNCHER_MARKERS.any { lower.contains(it) }
    }

    private fun resolveAppLabel(context: Context, packageName: String): String = runCatching {
        val pm = context.packageManager
        val info = pm.getApplicationInfo(packageName, 0)
        pm.getApplicationLabel(info).toString()
    }.getOrDefault(packageName.substringAfterLast('.'))
}
