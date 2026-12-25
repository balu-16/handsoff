// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.overlay

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.balarakesh.handsoff.R
import kotlin.math.roundToInt

/**
 * HandsOff's OLED status/reply toast capsule rendered over apps without stealing focus.
 */
internal class BannerView(
    context: Context,
    private val displayDurationMs: Long = 3500L,
    private val compact: Boolean = false,
) : LinearLayout(context) {
    private val density = resources.displayMetrics.density
    private val uiHandler = Handler(Looper.getMainLooper())
    private val hideTask = Runnable { fadeAway() }

    private val messageView = TextView(context).apply {
        setTextColor(Color.WHITE)
        textSize = if (compact) 13f else 13.5f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        maxLines = 3
        ellipsize = TextUtils.TruncateAt.END
        maxWidth = px(260)
        includeFontPadding = false
    }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        visibility = View.GONE
        alpha = 0f
        background = GradientDrawable().apply {
            setColor(0xe60c1017.toInt())
            cornerRadius = px(999).toFloat()
            setStroke(maxOf(1, px(1)), 0x3322d3ee)
        }
        setPadding(px(12), px(8), px(14), px(8))

        if (!compact) {
            addView(
                ImageView(context).apply {
                    setImageResource(R.drawable.ic_handsoff_logo)
                    importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                LayoutParams(px(18), px(18)).apply { marginEnd = px(8) },
            )
        }
        addView(messageView, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
    }

    fun show(rawText: String): Boolean {
        val cleaned = rawText.trim()
        if (cleaned.isEmpty()) return false
        uiHandler.removeCallbacks(hideTask)
        animate().cancel()
        messageView.text = cleaned
        visibility = View.VISIBLE
        animate().alpha(1f).setDuration(160L).start()
        uiHandler.postDelayed(hideTask, displayDurationMs)
        return true
    }

    fun dismiss() {
        uiHandler.removeCallbacks(hideTask)
        animate().cancel()
        alpha = 0f
        visibility = View.GONE
    }

    private fun fadeAway() {
        animate()
            .alpha(0f)
            .setDuration(220L)
            .withEndAction { visibility = View.GONE }
            .start()
    }

    override fun onDetachedFromWindow() {
        uiHandler.removeCallbacks(hideTask)
        animate().cancel()
        super.onDetachedFromWindow()
    }

    private fun px(dp: Int): Int = (dp * density).roundToInt()
}
