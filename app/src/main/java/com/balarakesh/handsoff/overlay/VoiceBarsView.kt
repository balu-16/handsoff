// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import android.view.Choreographer
import android.view.View

/**
 * 5-band spring-damped audio visualizer rendered inside the Dynamic-Island floating pill.
 */
internal class VoiceBarsView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val barWidth = 3.2f * density
    private val barGap = 3.2f * density
    private val minH = 4.2f * density
    private val maxH = 17f * density

    private val current = FloatArray(VoiceLevels.BANDS) { 0f }
    private val velocity = FloatArray(VoiceLevels.BANDS) { 0f }
    private var lastFrameMs = 0L
    private var running = false
    private var modeTint = 0xff22d3ee.toInt()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            val now = SystemClock.uptimeMillis()
            val dt = ((now - lastFrameMs).coerceIn(4L, 34L)) / 1000f
            lastFrameMs = now
            val target = VoiceLevels.bands.value
            val stiffness = 170f
            val damping = 19f
            for (i in 0 until VoiceLevels.BANDS) {
                val force = stiffness * (target[i] - current[i]) - damping * velocity[i]
                velocity[i] += force * dt
                current[i] = (current[i] + velocity[i] * dt).coerceIn(0f, 1f)
            }
            invalidate()
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    fun setAccentColor(color: Int) {
        modeTint = color
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        running = true
        lastFrameMs = SystemClock.uptimeMillis()
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    override fun onDetachedFromWindow() {
        running = false
        Choreographer.getInstance().removeFrameCallback(frameCallback)
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = (VoiceLevels.BANDS * barWidth + (VoiceLevels.BANDS - 1) * barGap + 4f * density).toInt()
        val h = (24f * density).toInt()
        setMeasuredDimension(resolveSize(w, widthMeasureSpec), resolveSize(h, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        val totalW = VoiceLevels.BANDS * barWidth + (VoiceLevels.BANDS - 1) * barGap
        var x = (width - totalW) / 2f
        val cy = height / 2f
        paint.color = modeTint
        for (i in 0 until VoiceLevels.BANDS) {
            val h = minH + (maxH - minH) * current[i]
            val r = barWidth / 2f
            canvas.drawRoundRect(x, cy - h / 2f, x + barWidth, cy + h / 2f, r, r, paint)
            x += barWidth + barGap
        }
    }
}
