// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.animation.OvershootInterpolator
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.balarakesh.handsoff.R
import kotlin.math.roundToInt

/**
 * HandsOff v2 OLED design tokens and reusable tactile UI primitives.
 * Pure #000000 canvas, #111318 surfaces, crisp single borders, high-contrast pills,
 * and consistent edge-to-edge WindowInsets handling on Android 15/16.
 */
internal object UiKit {
    const val BG = 0xff000000.toInt()
    const val SURFACE = 0xff111318.toInt()
    const val SURFACE_ALT = 0xff181c24.toInt()
    const val BORDER = 0xff232836.toInt()
    const val ACCENT = 0xff3b82f6.toInt()
    const val CYAN = 0xff22d3ee.toInt()
    const val GREEN = 0xff22c55e.toInt()
    const val AMBER = 0xfff59e0b.toInt()
    const val DANGER = 0xffef4444.toInt()
    const val TEXT = 0xfff4f6fa.toInt()
    const val MUTED = 0xffa1a8b3.toInt()
    const val CTA_FILL = 0xffffffff.toInt()
    const val CTA_INK = 0xff0a0d12.toInt()

    fun dp(ctx: Context, value: Int): Int =
        (value * ctx.resources.displayMetrics.density).roundToInt()

    /**
     * Applies full edge-to-edge padding respecting status bar, display cutout,
     * gesture/navigation bar, and software keyboard (IME).
     * When [host] is a `ScrollView`, the top status-bar inset is placed on [host]
     * with `clipToPadding = true` so scrolled content NEVER collides with the status bar clock.
     */
    fun applySystemBarPadding(
        host: View,
        target: View,
        horizDp: Int = 24,
        topExtraDp: Int = 12,
        bottomExtraDp: Int = 20,
    ) {
        val h = dp(host.context, horizDp)
        val t = dp(host.context, topExtraDp)
        val b = dp(host.context, bottomExtraDp)
        val isScroll = host is android.widget.ScrollView
        if (isScroll) {
            host.clipToPadding = true
            host.setPadding(0, t, 0, 0)
            target.setPadding(h, 0, h, b)
        } else {
            target.setPadding(h, t, h, b)
        }
        host.setOnApplyWindowInsetsListener { _, insets ->
            val bars = insets.getInsets(
                WindowInsets.Type.systemBars() or
                    WindowInsets.Type.displayCutout() or
                    WindowInsets.Type.ime(),
            )
            if (isScroll) {
                host.setPadding(0, bars.top + t, 0, 0)
                target.setPadding(h + bars.left, 0, h + bars.right, b + bars.bottom)
            } else {
                target.setPadding(h + bars.left, t + bars.top, h + bars.right, b + bars.bottom)
            }
            insets
        }
        host.requestApplyInsets()
    }

