// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.capture

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Display
import com.balarakesh.handsoff.service.ControlAccessibilityService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Zero-prompt screen capturer built on Android 11+ (`minSdk 30`)
 * [AccessibilityService.takeScreenshot].
 *
 * Benefits over MediaProjection:
 * - Eliminates the "Start recording or casting with HandsOff?" system popup
 * - Does not conflict with Android's built-in screen recorder
 * - Unlocks hands-free wake-word & scheduled background sessions
 * - Automatically respects Android 14+ secure window / sensitive content flags
 */
class AccessibilityScreenCapturer(
    private val service: AccessibilityService,
    private val maxEdge: Int = ScreenCapturer.DEFAULT_MAX_EDGE,
    private val jpegQuality: Int = ScreenCapturer.DEFAULT_JPEG_QUALITY,
    private val onNoAccess: (() -> Unit)? = null,
) : FrameCapturer {

    companion object {
        // Android throttles AccessibilityService.takeScreenshot() to ~333ms; keep headroom.
        const val MIN_SYSTEM_INTERVAL_MS = 380L
        const val DEFAULT_POLL_INTERVAL_MS = 950L
        const val ERROR_BACKOFF_MS = 550L

        internal fun nextAllowedCaptureDelayMs(
            nowMs: Long,
            lastAttemptAtMs: Long,
            backoffUntilMs: Long,
            minSpacingMs: Long = MIN_SYSTEM_INTERVAL_MS,
        ): Long {
            val spacingReadyAt = if (lastAttemptAtMs > 0L) lastAttemptAtMs + minSpacingMs else nowMs
            val earliest = maxOf(nowMs, spacingReadyAt, backoffUntilMs)
            return (earliest - nowMs).coerceAtLeast(0L)
        }

        internal fun shouldBackoffError(errorCode: Int): Boolean =
            errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR ||
                errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT ||
                errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY ||
                errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_WINDOW

        internal fun isNoAccessibilityAccessError(errorCode: Int): Boolean =
            errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS

        private fun sampleLumaFromBitmap(bitmap: Bitmap): IntArray {
            val w = bitmap.width
            val h = bitmap.height
            if (w <= 0 || h <= 0) return IntArray(0)
            val grid = ScreenCapturer.LUMA_GRID
            val out = IntArray(grid * grid)
            var idx = 0
            for (gy in 0 until grid) {
                val y = (((gy + 0.5) / grid) * h).toInt().coerceIn(0, h - 1)
                for (gx in 0 until grid) {
                    val x = (((gx + 0.5) / grid) * w).toInt().coerceIn(0, w - 1)
                    val px = bitmap.getPixel(x, y)
                    val r = (px shr 16) and 0xFF
                    val g = (px shr 8) and 0xFF
                    val b = px and 0xFF
                    out[idx++] = (r * 3 + g * 6 + b) / 10
                }
            }
            return out
        }
    }

    private val thread = HandlerThread("HandsOff-AxCapture").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { command -> handler.post(command) }
    private val encodeLock = Any()
    private val latest = AtomicReference<ScreenCapturer.CapturedFrame?>(null)
    private val pendingFresh = AtomicReference<CompletableDeferred<ScreenCapturer.CapturedFrame?>?>(null)
    private val inFlight = AtomicBoolean(false)
    private val noAccessReported = AtomicBoolean(false)
    private val forcedRetryScheduled = AtomicBoolean(false)

    private var reusableScaled: Bitmap? = null
    private var reusableCanvas: Canvas? = null
    private val filterPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val reusableBaos = ByteArrayOutputStream(24 * 1024)
    private var lastLumaSamples: IntArray? = null

    @Volatile private var closed = false
    @Volatile private var lowBandwidth = false
    @Volatile private var pollIntervalMs = DEFAULT_POLL_INTERVAL_MS
    @Volatile private var lastAttemptAtMs = 0L
    @Volatile private var backoffUntilMs = 0L

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (closed) return
            requestCapture(forced = false)
            handler.postDelayed(this, pollIntervalMs)
        }
    }

    override fun setLowBandwidth(enabled: Boolean) {
        lowBandwidth = enabled
    }

    override fun start(minIntervalMs: Long) {
        if (closed) return
        pollIntervalMs = maxOf(minIntervalMs, DEFAULT_POLL_INTERVAL_MS)
        handler.removeCallbacks(pollRunnable)
        handler.post {
            if (!closed) {
                requestCapture(forced = true)
                handler.postDelayed(pollRunnable, pollIntervalMs)
            }
        }
    }

    // HandsOff (audit2): gated handouts — a stale pre-block frame is never returned.
    private fun blockedNow(): Boolean =
        (service as? ControlAccessibilityService)?.isCurrentPackageBlocked() == true

    override fun latestFrame(): ScreenCapturer.CapturedFrame? {
        if (blockedNow()) {
            latest.set(null)
            return null
        }
        return latest.get()
    }

    override suspend fun captureFreshFrame(
        afterMs: Long,
        timeoutMs: Long,
    ): ScreenCapturer.CapturedFrame? {
        if (blockedNow()) {
            latest.set(null)
            pendingFresh.getAndSet(null)?.complete(null)
            return null
        }
        if (closed) return latestFrame()
        latestFrame()?.let { existing ->
            if (existing.timestampMs >= afterMs) return existing
        }
        val deferred = CompletableDeferred<ScreenCapturer.CapturedFrame?>()
        pendingFresh.getAndSet(deferred)?.complete(null)
        handler.post { requestCapture(forced = true) }
        val fresh = withTimeoutOrNull(timeoutMs) { deferred.await() }
        pendingFresh.compareAndSet(deferred, null)
        return fresh ?: latestFrame()
    }

    private fun requestCapture(forced: Boolean) {
        if (closed) return
        // HandsOff: hard gate — no screenshot is taken on blocked (banking etc.) apps.
        if ((service as? ControlAccessibilityService)?.isCurrentPackageBlocked() == true) {
            latest.set(null)
            pendingFresh.getAndSet(null)?.complete(null)
            return
        }
        val now = System.currentTimeMillis()
        val delayMs = nextAllowedCaptureDelayMs(
            nowMs = now,
            lastAttemptAtMs = lastAttemptAtMs,
            backoffUntilMs = backoffUntilMs,
        )
        if (delayMs > 0L) {
            if (forced && forcedRetryScheduled.compareAndSet(false, true)) {
                handler.postDelayed(
                    {
                        forcedRetryScheduled.set(false)
                        if (!closed) requestCapture(forced = true)
                    },
                    delayMs,
                )
            }
            return
        }
        if (!inFlight.compareAndSet(false, true)) return
        lastAttemptAtMs = now

        val invoked = runCatching {
            service.takeScreenshot(
                Display.DEFAULT_DISPLAY,
                executor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                        try {
                            handleScreenshotSuccess(screenshot, forced)
                        } finally {
                            inFlight.set(false)
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        try {
                            handleScreenshotFailure(errorCode)
                        } finally {
                            inFlight.set(false)
                        }
                    }
                },
            )
            true
        }.getOrElse { err ->
            Log.w("HandsOff", "Accessibility takeScreenshot call failed", err)
            inFlight.set(false)
            backoffUntilMs = System.currentTimeMillis() + ERROR_BACKOFF_MS
            pendingFresh.getAndSet(null)?.complete(latestFrame())
            false
        }
        if (!invoked && pendingFresh.get() != null) {
            pendingFresh.getAndSet(null)?.complete(latestFrame())
        }
    }

    private fun handleScreenshotSuccess(
        screenshot: AccessibilityService.ScreenshotResult,
        forced: Boolean,
    ) {
        val hwBuffer = screenshot.hardwareBuffer
        var hwBitmap: Bitmap? = null
        var swBitmap: Bitmap? = null
        try {
            if (closed) return
            hwBitmap = Bitmap.wrapHardwareBuffer(hwBuffer, screenshot.colorSpace) ?: return
            swBitmap = hwBitmap.copy(Bitmap.Config.ARGB_8888, false) ?: return

            synchronized(encodeLock) {
                if (closed) return
                // HandsOff: re-check after the async capture (app may have changed).
                if ((service as? ControlAccessibilityService)?.isCurrentPackageBlocked() == true) {
                    latest.set(null)
                    pendingFresh.getAndSet(null)?.complete(null)
                    return
                }
                val now = System.currentTimeMillis()
                val samples = sampleLumaFromBitmap(swBitmap)
                val diff = ScreenCapturer.lumaDiffRatio(lastLumaSamples, samples)
                val shouldForce = forced || pendingFresh.get() != null
                if (!shouldForce && latest.get() != null && diff < ScreenCapturer.CHANGE_DIFF_THRESHOLD) {
                    return
                }
                lastLumaSamples = samples

                val useLow = lowBandwidth
                val targetEdge = if (useLow) ScreenCapturer.LOW_BANDWIDTH_MAX_EDGE else maxEdge
                val quality = if (useLow) ScreenCapturer.LOW_BANDWIDTH_JPEG_QUALITY else jpegQuality
                val (tw, th) = ScreenCapturer.scaledDimensions(swBitmap.width, swBitmap.height, targetEdge)
                val target: Bitmap = if (tw < swBitmap.width || th < swBitmap.height) {
                    val scaled = ensureBitmap(reusableScaled, tw, th).also { reusableScaled = it }
                    val canvas = ensureCanvas(scaled)
                    canvas.drawBitmap(
                        swBitmap,
                        Rect(0, 0, swBitmap.width, swBitmap.height),
                        Rect(0, 0, tw, th),
                        filterPaint,
                    )
                    scaled
                } else {
                    swBitmap
                }

                reusableBaos.reset()
                if (target.compress(Bitmap.CompressFormat.JPEG, quality, reusableBaos)) {
                    val frame = ScreenCapturer.CapturedFrame(
                        jpeg = reusableBaos.toByteArray(),
                        width = target.width,
                        height = target.height,
                        timestampMs = now,
                        visualHash = ScreenCapturer.lumaSignatureHash(samples),
                        lowBandwidth = useLow,
                    )
                    // HandsOff (audit2): recheck immediately before storing the encoded frame.
                    if (blockedNow()) {
                        latest.set(null)
                        pendingFresh.getAndSet(null)?.complete(null)
                        return
                    }
                    latest.set(frame)
                    pendingFresh.getAndSet(null)?.complete(frame)
                }
            }
        } catch (e: Exception) {
            Log.w("HandsOff", "Accessibility screenshot encode error", e)
            pendingFresh.getAndSet(null)?.complete(latestFrame())
        } finally {
            runCatching { swBitmap?.let { if (!it.isRecycled) it.recycle() } }
            runCatching { hwBitmap?.let { if (!it.isRecycled) it.recycle() } }
            runCatching { hwBuffer.close() }
        }
    }

    private fun handleScreenshotFailure(errorCode: Int) {
        if (shouldBackoffError(errorCode)) {
            backoffUntilMs = System.currentTimeMillis() + ERROR_BACKOFF_MS
        }
        if (isNoAccessibilityAccessError(errorCode) && noAccessReported.compareAndSet(false, true)) {
            onNoAccess?.invoke()
        }
        Log.d("HandsOff", "Accessibility takeScreenshot failed with code=$errorCode")
        pendingFresh.getAndSet(null)?.complete(latestFrame())
    }

    private fun ensureBitmap(current: Bitmap?, width: Int, height: Int): Bitmap {
        if (current != null && !current.isRecycled && current.width == width && current.height == height) {
            return current
        }
        current?.let { if (!it.isRecycled) it.recycle() }
        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    }

    private fun ensureCanvas(target: Bitmap): Canvas {
        val existing = reusableCanvas
        return if (existing != null) {
            existing.setBitmap(target)
            existing
        } else {
            Canvas(target).also { reusableCanvas = it }
        }
    }

    override fun close() {
        synchronized(encodeLock) {
            if (closed) return
            closed = true
            handler.removeCallbacksAndMessages(null)
            pendingFresh.getAndSet(null)?.complete(null)
            reusableCanvas = null
            reusableScaled?.let { if (!it.isRecycled) it.recycle() }
            reusableScaled = null
            lastLumaSamples = null
        }
        thread.quitSafely()
    }
}
