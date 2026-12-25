// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.overlay

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.TextView
import com.balarakesh.handsoff.R
import kotlin.math.roundToInt

/**
 * Compact, translucent, vertically draggable floating pill shown during
 * "Record by Hand" (Record by Demonstration): pulsing red dot, live step counter,
 * Undo button, and Done button.
 */
internal class FloatingRecorderPill(
    context: Context,
    private val onDragDeltaY: (Int) -> Unit,
    private val onUndo: () -> Unit,
    private val onDone: () -> Unit,
) : LinearLayout(context) {
    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()

    private val pulseDot = View(context).apply {
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0xffef4444.toInt())
        }
    }
    private var pulseAnim: ObjectAnimator? = null

    private val countBadge = TextView(context).apply {
        text = "0"
        setTextColor(0xff041016.toInt())
        textSize = 11.5f
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        gravity = Gravity.CENTER
        background = GradientDrawable().apply {
            setColor(0xff22d3ee.toInt())
            cornerRadius = dp(999).toFloat()
        }
        setPadding(dp(7), dp(2), dp(7), dp(2))
    }

    private val statusText = TextView(context).apply {
        text = context.getString(R.string.recorder_pill_ready)
        setTextColor(Color.WHITE)
        textSize = 12.5f
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        maxWidth = dp(132)
    }

    private var lastRawY = 0f

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = GradientDrawable().apply {
            setColor(0xb8090d14.toInt())
            cornerRadius = dp(999).toFloat()
            setStroke(maxOf(1, dp(1)), 0x66ef4444)
        }
        setPadding(dp(12), dp(6), dp(6), dp(6))

        val dragListener = OnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastRawY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = (event.rawY - lastRawY).roundToInt()
                    if (dy != 0) {
                        lastRawY = event.rawY
                        onDragDeltaY(dy)
                    }
                    true
                }
                else -> false
            }
        }

        val leftWrap = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setOnTouchListener(dragListener)
        }
        leftWrap.addView(pulseDot, LayoutParams(dp(9), dp(9)).apply { marginEnd = dp(6) })
        leftWrap.addView(
            TextView(context).apply {
                text = context.getString(R.string.recorder_pill_rec)
                setTextColor(0xfffca5a5.toInt())
                textSize = 12f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            },
            LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(6) },
        )
        leftWrap.addView(countBadge, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(7) })
        leftWrap.addView(statusText, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(8) })
        addView(leftWrap, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))

        val undoBtn = TextView(context).apply {
            text = "↩"
            setTextColor(0xfff4f6fa.toInt())
            textSize = 14f
            gravity = Gravity.CENTER
            contentDescription = context.getString(R.string.recorder_undo_cd)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x22ffffff)
            }
            setOnClickListener { onUndo() }
        }
        addView(undoBtn, LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(6) })

        val doneBtn = TextView(context).apply {
            text = context.getString(R.string.recorder_pill_done)
            setTextColor(0xff041016.toInt())
            textSize = 12f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            background = GradientDrawable().apply {
                setColor(0xffffffff.toInt())
                cornerRadius = dp(999).toFloat()
            }
            setPadding(dp(11), dp(5), dp(11), dp(5))
            setOnClickListener { onDone() }
        }
        addView(doneBtn, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        pulseAnim = ObjectAnimator.ofFloat(pulseDot, View.ALPHA, 1f, 0.25f).apply {
            duration = 700L
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            start()
        }
    }

    override fun onDetachedFromWindow() {
        pulseAnim?.cancel()
        pulseAnim = null
        super.onDetachedFromWindow()
    }

    fun update(stepCount: Int, lastLabel: String) {
        countBadge.text = stepCount.toString()
        statusText.text = lastLabel.ifBlank { context.getString(R.string.recorder_pill_ready) }
    }
}