    fun roundedBg(ctx: Context, fill: Int, radiusDp: Int = 14, strokeColor: Int = BORDER): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(ctx, radiusDp).toFloat()
            if (strokeColor != 0) setStroke(maxOf(1, dp(ctx, 1)), strokeColor)
        }

    fun card(ctx: Context, radiusDp: Int = 16): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        background = roundedBg(ctx, SURFACE, radiusDp, BORDER)
        setPadding(dp(ctx, 16), dp(ctx, 14), dp(ctx, 16), dp(ctx, 14))
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            bottomMargin = dp(ctx, 12)
        }
    }

    fun pageTitle(ctx: Context, label: String): TextView = TextView(ctx).apply {
        text = label
        setTextColor(TEXT)
        textSize = 26f
        letterSpacing = -0.025f
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }

    fun sectionTitle(ctx: Context, label: String): TextView = TextView(ctx).apply {
        text = label
        setTextColor(TEXT)
        textSize = 15f
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        setPadding(0, 0, 0, dp(ctx, 4))
    }

    fun caption(ctx: Context, label: String): TextView = TextView(ctx).apply {
        text = label
        setTextColor(MUTED)
        textSize = 13.5f
        setLineSpacing(dp(ctx, 2).toFloat(), 1f)
    }

    fun backButton(ctx: Context, onClick: () -> Unit): ImageButton = ImageButton(ctx).apply {
        setImageResource(R.drawable.ic_back)
        contentDescription = ctx.getString(R.string.back)
        background = roundedBg(ctx, SURFACE_ALT, 999, 0)
        setPadding(dp(ctx, 10), dp(ctx, 10), dp(ctx, 10), dp(ctx, 10))
        setOnClickListener { onClick() }
    }

    fun field(ctx: Context, hintText: String, password: Boolean = false): EditText = EditText(ctx).apply {
        hint = hintText
        setHintTextColor(0xff6b7280.toInt())
        setTextColor(TEXT)
        textSize = 14.5f
        background = roundedBg(ctx, SURFACE_ALT, 12, BORDER)
        setPadding(dp(ctx, 14), dp(ctx, 12), dp(ctx, 14), dp(ctx, 12))
        isSingleLine = true
        if (password) {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = dp(ctx, 6)
            bottomMargin = dp(ctx, 10)
        }
    }

    /**
     * Compact, pill-rounded chat/instruction input with a vertically centered circular mic button.
     * Ensures the microphone icon and text input share a single capsule with balanced padding.
     */
    fun voiceComposer(
        ctx: Context,
        hintText: String,
        initialText: String = "",
        micContentDesc: String,
        onMicClick: () -> Unit,
    ): Pair<LinearLayout, EditText> {
        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(ctx, SURFACE_ALT, 24, BORDER)
            minimumHeight = dp(ctx, 48)
            setPaddingRelative(dp(ctx, 16), dp(ctx, 5), dp(ctx, 6), dp(ctx, 5))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = dp(ctx, 6)
                bottomMargin = dp(ctx, 10)
            }
        }
        val editText = EditText(ctx).apply {
            hint = hintText
            setHintTextColor(MUTED)
            setTextColor(TEXT)
            textSize = 14.5f
            background = null
            isSingleLine = false
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            minLines = 1
            maxLines = 4
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            setPaddingRelative(0, dp(ctx, 7), dp(ctx, 8), dp(ctx, 7))
            if (initialText.isNotEmpty()) {
                setText(initialText)
            }
        }
        val micBtn = ImageButton(ctx).apply {
            setImageResource(R.drawable.ic_mic)
            imageTintList = ColorStateList.valueOf(CYAN)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            contentDescription = micContentDesc
            background = roundedBg(ctx, 0x2222d3ee, 999, 0x4422d3ee)
            val pad = dp(ctx, 8)
            setPadding(pad, pad, pad, pad)
            setOnClickListener { onMicClick() }
        }
        container.addView(editText, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        container.addView(
            micBtn,
            LinearLayout.LayoutParams(dp(ctx, 36), dp(ctx, 36)).apply {
                gravity = Gravity.CENTER_VERTICAL
            },
        )
        return container to editText
    }

    /** Primary or secondary tactile pill button with spring press scale. */
    fun pillButton(
        ctx: Context,
        label: String,
        primary: Boolean = true,
        fill: Int = if (primary) CTA_FILL else SURFACE_ALT,
        ink: Int = if (primary) CTA_INK else TEXT,
        strokeColor: Int = if (primary) 0 else BORDER,
    ): Button = object : Button(ctx) {
        override fun setPressed(pressed: Boolean) {
            super.setPressed(pressed)
            val s = if (pressed) 0.965f else 1f
            animate().scaleX(s).scaleY(s)
                .setInterpolator(if (pressed) null else OvershootInterpolator(1.6f))
                .setDuration(if (pressed) 75L else 210L)
                .start()
        }
    }.apply {
        text = label
        isAllCaps = false
        stateListAnimator = null
        letterSpacing = -0.01f
        textSize = if (primary) 15.5f else 14f
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        setTextColor(ink)
        background = roundedBg(ctx, fill, 999, strokeColor)
        gravity = Gravity.CENTER
        minHeight = dp(ctx, if (primary) 54 else 46)
        setPadding(dp(ctx, 22), dp(ctx, 10), dp(ctx, 22), dp(ctx, 10))
    }

    fun actionButton(ctx: Context, label: String, fill: Int, textColor: Int = Color.WHITE): Button =
        pillButton(ctx, label, primary = false, fill = fill, ink = textColor, strokeColor = 0)

    fun badge(ctx: Context, label: String, bg: Int, ink: Int): TextView = TextView(ctx).apply {
        text = label
        textSize = 12f
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        setTextColor(ink)
        background = roundedBg(ctx, bg, 999, 0)
        setPadding(dp(ctx, 10), dp(ctx, 4), dp(ctx, 10), dp(ctx, 4))
    }

    /** Dark OLED dropdown trigger row matching HandsOff's inputs, with trailing chevron. */
    fun selectorRow(
        ctx: Context,
        valueText: String,
        badgeLabel: String? = null,
        badgeBg: Int = 0x2622d3ee,
        badgeColor: Int = CYAN,
        onClick: () -> Unit,
    ): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isClickable = true
        isFocusable = true
        background = roundedBg(ctx, SURFACE_ALT, 12, BORDER)
        setPadding(dp(ctx, 14), dp(ctx, 13), dp(ctx, 12), dp(ctx, 13))
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = dp(ctx, 6)
            bottomMargin = dp(ctx, 10)
        }
        val label = TextView(ctx).apply {
            tag = "value"
            text = valueText
            setTextColor(TEXT)
            textSize = 14.5f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        addView(label, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        if (!badgeLabel.isNullOrBlank()) {
            addView(
                badge(ctx, badgeLabel, badgeBg, badgeColor).apply { tag = "badge" },
                LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                    marginStart = dp(ctx, 8)
                },
            )
        }
        addView(
            android.widget.ImageView(ctx).apply {
                setImageResource(R.drawable.ic_chevron_down)
                contentDescription = "Choose"
            },
            LinearLayout.LayoutParams(dp(ctx, 20), dp(ctx, 20)).apply {
                marginStart = dp(ctx, 8)
            },
        )
        setOnClickListener { onClick() }
    }
}
