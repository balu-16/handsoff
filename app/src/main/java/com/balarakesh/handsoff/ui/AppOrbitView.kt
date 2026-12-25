// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.ui

import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.view.View
import android.view.animation.LinearInterpolator
import com.balarakesh.handsoff.R
import kotlin.math.cos
import kotlin.math.sin

/**
 * 3D-projected orbiting ring of real installed app icons around the HandsOff mark,
 * illustrating phone-wide control during onboarding step 3.
 */
internal class AppOrbitView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val centerIcon = context.getDrawable(R.drawable.ic_handsoff_logo)
    private val appIcons: List<Drawable> = loadLaunchableIcons(context, max = 8)
    private var angle = 0f

    private val animator = ValueAnimator.ofFloat(0f, (Math.PI * 2.0).toFloat()).apply {
        duration = 16_000L
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            angle = it.animatedValue as Float
            invalidate()
        }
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
        val rx = minOf(w, h) * 0.37f
        val ry = rx * 0.42f

        // Orbit ellipse guide
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1f * density
        paint.color = 0x26ffffff
        canvas.drawOval(cx - rx, cy - ry, cx + rx, cy + ry, paint)

        // Compute depth-sorted positions
        class OrbitItem(val drawable: Drawable, val x: Float, val y: Float, val z: Float)
        val items = appIcons.mapIndexed { idx, d ->
            val theta = angle + idx * (Math.PI * 2.0 / appIcons.size).toFloat()
            OrbitItem(
                drawable = d,
                x = cx + cos(theta.toDouble()).toFloat() * rx,
                y = cy + sin(theta.toDouble()).toFloat() * ry,
                z = sin(theta.toDouble()).toFloat(),
            )
        }.sortedBy { it.z }

        // Back half
        items.filter { it.z < 0f }.forEach { drawTile(canvas, it.drawable, it.x, it.y, it.z) }

        // Center glow + HandsOff mark
        val glowR = 52f * density
        paint.style = Paint.Style.FILL
        paint.shader = RadialGradient(
            cx,
            cy,
            glowR,
            intArrayOf(0x663b82f6, Color.TRANSPARENT),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(cx, cy, glowR, paint)
        paint.shader = null

        val mark = (28f * density).toInt()
        centerIcon?.setBounds(cx.toInt() - mark, cy.toInt() - mark, cx.toInt() + mark, cy.toInt() + mark)
        centerIcon?.draw(canvas)

        // Front half
        items.filter { it.z >= 0f }.forEach { drawTile(canvas, it.drawable, it.x, it.y, it.z) }
    }

    private fun drawTile(canvas: Canvas, icon: Drawable, x: Float, y: Float, z: Float) {
        val scale = 0.72f + (z + 1f) * 0.22f
        val half = (18f * density * scale).toInt()
        val alpha = (110 + ((z + 1f) * 0.5f * 145)).toInt().coerceIn(90, 255)

        paint.style = Paint.Style.FILL
        paint.color = Color.argb((alpha * 0.85f).toInt(), 17, 19, 24)
        val pad = 4f * density * scale
        canvas.drawRoundRect(
            x - half - pad,
            y - half - pad,
            x + half + pad,
            y + half + pad,
            10f * density * scale,
            10f * density * scale,
            paint,
        )
        icon.alpha = alpha
        icon.setBounds(x.toInt() - half, y.toInt() - half, x.toInt() + half, y.toInt() + half)
        icon.draw(canvas)
    }

    private fun loadLaunchableIcons(context: Context, max: Int): List<Drawable> {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = runCatching { pm.queryIntentActivities(intent, 0) }.getOrDefault(emptyList())
        val loaded = resolved
            .filter { it.activityInfo.packageName != context.packageName }
            .distinctBy { it.activityInfo.packageName }
            .take(max)
            .mapNotNull { runCatching { it.loadIcon(pm) }.getOrNull() }
        if (loaded.size >= 4) return loaded
        val fallback = requireNotNull(context.getDrawable(R.drawable.ic_handsoff_logo))
        return List(6) { fallback }
    }
}
