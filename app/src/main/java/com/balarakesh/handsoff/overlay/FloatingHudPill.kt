// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.overlay

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import com.balarakesh.handsoff.R
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Dynamic-Island-style floating control pill anchored below the status bar cutout.
 * Reserves a frameless, transparent left dock spot for the floating glider cursor
 * (leaving clean empty space when the glider flies out to act), live 5-band FFT
 * [VoiceBarsView], a concise status label, and a crisp red 1-tap Stop square.
 */
internal class FloatingHudPill(
    context: Context,
    private val onStop: () -> Unit,
    private val onGliderTap: (() -> Unit)? = null,
) : LinearLayout(context) {
    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()

    var onDockSlotMoved: ((Float, Float) -> Unit)? = null

    private val screenLoc = IntArray(2)
    private var lastReportedCx = -1f
    private var lastReportedCy = -1f

    private val bars = VoiceBarsView(context)
    // Frameless transparent slot where the glider rests; tapping it opens Screen Copilot (Spotlight).
    private val gliderSlot = object : View(context) {
        override fun setPressed(pressed: Boolean) {
            super.setPressed(pressed)
            val s = if (pressed) 0.88f else 1f
            animate().scaleX(s).scaleY(s).setDuration(if (pressed) 70L else 130L).start()
        }
    }.apply {
        isClickable = true
        isFocusable = true
        contentDescription = context.getString(R.string.copilot_title)
        setOnClickListener { onGliderTap?.invoke() }
    }
    private val statusLabel = TextView(context).apply {
        text = context.getString(R.string.connecting)
        setTextColor(Color.WHITE)
        textSize = 13f
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        maxWidth = dp(164)
        includeFontPadding = false
    }
    private val divider = View(context).apply {
        setBackgroundColor(0x33ffffff)
    }
    private val stopButton = ImageButton(context).apply {
        setImageResource(R.drawable.ic_stop)
        contentDescription = context.getString(R.string.stop)
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0xffef4444.toInt())
        }
        scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
        setPadding(dp(6), dp(6), dp(6), dp(6))
        setOnClickListener { onStop() }
    }

    private val dockLayoutListener = OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        post { reportDockSlot() }
    }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = GradientDrawable().apply {
            setColor(0x9e090d14.toInt())
            cornerRadius = dp(999).toFloat()
            setStroke(maxOf(1, dp(1)), 0x42ffffff)
        }
        setPadding(dp(8), dp(5), dp(8), dp(5))

        addView(gliderSlot, LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(6) })
        addView(bars, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(8) })
        addView(statusLabel, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(10) })
        addView(divider, LayoutParams(dp(1), dp(18)).apply { marginEnd = dp(8) })
        addView(stopButton, LayoutParams(dp(30), dp(30)))

        addOnLayoutChangeListener(dockLayoutListener)
        gliderSlot.addOnLayoutChangeListener(dockLayoutListener)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        post { reportDockSlot() }
    }

    fun setState(label: String, accentColor: Int = 0xff22d3ee.toInt()) {
        statusLabel.text = label
        bars.setAccentColor(accentColor)
        post { reportDockSlot() }
    }

    fun getGliderSlotCenterOnScreen(): Pair<Float, Float>? {
        if (!gliderSlot.isAttachedToWindow || gliderSlot.width == 0 || gliderSlot.height == 0) {
            return null
        }
        gliderSlot.getLocationOnScreen(screenLoc)
        val cx = screenLoc[0] + gliderSlot.width / 2f
        val cy = screenLoc[1] + gliderSlot.height / 2f
        return cx to cy
    }

    private fun reportDockSlot() {
        val cb = onDockSlotMoved ?: return
        val (cx, cy) = getGliderSlotCenterOnScreen() ?: return
        if (abs(cx - lastReportedCx) > 0.5f || abs(cy - lastReportedCy) > 0.5f) {
            lastReportedCx = cx
            lastReportedCy = cy
            cb(cx, cy)
        }
    }
}
