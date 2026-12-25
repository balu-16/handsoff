// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.copilot

import android.content.Context
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.balarakesh.handsoff.accessibility.UiTreeExtractor
import com.balarakesh.handsoff.capture.AccessibilityScreenCapturer
import com.balarakesh.handsoff.input.SystemGuards
import com.balarakesh.handsoff.service.AgentForegroundService
import com.balarakesh.handsoff.service.ControlAccessibilityService

/**
 * Captures password-redacted text & shares the active live session's screen frame
 * channel so Screen HandsOff never fights HandsOff Live for screen capture.
 */
object CopilotScreenReader {
    private const val MAX_VISITED_NODES = 450
    private const val MAX_TEXT_CHARS = 6_000
    private const val TEXT_FIRST_MIN_CHARS = 180

    private val VISUAL_KEYWORDS = listOf(
        "image", "photo", "picture", "screenshot", "chart", "graph", "logo",
        "color", "colour", "design", "icon", "meme", "diagram", "describe",
        "صورة", "صور", "صوره", "رسم", "لون", "شعار", "مخطط", "انفوجرافيك", "شاشة",
    )

    private val LAUNCHER_MARKERS = listOf(
        "miui.home", "launcher", "trebuchet", "nexuslauncher", "quickstep", "oneui.home",
    )

    private val WEBVIEW_OR_VISUAL_APPS = listOf(
        "com.google.android.gm", "outlook", "yahoo.mobile.client.android.mail",
        "chrome", "firefox", "browser", "emmx", "webview",
        "youtube", "instagram", "twitter", "maps", "photos", "gallery",
    )

    /**
     * Pure Text-First vs Vision router: avoids uploading screenshots for simple
     * text chats while always attaching a screenshot for WebView/email/visual apps
     * (like Gmail) whose rich body text often lives inside HTML WebViews.
     */
    fun shouldAttachScreenshot(
        readableText: String,
        customPrompt: String = "",
        packageName: String = "",
    ): Boolean {
        val pkgLower = packageName.trim().lowercase()
        if (pkgLower.isNotEmpty() && WEBVIEW_OR_VISUAL_APPS.any { pkgLower.contains(it) }) {
            return true
        }
        if (readableText.trim().length < TEXT_FIRST_MIN_CHARS) return true
        val lower = customPrompt.trim().lowercase()
        if (lower.isEmpty()) return false
        return VISUAL_KEYWORDS.any { lower.contains(it) }
    }

    internal fun isLauncherPackage(packageName: String): Boolean {
        val lower = packageName.lowercase()
        return LAUNCHER_MARKERS.any { lower.contains(it) }
    }

    fun findUnderlyingTarget(
        context: Context,
        service: ControlAccessibilityService,
    ): ControlAccessibilityService.TargetWindow? {
        val win = findUnderlyingWindowRoot(context, service) ?: return null
        val pkg = win.first
        if (pkg.isBlank() || SystemGuards.isBlockedPackage(pkg)) return null
        return ControlAccessibilityService.TargetWindow(
            windowId = win.second.windowId,
            appPackage = pkg,
        )
    }

    fun captureUnderlyingSnapshot(
        context: Context,
        service: ControlAccessibilityService?,
    ): ScreenSnapshot {
        val now = System.currentTimeMillis()
        // Grab the live session's latest frame immediately (0ms, single shared channel)
        // BEFORE Screen HandsOff renders over the underlying app.
        val sharedLiveFrame = AgentForegroundService.latestLiveFrameJpeg()
        if (service == null) {
            return ScreenSnapshot(
                capturedAtMs = now,
                preCapturedJpeg = sharedLiveFrame,
            )
        }
        val winPair = findUnderlyingWindowRoot(context, service)
            ?: return ScreenSnapshot(
                capturedAtMs = now,
                preCapturedJpeg = sharedLiveFrame,
            )
        val pkg = winPair.first
        val root = winPair.second
        val appLabel = resolveAppLabel(context, pkg)

        if (SystemGuards.isBlockedPackage(pkg)) {
            return ScreenSnapshot(
                packageName = pkg,
                appLabel = appLabel,
                blockedBySafety = true,
                capturedAtMs = now,
                preCapturedJpeg = null,
            )
        }

        val lines = ArrayList<String>(64)
        var totalChars = 0
        var lastLine = ""
        var hasEditable = false
        var visited = 0

        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty() && visited < MAX_VISITED_NODES && totalChars < MAX_TEXT_CHARS) {
            val node = queue.removeFirst()
            visited++
            if (!node.isVisibleToUser) continue
            if (node.isPassword || SystemGuards.isSensitiveInputType(node.inputType)) continue
            if (node.isEditable) hasEditable = true

            val rawText = node.text?.toString()?.trim().orEmpty()
            val rawDesc = node.contentDescription?.toString()?.trim().orEmpty()
            val candidate = when {
                rawText.isNotEmpty() && rawDesc.isNotEmpty() && !rawText.equals(rawDesc, ignoreCase = true) ->
                    if (rawText.length >= rawDesc.length) rawText else rawDesc
                rawText.isNotEmpty() -> rawText
                else -> rawDesc
            }
            if (candidate.length >= 2 && candidate != lastLine) {
                val clipped = candidate.take(500)
                lines += clipped
                totalChars += clipped.length + 1
                lastLine = candidate
            }

            val childCount = node.childCount
            for (i in 0 until childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }

        val metrics = context.resources.displayMetrics
        val uiSummary = runCatching {
            val els = UiTreeExtractor.extract(root, metrics.widthPixels, metrics.heightPixels)
            UiTreeExtractor.formatTable(els, metrics.widthPixels, metrics.heightPixels)
        }.getOrDefault("")

        return ScreenSnapshot(
            packageName = pkg,
            appLabel = appLabel,
            readableText = lines.joinToString("\n").take(MAX_TEXT_CHARS),
            uiSummary = uiSummary,
            hasEditableField = hasEditable,
            blockedBySafety = false,
            capturedAtMs = now,
            preCapturedJpeg = sharedLiveFrame,
        )
    }

