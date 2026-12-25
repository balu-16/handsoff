// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.overlay

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.CornerPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import com.balarakesh.handsoff.R
import kotlin.math.abs
import kotlin.math.sin

/**
 * HandsOff's floating glider cursor that docks cleanly inside [FloatingHudPill]'s left
 * circular socket, syncs its accent color and tap ripple smoothly with the active session
 * state, launches smoothly to targets on taps/swipes, and flies back into the pill when idle.
 */
internal class PointerView(context: Context) : FrameLayout(context) {
    companion object {
        // Patient idle delay so consecutive actions glide target-to-target instead of yo-yoing back.
        internal const val IDLE_PARK_DELAY_MS = 3200L
        internal const val TIP_OFFSET_DP = 12f
        internal const val GLIDER_CENTER_X_DP = 21.5f
        internal const val GLIDER_CENTER_Y_DP = 22.0f
        internal const val DOCK_SCALE = 0.62f

        internal fun computeDockedViewOrigin(
            slotCenterX: Float,
            slotCenterY: Float,
            density: Float,
        ): Pair<Float, Float> {
            return (slotCenterX - GLIDER_CENTER_X_DP * density) to
                (slotCenterY - GLIDER_CENTER_Y_DP * density)
        }

        internal fun computeDockPosition(
            screenWidth: Int,
            @Suppress("UNUSED_PARAMETER") screenHeight: Int,
            density: Float,
            safeTopPx: Int = (36f * density).toInt(),
        ): Pair<Float, Float> {
            // Fallback top-center pill slot position used only before FloatingHudPill measures.
            val x = (screenWidth * 0.5f - 76f * density).coerceAtLeast(24f * density)
            val y = (safeTopPx + 29f * density).coerceAtLeast(24f * density)
            return x to y
        }
    }

    private val density = resources.displayMetrics.density
    private val mainHandler = Handler(Looper.getMainLooper())
    private val fluidEase = PathInterpolator(0.22f, 1f, 0.36f, 1f)
    private val cursorCanvas = GliderCanvas(context)
    private val greetingChip = BannerView(context, displayDurationMs = 4500L, compact = true)
    private val selfLoc = IntArray(2)

    private var safeTopPx = (36f * density).toInt()
    private var dockCenterX = 0f
    private var dockCenterY = 0f
    private var hasMeasuredDock = false
    private var anchorX = 0f
    private var anchorY = 0f
    private var active = false
    private var busy = false
    private var parked = true
    private var returningToDock = false
    private var breathePhase = 0f

    private val parkRunnable = Runnable {
        if (active) parkAtDock(animate = true)
    }

    private val breatheAnim = ValueAnimator.ofFloat(0f, (Math.PI * 2.0).toFloat()).apply {
        duration = 2400L
        repeatCount = ValueAnimator.INFINITE
        addUpdateListener {
            breathePhase = it.animatedValue as Float
            if (active && parked && !returningToDock) {
                val pulse = DOCK_SCALE * (1f + 0.04f + 0.04f * sin(breathePhase.toDouble()).toFloat())
                cursorCanvas.scaleX = pulse
                cursorCanvas.scaleY = pulse
            }
        }
    }

