// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.overlay

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
import android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
import android.view.WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/**
 * Interactive floating confirmation card shown via TYPE_ACCESSIBILITY_OVERLAY
 * whenever the on-device safety gate flags a risky / irreversible action
 * (send, delete, pay, submit, sign out). Defaults to DENY on timeout or cancel.
 */
class ConfirmOverlay(private val context: Context) {
    private val wm = context.getSystemService(WindowManager::class.java)!!
    private val main = Handler(Looper.getMainLooper())
    private var activeView: View? = null

    private fun dp(v: Int) = (v * context.resources.displayMetrics.density).roundToInt()

    suspend fun ask(summary: String, reason: String, timeoutMs: Long = 20_000L): Boolean =
        suspendCancellableCoroutine { cont ->
            main.post {
                dismiss()
                var resolved = false
                fun finish(allowed: Boolean) {
                    if (resolved) return
                    resolved = true
                    dismiss()
                    if (cont.isActive) cont.resume(allowed)
                }

                val timeoutRunnable = Runnable { finish(false) }

                val card = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(18), dp(14), dp(18), dp(14))
                    background = GradientDrawable().apply {
                        setColor(0xf5111827.toInt())
                        cornerRadius = dp(18).toFloat()
                        setStroke(dp(1), 0xfff59e0b.toInt())
                    }
                    elevation = dp(10).toFloat()
                }

                val title = TextView(context).apply {
                    text = "Confirm Action"
                    setTextColor(0xfff59e0b.toInt())
                    textSize = 15f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                }
                val body = TextView(context).apply {
                    text = "$summary\n($reason)"
                    setTextColor(Color.WHITE)
                    textSize = 14f
                    setPadding(0, dp(6), 0, dp(12))
                }
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.END
                }
                val cancelBtn = Button(context).apply {
                    text = "Cancel"
                    setTextColor(Color.WHITE)
                    background = GradientDrawable().apply {
                        setColor(0xff334155.toInt())
                        cornerRadius = dp(10).toFloat()
                    }
                    setPadding(dp(14), dp(6), dp(14), dp(6))
                    setOnClickListener {
                        main.removeCallbacks(timeoutRunnable)
                        finish(false)
                    }
                }
                val allowBtn = Button(context).apply {
                    text = "Allow"
                    setTextColor(Color.BLACK)
                    background = GradientDrawable().apply {
                        setColor(0xff38bdf8.toInt())
                        cornerRadius = dp(10).toFloat()
                    }
                    setPadding(dp(16), dp(6), dp(16), dp(6))
                    setOnClickListener {
                        main.removeCallbacks(timeoutRunnable)
                        finish(true)
                    }
                }
                row.addView(cancelBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(10) })
                row.addView(allowBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))

                card.addView(title)
                card.addView(body)
                card.addView(row)

                val params = WindowManager.LayoutParams(
                    WRAP_CONTENT,
                    WRAP_CONTENT,
                    TYPE_ACCESSIBILITY_OVERLAY,
                    FLAG_NOT_FOCUSABLE or FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT,
                ).apply {
                    gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                    y = dp(96)
                }

                try {
                    wm.addView(card, params)
                    activeView = card
                    main.postDelayed(timeoutRunnable, timeoutMs)
                } catch (_: Exception) {
                    finish(false)
                }

                cont.invokeOnCancellation {
                    main.post {
                        main.removeCallbacks(timeoutRunnable)
                        dismiss()
                    }
                }
            }
        }

    fun dismiss() {
        val view = activeView ?: return
        activeView = null
        if (view.parent != null) {
            runCatching { wm.removeViewImmediate(view) }
        }
    }
}
