// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import android.view.animation.LinearInterpolator
import com.balarakesh.handsoff.R
import kotlin.math.sin

/**
 * HandsOff's signature focal element: an original luminous OLED orb with a gentle
 * breathing halo, subtle orbital arc, and crisp geometric glider mark.
 */
internal class HandsOffOrbView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val arcRect = RectF()
    private val logoIcon = context.getDrawable(R.drawable.ic_handsoff_logo)
    private var phase = 0f
    private var live = false
    private var showGlider = true
    private var gliderOffsetY = -0.10f

    private val animator = ValueAnimator.ofFloat(0f, (Math.PI * 2.0).toFloat()).apply {
        duration = 6200L
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            phase = it.animatedValue as Float
            invalidate()
        }
    }

    fun setLive(active: Boolean) {
        if (live == active) return
        live = active
        invalidate()
    }

    fun configureGlider(visible: Boolean, offsetYFraction: Float = -0.10f) {
        showGlider = visible
        gliderOffsetY = offsetYFraction
        invalidate()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (isVisible && ValueAnimator.areAnimatorsEnabled()) {
            if (!animator.isRunning) animator.start()
        } else {
            animator.cancel()
        }
    }

    override fun onDetachedFromWindow() {
        animator.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val cx = w / 2f
        val cy = h / 2f
        val minDim = minOf(w, h)
        val breath = 0.5f + 0.5f * sin(phase.toDouble()).toFloat()

        // Outer ambient radial halo
        val haloRadius = minDim * (0.48f + breath * 0.025f)
        val haloCore = if (live) 0x5522d3ee else 0x443b82f6
        paint.style = Paint.Style.FILL
        paint.shader = RadialGradient(
            cx,
            cy,
            haloRadius,
            intArrayOf(haloCore, 0x181d4ed8, Color.TRANSPARENT),
            floatArrayOf(0f, 0.58f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(cx, cy, haloRadius, paint)
        paint.shader = null

        // Main luminous sphere
        val r = minDim * 0.36f
        paint.shader = RadialGradient(
            cx - r * 0.24f,
            cy - r * 0.30f,
            r * 1.45f,
            if (live) {
                intArrayOf(0xff67e8f9.toInt(), 0xff0ea5e9.toInt(), 0xff1e3a8a.toInt())
            } else {
                intArrayOf(0xff38bdf8.toInt(), 0xff2563eb.toInt(), 0xff0f172a.toInt())
            },
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(cx, cy, r, paint)
        paint.shader = null

        // Specular rim hairline
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.25f * density
        paint.color = if (live) 0x99a5f3fc.toInt() else 0x66e2e8f0
        canvas.drawCircle(cx, cy, r, paint)

        // Subtle sweeping orbital arc
        val orbitR = r * 1.15f
        arcRect.set(cx - orbitR, cy - orbitR, cx + orbitR, cy + orbitR)
        paint.strokeWidth = 1.5f * density
        paint.strokeCap = Paint.Cap.ROUND
        paint.color = if (live) 0xcc22d3ee.toInt() else 0x6660a5fa
        val startDeg = Math.toDegrees(phase.toDouble()).toFloat()
        canvas.drawArc(arcRect, startDeg, 68f, false, paint)

        if (showGlider) {
            // HandsOff: user logo (blue bubble + white cursor) centred in the orb.
            val s = (r * 1.5f).toInt()
            val gy = cy + r * gliderOffsetY + sin((phase * 2f).toDouble()).toFloat() * density * 1.8f
            logoIcon?.apply {
                setBounds(cx.toInt() - s / 2, gy.toInt() - s / 2, cx.toInt() + s / 2, gy.toInt() + s / 2)
                draw(canvas)
            }
        }
    }
}
