// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.view.View

/**
 * HandsOff's visual highlight ring and caption renderer for pointing out screen controls.
 */
internal class InkView(context: Context) : View(context) {
    private data class RingMark(
        val x: Float,
        val y: Float,
        val radiusPx: Float,
        val label: String,
        val color: Int,
        val expiresAtMs: Long,
    )

    private val density = resources.displayMetrics.density
    private val marks = mutableListOf<RingMark>()
    private val handler = Handler(Looper.getMainLooper())
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 13f * density
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }
    private val pillRect = RectF()
    private val sweepTask = Runnable { pruneExpired() }

    fun addHighlight(
        x: Float,
        y: Float,
        radiusDp: Float = 36f,
        label: String = "",
        colorHex: String = "#22D3EE",
    ): Boolean {
        val color = runCatching { Color.parseColor(colorHex) }.getOrDefault(0xff22d3ee.toInt())
        val radiusPx = radiusDp.coerceIn(16f, 120f) * density
        if (marks.size >= MAX_MARKS) marks.removeAt(0)
        marks += RingMark(
            x = x,
            y = y,
            radiusPx = radiusPx,
            label = label.trim().take(48),
            color = color,
            expiresAtMs = System.currentTimeMillis() + MARK_TTL_MS,
        )
        invalidate()
        handler.removeCallbacks(sweepTask)
        handler.postDelayed(sweepTask, MARK_TTL_MS + 50L)
        return true
    }

    fun clear() {
        handler.removeCallbacks(sweepTask)
        if (marks.isNotEmpty()) {
            marks.clear()
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val now = System.currentTimeMillis()
        for (m in marks) {
            if (m.expiresAtMs <= now) continue
            ringPaint.color = m.color
            ringPaint.strokeWidth = 3f * density
            canvas.drawCircle(m.x, m.y, m.radiusPx, ringPaint)

            fillPaint.color = Color.argb(40, Color.red(m.color), Color.green(m.color), Color.blue(m.color))
            canvas.drawCircle(m.x, m.y, m.radiusPx, fillPaint)

            if (m.label.isNotEmpty()) {
                val tw = textPaint.measureText(m.label)
                val padH = 10f * density
                val padV = 6f * density
                val h = textPaint.fontSpacing + padV * 2f
                val left = (m.x - tw / 2f - padH).coerceIn(8f * density, (width - tw - padH * 2f - 8f * density).coerceAtLeast(8f * density))
                val top = (m.y - m.radiusPx - h - 8f * density).coerceAtLeast(16f * density)
                pillRect.set(left, top, left + tw + padH * 2f, top + h)

                fillPaint.color = 0xe60c1017.toInt()
                canvas.drawRoundRect(pillRect, h / 2f, h / 2f, fillPaint)
                ringPaint.strokeWidth = 1f * density
                canvas.drawRoundRect(pillRect, h / 2f, h / 2f, ringPaint)

                val baseline = pillRect.centerY() - (textPaint.ascent() + textPaint.descent()) / 2f
                canvas.drawText(m.label, pillRect.left + padH, baseline, textPaint)
            }
        }
    }

    private fun pruneExpired() {
        val now = System.currentTimeMillis()
        val before = marks.size
        marks.removeAll { it.expiresAtMs <= now }
        if (marks.size != before) invalidate()
        val nextExpiry = marks.minOfOrNull { it.expiresAtMs } ?: return
        handler.postDelayed(sweepTask, (nextExpiry - now).coerceAtLeast(100L))
    }

    override fun onDetachedFromWindow() {
        handler.removeCallbacks(sweepTask)
        super.onDetachedFromWindow()
    }

    companion object {
        private const val MAX_MARKS = 5
        private const val MARK_TTL_MS = 3800L
    }
}
