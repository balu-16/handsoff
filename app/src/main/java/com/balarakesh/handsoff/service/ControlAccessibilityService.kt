// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.InputMethod
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.EditorInfo
import androidx.annotation.RequiresApi
import com.balarakesh.handsoff.agent.AppLauncher
import com.balarakesh.handsoff.input.SystemGuards
import com.balarakesh.handsoff.routines.RoutineRecorder
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicLong

/**
 * HandsOff's rootless Android Accessibility and IME bridge service.
 * Tracks the active non-sensitive app window, blocks password/system surfaces,
 * detects human touch takeover immediately, and manages session end notices.
 *
 * Supports Android 11–16 (API 30–36): uses Android 13+'s Accessibility InputMethod
 * bridge when running on API 33+ and falls back cleanly on Android 11–12.
 */
class ControlAccessibilityService : AccessibilityService() {
    data class TargetWindow(
        val windowId: Int,
        val appPackage: String,
        val inputType: Int = 0,
    )

    companion object {
        @Volatile
        var instance: ControlAccessibilityService? = null
            private set

        private val statusListeners = CopyOnWriteArraySet<() -> Unit>()

        fun addStatusListener(listener: () -> Unit) {
            statusListeners.add(listener)
        }

        fun removeStatusListener(listener: () -> Unit) {
            statusListeners.remove(listener)
        }

        private fun notifyStatusChanged() {
            statusListeners.forEach { listener -> runCatching { listener() } }
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var endNoticeView: View? = null
    private val endNoticeRemover = Runnable { dismissEndAlert() }

    @Volatile
    private var focusedPackage: String? = null

    @Volatile
    private var focusedInputInfo: EditorInfo? = null

    // Stored as Any? so ART on Android 11–12 (API 30–32) never resolves the API 33 InputMethod class.
    @Volatile
    private var inputBridge: Any? = null

    private val uiRevisionCounter = AtomicLong(0L)
    private val uiRevisionFlow = MutableStateFlow(0L)

    fun currentUiRevision(): Long = uiRevisionCounter.get()

    /**
     * Returns true when Android has loaded `CAPABILITY_CAN_TAKE_SCREENSHOT` for this service.
     * Guards upgrades from older builds on OEMs that defer capability refresh until rebind.
     */
    fun canTakeScreenshotNow(): Boolean = runCatching {
        val info = serviceInfo ?: return@runCatching false
        (info.capabilities and android.accessibilityservice.AccessibilityServiceInfo.CAPABILITY_CAN_TAKE_SCREENSHOT) != 0
    }.getOrDefault(false)

    /**
     * Waits for an Accessibility window/content revision newer than [sinceRevision]
     * (and optionally a foreground package transition away from [expectPackageChangeFrom]),
     * then waits [minSettleMs] for the compositor to finish painting before capture.
     */
    suspend fun awaitUiSettle(
        sinceRevision: Long,
        expectPackageChangeFrom: String? = null,
        minSettleMs: Long = 70L,
        maxWaitMs: Long = 360L,
    ): Boolean {
        val changed = withTimeoutOrNull(maxWaitMs) {
            uiRevisionFlow.first { rev ->
                if (rev <= sinceRevision) return@first false
                if (expectPackageChangeFrom == null) return@first true
                val currentPkg = focusedPackage ?: currentTarget()?.appPackage
                currentPkg != null && currentPkg != expectPackageChangeFrom
            }
            true
        } ?: false
        if (changed && minSettleMs > 0L) {
            delay(minSettleMs)
        }
        return changed
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        runCatching { KeepAliveService.sync(applicationContext) }
        runCatching { AppLauncher.warmCacheAsync(applicationContext) }
        notifyStatusChanged()
    }

    override fun onRebind(intent: Intent?) {
        super.onRebind(intent)
        instance = this
        runCatching { KeepAliveService.sync(applicationContext) }
        notifyStatusChanged()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        clearBinding()
        dismissEndAlert()
        if (instance === this) instance = null
        notifyStatusChanged()
        return true
    }

    override fun onDestroy() {
        clearBinding()
        dismissEndAlert()
        if (instance === this) instance = null
        notifyStatusChanged()
        super.onDestroy()
    }

    override fun onInterrupt() {
        AgentForegroundService.active?.onHumanTouchTakeover()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return
        if (RoutineRecorder.isRecording) {
            RoutineRecorder.onAccessibilityEvent(this, event)
        }
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOWS_CHANGED,
            -> {
                val pkg = event.packageName?.toString()
                if (!pkg.isNullOrBlank()) focusedPackage = pkg
                uiRevisionFlow.value = uiRevisionCounter.incrementAndGet()
                AgentForegroundService.active?.onWindowStateChanged()
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                uiRevisionFlow.value = uiRevisionCounter.incrementAndGet()
            }
            AccessibilityEvent.TYPE_TOUCH_INTERACTION_START -> {
                AgentForegroundService.active?.onHumanTouchTakeover()
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    override fun onCreateInputMethod(): InputMethod =
        Api33ImeHelper.create(
            service = this,
            onStart = { focusedInputInfo = it },
            onFinish = { focusedInputInfo = null },
        ).also { inputBridge = it }

    fun activeEditorInfo(target: TargetWindow): EditorInfo? {
        val info = focusedInputInfo ?: return null
        if (SystemGuards.isSensitiveInputType(info.inputType)) return null
        if (info.packageName != null && info.packageName != target.appPackage) return null
        return info
    }

    fun commitImeText(target: TargetWindow, text: String, pressEnter: Boolean): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        val editor = activeEditorInfo(target) ?: return false
        val bridge = inputBridge ?: return false
        return Api33ImeHelper.commitText(bridge, editor, text, pressEnter)
    }

    fun performImeKey(target: TargetWindow, normalizedKey: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        val editor = activeEditorInfo(target) ?: return false
        val bridge = inputBridge ?: return false
        return Api33ImeHelper.performKey(bridge, editor, normalizedKey)
    }

    fun clearBinding() {
        focusedInputInfo = null
    }

    fun keepEndPill(pill: View, durationMs: Long) {
        dismissEndAlert()
        endNoticeView = pill
        handler.postDelayed(endNoticeRemover, durationMs)
    }

    fun dismissEndAlert() {
        handler.removeCallbacks(endNoticeRemover)
        val view = endNoticeView ?: return
        endNoticeView = null
        if (view.parent != null) {
            runCatching { getSystemService(WindowManager::class.java)?.removeViewImmediate(view) }
        }
    }

    fun currentTarget(): TargetWindow? {
        if (instance !== this) return null
        val activeWindow = windows.firstOrNull { it.isFocused || it.isActive }
            ?: return null
        val root = activeWindow.root
        val pkg = root?.packageName?.toString() ?: focusedPackage ?: return null
        if (pkg == packageName) return null
        if (!SystemGuards.isNavigationAllowed(activeWindow.type, pkg, root)) return null

        val inputNode = root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (inputNode != null && (inputNode.isPassword || SystemGuards.isSensitiveInputType(inputNode.inputType))) {
            return null
        }
        return TargetWindow(
            windowId = activeWindow.id,
            appPackage = pkg,
            inputType = inputNode?.inputType ?: 0,
        )
    }

    // HandsOff: true when the focused/active app is a blocked package (banking,
    // password, installer, permission, keyguard...). Capture paths check this and
    // refuse to produce frames the agent could send to a provider.
    fun isCurrentPackageBlocked(): Boolean {
        // HandsOff: blocked only when the focused app window itself is a blocked
        // package. Indeterminate foreground (transitions) does not starve capture.
        if (instance !== this) return false
        val appWin = windows.firstOrNull {
            (it.isFocused || it.isActive) && it.type == AccessibilityWindowInfo.TYPE_APPLICATION
        } ?: return false
        val pkg = appWin.root?.packageName?.toString() ?: return false
        return SystemGuards.isBlockedPackage(pkg)
    }

    fun currentRootNode(): AccessibilityNodeInfo? {
        if (instance !== this) return null
        // HandsOff: never hand a blocked (e.g. banking) app's UI tree to callers.
        if (isCurrentPackageBlocked()) return null
        val appWin = windows.firstOrNull {
            (it.isFocused || it.isActive) && it.type == AccessibilityWindowInfo.TYPE_APPLICATION
        }
        val fallback = rootInActiveWindow
        // HandsOff (audit2): the fallback root is package-checked too.
        if (fallback != null && SystemGuards.isBlockedPackage(fallback.packageName?.toString())) return null
        return appWin?.root ?: fallback
    }

    /**
     * Isolated API 33+ helper class so Android 11–12 ART never verifies InputMethod symbols.
     */
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private object Api33ImeHelper {
        fun create(
            service: AccessibilityService,
            onStart: (EditorInfo) -> Unit,
            onFinish: () -> Unit,
        ): InputMethod = object : InputMethod(service) {
            override fun onStartInput(attribute: EditorInfo, restarting: Boolean) {
                super.onStartInput(attribute, restarting)
                onStart(attribute)
            }

            override fun onFinishInput() {
                onFinish()
                super.onFinishInput()
            }
        }

        fun commitText(bridge: Any, editor: EditorInfo, text: String, pressEnter: Boolean): Boolean {
            val conn = (bridge as? InputMethod)?.currentInputConnection ?: return false
            conn.commitText(text, 1, null)
            if (pressEnter) {
                dispatchEnter(conn, editor)
            }
            return true
        }

        fun performKey(bridge: Any, editor: EditorInfo, normalizedKey: String): Boolean {
            val conn = (bridge as? InputMethod)?.currentInputConnection ?: return false
            return when (normalizedKey) {
                "enter", "return", "submit", "search" -> dispatchEnter(conn, editor)
                "backspace", "delete" -> {
                    conn.deleteSurroundingText(1, 0)
                    true
                }
                "tab" -> sendKeyPair(conn, KeyEvent.KEYCODE_TAB)
                "space" -> {
                    conn.commitText(" ", 1, null)
                    true
                }
                else -> false
            }
        }

        private fun dispatchEnter(
            conn: InputMethod.AccessibilityInputConnection,
            editor: EditorInfo,
        ): Boolean {
            val action = editor.imeOptions and EditorInfo.IME_MASK_ACTION
            if (action != EditorInfo.IME_ACTION_NONE && action != EditorInfo.IME_ACTION_UNSPECIFIED) {
                conn.performEditorAction(action)
                return true
            }
            return sendKeyPair(conn, KeyEvent.KEYCODE_ENTER)
        }

        private fun sendKeyPair(
            conn: InputMethod.AccessibilityInputConnection,
            keyCode: Int,
        ): Boolean {
            conn.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            conn.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
            return true
        }
    }
}