    init {
        clipChildren = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        cursorCanvas.pivotX = GLIDER_CENTER_X_DP * density
        cursorCanvas.pivotY = GLIDER_CENTER_Y_DP * density
        addView(cursorCanvas, LayoutParams((72 * density).toInt(), (72 * density).toInt()))
        addView(
            greetingChip,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL),
        )
        cursorCanvas.visibility = View.INVISIBLE
    }

    fun setSafeTop(topPx: Int) {
        safeTopPx = topPx
    }

    fun setDockTarget(screenX: Float, screenY: Float) {
        if (isAttachedToWindow) {
            getLocationOnScreen(selfLoc)
        } else {
            selfLoc[0] = 0
            selfLoc[1] = 0
        }
        dockCenterX = screenX - selfLoc[0]
        dockCenterY = screenY - selfLoc[1]
        hasMeasuredDock = true

        if (active && parked && !returningToDock) {
            val (originX, originY) = computeDockedViewOrigin(dockCenterX, dockCenterY, density)
            anchorX = originX
            anchorY = originY
            val shifted = abs(cursorCanvas.x - originX) > 1f || abs(cursorCanvas.y - originY) > 1f
            if (cursorCanvas.visibility == View.VISIBLE && ValueAnimator.areAnimatorsEnabled() && shifted) {
                breatheAnim.cancel()
                cursorCanvas.animate().cancel()
                cursorCanvas.animate()
                    .x(originX)
                    .y(originY)
                    .scaleX(DOCK_SCALE)
                    .scaleY(DOCK_SCALE)
                    .alpha(1f)
                    .setDuration(140L)
                    .setInterpolator(fluidEase)
                    .withEndAction {
                        if (active && parked && !returningToDock) startBreatheIfIdle()
                    }
                    .start()
            } else {
                cursorCanvas.x = originX
                cursorCanvas.y = originY
                cursorCanvas.scaleX = DOCK_SCALE
                cursorCanvas.scaleY = DOCK_SCALE
            }
        } else if (active && returningToDock) {
            parkAtDock(animate = true)
        }
    }

    fun setAccentColor(color: Int) {
        cursorCanvas.setAccentColor(color)
    }

    fun connecting() {
        active = true
        parkAtDock(animate = false)
        cursorCanvas.visibility = View.VISIBLE
        cursorCanvas.alpha = 1f
    }

    fun finishConnecting() {
        cursorCanvas.alpha = 1f
    }

    fun greet() {
        finishConnecting()
        parkAtDock(animate = false)
        val (_, cy) = currentDockCenter()
        greetingChip.y = (cy + 26f * density).coerceAtLeast(64f * density)
        greetingChip.show(context.getString(R.string.voice_greeting))
    }

    fun dismissGreeting() {
        greetingChip.dismiss()
    }

    fun targetChanged(available: Boolean) {
        if (!available) {
            dismissGreeting()
            // Keep the glider docked visibly inside FloatingHudPill across transient window switches.
            if (active && (!parked || returningToDock)) {
                parkAtDock(animate = true)
            }
        } else {
            active = true
            cursorCanvas.visibility = View.VISIBLE
            startBreatheIfIdle()
        }
    }

    fun hide() {
        active = false
        busy = false
        returningToDock = false
        mainHandler.removeCallbacks(parkRunnable)
        breatheAnim.cancel()
        cursorCanvas.animate().cancel()
        cursorCanvas.cancelAnimators()
        cursorCanvas.visibility = View.INVISIBLE
        greetingChip.dismiss()
    }

    /**
     * Marks whether the agent is actively executing a tool call / multi-step turn.
     * While busy, idle parking is suppressed so the cursor never rushes back mid-task.
     */
    fun setBusy(isBusy: Boolean) {
        busy = isBusy
        if (isBusy) {
            mainHandler.removeCallbacks(parkRunnable)
        } else if (active && !parked && !returningToDock) {
            scheduleIdlePark(IDLE_PARK_DELAY_MS)
        }
    }

    /** Immediately yields the screen back to the user and glides politely into the pill. */
    fun returnToDockNow() {
        busy = false
        mainHandler.removeCallbacks(parkRunnable)
        if (active && (!parked || returningToDock)) {
            parkAtDock(animate = true)
        }
    }

    fun point(x: Float, y: Float, press: Boolean, travelMs: Long = 110L) {
        dismissGreeting()
        mainHandler.removeCallbacks(parkRunnable)
        breatheAnim.cancel()
        cursorCanvas.animate().cancel()
        cursorCanvas.translationY = 0f

        val launchingFromDock = parked
        active = true
        returningToDock = false
        if (parked) {
            parked = false
        }
        anchorX = x - TIP_OFFSET_DP * density
        anchorY = y - TIP_OFFSET_DP * density
        val dur = if (launchingFromDock) {
            maxOf(travelMs, 240L).coerceIn(180L, 480L)
        } else {
            travelMs.coerceIn(70L, 480L)
        }
        cursorCanvas.visibility = View.VISIBLE
        cursorCanvas.alpha = 1f
        if (press && !launchingFromDock) {
            cursorCanvas.triggerRipple()
        }
        cursorCanvas.animate()
            .x(anchorX)
            .y(anchorY)
            .scaleX(1f)
            .scaleY(1f)
            .alpha(1f)
            .setDuration(dur)
            .setInterpolator(fluidEase)
            .withEndAction {
                if (active && press && launchingFromDock) {
                    cursorCanvas.triggerRipple()
                }
            }
            .start()
        scheduleIdlePark(dur + IDLE_PARK_DELAY_MS)
    }

    fun drag(fromX: Float, fromY: Float, toX: Float, toY: Float, durationMs: Long = 200L) {
        dismissGreeting()
        mainHandler.removeCallbacks(parkRunnable)
        breatheAnim.cancel()
        cursorCanvas.animate().cancel()
        cursorCanvas.translationY = 0f

        val launchingFromDock = parked
        active = true
        returningToDock = false
        if (parked) {
            parked = false
        }
        val sx = fromX - TIP_OFFSET_DP * density
        val sy = fromY - TIP_OFFSET_DP * density
        val ex = toX - TIP_OFFSET_DP * density
        val ey = toY - TIP_OFFSET_DP * density
        val approachDur = if (launchingFromDock) 200L else 75L
        val dragDur = durationMs.coerceIn(80L, 1200L)
        anchorX = ex
        anchorY = ey
        cursorCanvas.visibility = View.VISIBLE
        cursorCanvas.alpha = 1f
        cursorCanvas.animate()
            .x(sx)
            .y(sy)
            .scaleX(1f)
            .scaleY(1f)
            .alpha(1f)
            .setDuration(approachDur)
            .setInterpolator(fluidEase)
            .withEndAction {
                if (!active) return@withEndAction
                cursorCanvas.triggerRipple()
                cursorCanvas.animate()
                    .x(ex)
                    .y(ey)
                    .setDuration(dragDur)
                    .setInterpolator(fluidEase)
                    .start()
            }
            .start()
        scheduleIdlePark(approachDur + dragDur + IDLE_PARK_DELAY_MS)
    }

    private fun currentDockCenter(): Pair<Float, Float> {
        if (hasMeasuredDock) return dockCenterX to dockCenterY
        val sw = if (width > 0) width else resources.displayMetrics.widthPixels
        val sh = if (height > 0) height else resources.displayMetrics.heightPixels
        return computeDockPosition(sw, sh, density, safeTopPx)
    }

    private fun startBreatheIfIdle() {
        if (active && parked && !returningToDock && ValueAnimator.areAnimatorsEnabled() && !breatheAnim.isRunning) {
            breatheAnim.start()
        }
    }

    private fun scheduleIdlePark(delayMs: Long) {
        mainHandler.removeCallbacks(parkRunnable)
        if (!busy) {
            mainHandler.postDelayed(parkRunnable, delayMs)
        }
    }

    private fun parkAtDock(animate: Boolean) {
        val (cx, cy) = currentDockCenter()
        val (originX, originY) = computeDockedViewOrigin(cx, cy, density)
        anchorX = originX
        anchorY = originY
        breatheAnim.cancel()
        cursorCanvas.animate().cancel()
        cursorCanvas.translationY = 0f

        if (animate && ValueAnimator.areAnimatorsEnabled()) {
            returningToDock = true
            cursorCanvas.animate()
                .x(originX)
                .y(originY)
                .scaleX(DOCK_SCALE)
                .scaleY(DOCK_SCALE)
                .alpha(1f)
                .setDuration(340L)
                .setInterpolator(fluidEase)
                .withEndAction {
                    returningToDock = false
                    if (!active) return@withEndAction
                    parked = true
                    startBreatheIfIdle()
                }
                .start()
        } else {
            returningToDock = false
            parked = true
            cursorCanvas.x = originX
            cursorCanvas.y = originY
            cursorCanvas.scaleX = DOCK_SCALE
            cursorCanvas.scaleY = DOCK_SCALE
            cursorCanvas.alpha = 1f
            startBreatheIfIdle()
        }
    }

    override fun onDetachedFromWindow() {
        mainHandler.removeCallbacks(parkRunnable)
        breatheAnim.cancel()
        cursorCanvas.animate().cancel()
        cursorCanvas.cancelAnimators()
        super.onDetachedFromWindow()
    }

    private inner class GliderCanvas(ctx: Context) : View(ctx) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val path = Path()
        private val cornerEffect = CornerPathEffect(1.2f * density)
        private var currentColor = 0xff22d3ee.toInt()
        private var targetColor = currentColor
        private var colorAnim: ValueAnimator? = null
        private var rippleProgress = 1f
        private var rippleAnim: ValueAnimator? = null

        fun setAccentColor(color: Int) {
            if (color == targetColor) return
            targetColor = color
            colorAnim?.cancel()
            if (!ValueAnimator.areAnimatorsEnabled()) {
                currentColor = color
                invalidate()
                return
            }
            colorAnim = ValueAnimator.ofArgb(currentColor, targetColor).apply {
                duration = 220L
                interpolator = fluidEase
                addUpdateListener {
                    currentColor = it.animatedValue as Int
                    invalidate()
                }
                start()
            }
        }

        fun triggerRipple() {
            rippleAnim?.cancel()
            if (!ValueAnimator.areAnimatorsEnabled()) return
            rippleAnim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 380L
                interpolator = DecelerateInterpolator()
                addUpdateListener {
                    rippleProgress = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        fun cancelAnimators() {
            rippleAnim?.cancel()
            colorAnim?.cancel()
        }

        override fun onDraw(canvas: Canvas) {
            val tipX = TIP_OFFSET_DP * density
            val tipY = TIP_OFFSET_DP * density

            if (rippleProgress < 1f) {
                val radius = (6f + rippleProgress * 28f) * density
                val alpha = ((1f - rippleProgress) * 200).toInt().coerceIn(0, 255)
                paint.pathEffect = null
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 2.2f * density
                paint.color = Color.argb(
                    alpha,
                    Color.red(currentColor),
                    Color.green(currentColor),
                    Color.blue(currentColor),
                )
                canvas.drawCircle(tipX, tipY, radius, paint)
            }

            val s = 22f * density
            path.reset()
            path.moveTo(tipX, tipY)
            path.lineTo(tipX + s * 0.96f, tipY + s * 0.42f)
            path.lineTo(tipX + s * 0.48f, tipY + s * 0.56f)
            path.lineTo(tipX + s * 0.34f, tipY + s * 1.0f)
            path.close()

            paint.pathEffect = cornerEffect
            paint.style = Paint.Style.FILL
            paint.color = currentColor
            canvas.drawPath(path, paint)

            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.6f * density
            paint.strokeJoin = Paint.Join.ROUND
            paint.strokeCap = Paint.Cap.ROUND
            paint.color = Color.WHITE
            canvas.drawPath(path, paint)
        }
    }
}
