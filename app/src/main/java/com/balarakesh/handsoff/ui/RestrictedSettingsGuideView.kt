// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.os.Build
import android.view.View
import android.view.animation.LinearInterpolator
import com.balarakesh.handsoff.R

/**
 * Compact animated walkthrough showing users how to unlock Restricted Settings
 * and toggle HandsOff Controls in Android / Samsung One UI Accessibility settings.
 */
internal class RestrictedSettingsGuideView(context: Context) : View(context) {
    private val isSamsung = Build.MANUFACTURER.equals("samsung", ignoreCase = true)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val metrics = Paint.FontMetrics()
    private val clipPath = Path()

    private val appName = context.getString(R.string.app_name)
    private val controls = context.getString(R.string.controls_name)
    private val infoLabel = context.getString(R.string.guide_app_info)
    private val allowLabel = context.getString(R.string.guide_allow_restricted)
    private val accessLabel = context.getString(R.string.guide_accessibility)
    private val installedLabel = context.getString(R.string.guide_installed_apps)
    private val offLabel = context.getString(R.string.guide_off)
    private val stepInfoCaption = context.getString(R.string.guide_step_info)
    private val stepAccessCaption = context.getString(R.string.guide_step_access)
    private val appIcon = context.getDrawable(R.drawable.ic_handsoff_logo)

    private var progress = 0f
    private val animator = ValueAnimator.ofFloat(0f, 4f).apply {
        duration = 8_000L
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            progress = it.animatedValue as Float
            invalidate()
        }
    }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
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
        val scale = minOf(w / 340f, h / 236f)
        val step = progress.toInt().coerceIn(0, 3)
        val phase = progress - step

        canvas.save()
        canvas.translate((w - 340f * scale) / 2f, (h - 236f * scale) / 2f)
        canvas.scale(scale, scale)

        clipPath.reset()
        clipPath.addRoundRect(0f, 0f, 340f, 204f, 22f, 22f, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(clipPath)
        canvas.drawColor(0xff111318.toInt())

        when (step) {
            0 -> drawAppInfo(canvas, showMenu = false, phase = phase)
            1 -> drawAppInfo(canvas, showMenu = true, phase = phase)
            2 -> drawAccessibilityList(canvas, phase = phase)
            else -> drawToggleRow(canvas, phase = phase)
        }
        canvas.restore()

        // Outer hairline border
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.2f
        paint.color = 0x26ffffff
        canvas.drawRoundRect(0f, 0f, 340f, 204f, 22f, 22f, paint)
        paint.style = Paint.Style.FILL

        // Bottom caption + step dots
        val caption = if (step < 2) stepInfoCaption else stepAccessCaption
        val sub = if (isSamsung && step >= 2) "$caption (Samsung)" else caption
        drawLabel(canvas, sub, 16f, 224f, 12.5f, 0xffa1a8b3.toInt(), bold = false)
        for (i in 0 until 4) {
            paint.color = if (i == step) 0xff22d3ee.toInt() else 0x55a1a8b3
            canvas.drawCircle(276f + i * 14f, 224f, 3.2f, paint)
        }

        canvas.restore()
    }

    private fun drawAppInfo(c: Canvas, showMenu: Boolean, phase: Float) {
        drawHeader(c, infoLabel, showOverflow = true)
        appIcon?.setBounds(24, 62, 54, 92)
        appIcon?.draw(c)
        drawLabel(c, appName, 68f, 71f, 16f, Color.WHITE, bold = true)
        drawLabel(c, if (isSamsung) "One UI App info" else "Android App info", 68f, 90f, 12f, 0xffa1a8b3.toInt(), false)

        if (!showMenu) {
            drawPulse(c, 310f, 28f, phase)
        } else {
            paint.color = 0xff1f2430.toInt()
            c.drawRoundRect(126f, 14f, 326f, 56f, 14f, 14f, paint)
            drawLabel(c, allowLabel, 142f, 35f, 12.5f, Color.WHITE, false)
            drawPulse(c, 304f, 35f, phase)
        }
    }

    private fun drawAccessibilityList(c: Canvas, phase: Float) {
        drawHeader(c, accessLabel, showOverflow = false)
        paint.color = 0xff181c24.toInt()
        c.drawRoundRect(16f, 64f, 324f, 126f, 16f, 16f, paint)
        drawLabel(c, installedLabel, 32f, 87f, 14.5f, Color.WHITE, bold = true)
        drawLabel(c, controls, 32f, 108f, 12.5f, 0xff22d3ee.toInt(), false)
        drawPulse(c, 294f, 95f, phase)
    }

    private fun drawToggleRow(c: Canvas, phase: Float) {
        drawHeader(c, controls, showOverflow = false)
        paint.color = 0xff181c24.toInt()
        c.drawRoundRect(16f, 68f, 324f, 128f, 18f, 18f, paint)
        drawLabel(c, offLabel, 32f, 98f, 15f, Color.WHITE, bold = false)
        val slide = (phase * 1.4f).coerceIn(0f, 1f)
        val trackColor = if (slide > 0.5f) 0xff3b82f6.toInt() else 0xff4b5563.toInt()
        paint.color = trackColor
        c.drawRoundRect(268f, 86f, 308f, 110f, 12f, 12f, paint)
        paint.color = Color.WHITE
        c.drawCircle(280f + slide * 16f, 98f, 8.5f, paint)
        drawPulse(c, 288f, 98f, phase)
    }

    private fun drawHeader(c: Canvas, title: String, showOverflow: Boolean) {
        paint.color = Color.WHITE
        paint.strokeWidth = 2f
        paint.strokeCap = Paint.Cap.ROUND
        c.drawLine(30f, 20f, 22f, 28f, paint)
        c.drawLine(22f, 28f, 30f, 36f, paint)
        drawLabel(c, title, 46f, 28f, 16f, Color.WHITE, bold = true)
        if (showOverflow) {
            for (i in -1..1) c.drawCircle(310f, 28f + i * 6f, 1.8f, paint)
        }
    }

    private fun drawPulse(c: Canvas, cx: Float, cy: Float, phase: Float) {
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2f
        paint.color = 0xff22d3ee.toInt()
        paint.alpha = ((1f - phase) * 230).toInt().coerceIn(0, 255)
        c.drawCircle(cx, cy, 8f + phase * 18f, paint)
        paint.style = Paint.Style.FILL
        paint.alpha = ((1f - phase) * 70).toInt().coerceIn(0, 255)
        c.drawCircle(cx, cy, 8f + phase * 18f, paint)
        paint.alpha = 255
    }

    private fun drawLabel(c: Canvas, text: String, x: Float, cy: Float, size: Float, color: Int, bold: Boolean) {
        paint.style = Paint.Style.FILL
        paint.color = color
        paint.textSize = size
        paint.typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        paint.getFontMetrics(metrics)
        c.drawText(text, x, cy - (metrics.ascent + metrics.descent) / 2f, paint)
    }
}