    /**
     * Unified single-channel screenshot resolver:
     * 1. Reuses [ScreenSnapshot.preCapturedJpeg] grabbed before Screen HandsOff opened (0ms).
     * 2. Reuses [AgentForegroundService]'s active live capturer when HandsOff is running.
     * 3. Only opens a one-shot [AccessibilityScreenCapturer] when no live session is active.
     */
    suspend fun captureBestJpeg(
        snapshot: ScreenSnapshot,
        service: ControlAccessibilityService?,
    ): ByteArray? {
        // HandsOff (audit2): safety-blocked snapshots never contribute a frame.
        if (snapshot.blockedBySafety) return null
        if (snapshot.preCapturedJpeg != null && snapshot.preCapturedJpeg.isNotEmpty()) {
            return snapshot.preCapturedJpeg
        }
        if (AgentForegroundService.active != null) {
            AgentForegroundService.captureSharedFrameJpeg()?.let { return it }
        }
        if (service == null) return null
        return captureOneShotJpeg(service)
    }

    suspend fun captureOneShotJpeg(service: ControlAccessibilityService): ByteArray? {
        if (!service.canTakeScreenshotNow()) return null
        val capturer = AccessibilityScreenCapturer(
            service = service,
            maxEdge = 896,
            jpegQuality = 72,
        )
        return try {
            capturer.captureFreshFrame(afterMs = 0L, timeoutMs = 2_500L)?.jpeg
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { capturer.close() }
        }
    }

    private fun findUnderlyingWindowRoot(
        context: Context,
        service: ControlAccessibilityService,
    ): Pair<String, AccessibilityNodeInfo>? {
        val ownPkg = context.packageName
        val windows = runCatching { service.windows }.getOrNull().orEmpty()
        var bestApp: Pair<String, AccessibilityNodeInfo>? = null
        var bestAppScore = Int.MIN_VALUE
        var bestLauncher: Pair<String, AccessibilityNodeInfo>? = null
        var bestLauncherScore = Int.MIN_VALUE

        for (w in windows) {
            if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val root = runCatching { w.root }.getOrNull() ?: continue
            val pkg = root.packageName?.toString().orEmpty()
            if (pkg.isBlank() || pkg == ownPkg) continue
            val score = (if (w.isActive) 100 else 0) +
                (if (w.isFocused) 50 else 0) +
                w.layer
            if (isLauncherPackage(pkg)) {
                if (score > bestLauncherScore) {
                    bestLauncherScore = score
                    bestLauncher = pkg to root
                }
            } else if (score > bestAppScore) {
                bestAppScore = score
                bestApp = pkg to root
            }
        }
        if (bestApp != null) return bestApp
        if (bestLauncher != null) return bestLauncher

        val fallbackRoot = runCatching { service.currentRootNode() }.getOrNull() ?: return null
        val fallbackPkg = fallbackRoot.packageName?.toString().orEmpty()
        if (fallbackPkg.isBlank() || fallbackPkg == ownPkg) return null
        return fallbackPkg to fallbackRoot
    }

    private fun resolveAppLabel(context: Context, packageName: String): String = runCatching {
        val pm = context.packageManager
        val info = pm.getApplicationInfo(packageName, 0)
        pm.getApplicationLabel(info).toString()
    }.getOrDefault(packageName.substringAfterLast('.'))
}
