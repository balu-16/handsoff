// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.input

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.balarakesh.handsoff.overlay.OverlayManager
import com.balarakesh.handsoff.service.ControlAccessibilityService
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

/**
 * Dispatches rootless Android touch gestures (tap, long press, swipe, drag)
 * synchronized with HandsOff's floating cursor overlay.
 */
class GestureDispatcher(
    private val service: ControlAccessibilityService,
    private val screenBounds: Rect,
    private val overlay: OverlayManager,
) {
    private val main = Handler(Looper.getMainLooper())
    private val activeGestures = AtomicInteger(0)

    fun isDispatching(): Boolean = activeGestures.get() > 0

    suspend fun tap(x: Float, y: Float, longPress: Boolean = false): Boolean {
        val clampedX = x.coerceIn(1f, (screenBounds.width() - 2).coerceAtLeast(1).toFloat())
        val clampedY = y.coerceIn(1f, (screenBounds.height() - 2).coerceAtLeast(1).toFloat())
        val duration = if (longPress) 550L else 45L
        main.post { overlay.point(clampedX, clampedY, press = true, travelMs = 65L) }
        val stroke = StrokeDescription(pathAt(clampedX, clampedY), 0L, duration)
        return dispatchStroke(stroke)
    }

    suspend fun swipe(fromX: Float, fromY: Float, toX: Float, toY: Float, durationMs: Long = 200L): Boolean {
        val maxX = (screenBounds.width() - 2).coerceAtLeast(1).toFloat()
        val maxY = (screenBounds.height() - 2).coerceAtLeast(1).toFloat()
        val sx = fromX.coerceIn(1f, maxX)
        val sy = fromY.coerceIn(1f, maxY)
        val ex = toX.coerceIn(1f, maxX)
        val ey = toY.coerceIn(1f, maxY)
        val clampedDuration = durationMs.coerceIn(80L, 1200L)
        main.post { overlay.drag(sx, sy, ex, ey, clampedDuration) }
        val path = pathAt(sx, sy).apply { lineTo(ex, ey) }
        return dispatchStroke(StrokeDescription(path, 0L, clampedDuration))
    }

    fun moveCursorOnly(x: Float, y: Float) {
        val cx = x.coerceIn(1f, (screenBounds.width() - 2).coerceAtLeast(1).toFloat())
        val cy = y.coerceIn(1f, (screenBounds.height() - 2).coerceAtLeast(1).toFloat())
        main.post { overlay.point(cx, cy, press = false) }
    }

    private fun pathAt(x: Float, y: Float) = Path().apply { moveTo(x, y) }

    private suspend fun dispatchStroke(stroke: StrokeDescription): Boolean =
        suspendCancellableCoroutine { cont ->
            main.post {
                val finished = AtomicBoolean(false)
                fun release() {
                    if (finished.compareAndSet(false, true)) {
                        activeGestures.updateAndGet { cur -> (cur - 1).coerceAtLeast(0) }
                    }
                }
                val gesture = GestureDescription.Builder().addStroke(stroke).build()
                val callback = object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(description: GestureDescription) {
                        release()
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onCancelled(description: GestureDescription) {
                        release()
                        if (cont.isActive) cont.resume(false)
                    }
                }
                activeGestures.incrementAndGet()
                val accepted = try {
                    service.dispatchGesture(gesture, callback, main)
                } catch (e: RuntimeException) {
                    Log.w("HandsOff", "Gesture dispatch failed", e)
                    false
                }
                if (!accepted) {
                    release()
                    if (cont.isActive) cont.resume(false)
                }
            }
        }
}
