// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.overlay

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.balarakesh.handsoff.R
import com.balarakesh.handsoff.copilot.EntityType
import com.balarakesh.handsoff.copilot.ExtractedEntity
import com.balarakesh.handsoff.copilot.ExtractedField
import kotlin.math.roundToInt

/**
 * Translucent Dark OLED Answer Card shared by live sessions and Screen HandsOff.
 * Supports vertical drag, read-aloud toggle, one-tap copy (single field or copy all),
 * structured Extract copy-cards, reply insertion into the focused field, follow-up
 * prompts, and quick entity chips.
 */
internal class AnswerCardView(
    context: Context,
    private val onDragDeltaY: (Int) -> Unit = {},
    private val onDismissRequested: () -> Unit = {},
    private val onInsertRequested: ((String) -> Unit)? = null,
    private val onFollowUpRequested: (() -> Unit)? = null,
    private val onSpeakToggleRequested: ((String) -> Unit)? = null,
) : LinearLayout(context) {
    private val density = resources.displayMetrics.density
    private fun px(dp: Int): Int = (dp * density).roundToInt()

    private val titleView = TextView(context).apply {
        setTextColor(0xff22d3ee.toInt())
        textSize = 12.5f
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    private val speakBtn = TextView(context).apply {
        text = "🔊"
        textSize = 13f
        gravity = Gravity.CENTER
        contentDescription = context.getString(R.string.copilot_speak_cd)
        background = GradientDrawable().apply {
            setColor(0x1fffffff)
            cornerRadius = px(999).toFloat()
        }
        visibility = if (onSpeakToggleRequested != null) View.VISIBLE else View.GONE
        setOnClickListener {
            val payload = currentBody
            if (payload.isNotEmpty()) onSpeakToggleRequested?.invoke(payload)
        }
    }

    private val copyBtn = TextView(context).apply {
        text = context.getString(R.string.answer_card_copy)
        setTextColor(0xff22d3ee.toInt())
        textSize = 12f
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        background = GradientDrawable().apply {
            setColor(0x2222d3ee)
            cornerRadius = px(999).toFloat()
        }
        setPadding(px(10), px(4), px(10), px(4))
        setOnClickListener { copyText(currentBody) }
    }

    private val bodyView = TextView(context).apply {
        setTextColor(Color.WHITE)
        textSize = 14f
        setLineSpacing(px(4).toFloat(), 1f)
    }

    private val fieldsContainer = LinearLayout(context).apply {
        orientation = VERTICAL
        visibility = View.GONE
    }

    private val contentScroll = object : ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val maxH = px(260)
            val hMode = MeasureSpec.getMode(heightMeasureSpec)
            val hSize = MeasureSpec.getSize(heightMeasureSpec)
            val capped = if (hMode == MeasureSpec.UNSPECIFIED) {
                MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST)
            } else {
                MeasureSpec.makeMeasureSpec(minOf(hSize, maxH), MeasureSpec.AT_MOST)
            }
            super.onMeasure(widthMeasureSpec, capped)
        }
    }.apply {
        isVerticalScrollBarEnabled = false
    }

    private val entityScroll = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        visibility = View.GONE
    }
    private val entityRow = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    private val actionsRow = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        visibility = View.GONE
    }

    private val insertBtn = TextView(context).apply {
        text = context.getString(R.string.copilot_insert_btn)
        setTextColor(0xff041016.toInt())
        textSize = 12f
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        background = GradientDrawable().apply {
            setColor(0xff22d3ee.toInt())
            cornerRadius = px(999).toFloat()
        }
        setPadding(px(12), px(6), px(12), px(6))
        visibility = View.GONE
        setOnClickListener {
            val payload = insertablePayload ?: return@setOnClickListener
            onInsertRequested?.invoke(payload)
        }
    }

    private val followUpBtn = TextView(context).apply {
        text = context.getString(R.string.copilot_follow_up_btn)
        setTextColor(0xfff4f6fa.toInt())
        textSize = 12f
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        background = GradientDrawable().apply {
            setColor(0x1fffffff)
            cornerRadius = px(999).toFloat()
            setStroke(maxOf(1, px(1)), 0x33ffffff)
        }
        setPadding(px(12), px(6), px(12), px(6))
        visibility = View.GONE
        setOnClickListener { onFollowUpRequested?.invoke() }
    }

    private var currentBody: String = ""
    private var insertablePayload: String? = null
    private var lastTouchRawY = 0f

    init {
        orientation = VERTICAL
        background = GradientDrawable().apply {
            setColor(0xc2090e17.toInt())
            cornerRadius = px(18).toFloat()
            setStroke(maxOf(1, px(1)), 0x4d22d3ee)
        }
        setPadding(px(14), px(8), px(14), px(12))

        // Drag handle bar (touch & drag vertically in overlay mode)
        val handleWrap = LinearLayout(context).apply {
            gravity = Gravity.CENTER
            setPadding(0, px(2), 0, px(8))
            setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        lastTouchRawY = event.rawY
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dy = (event.rawY - lastTouchRawY).roundToInt()
                        if (dy != 0) {
                            lastTouchRawY = event.rawY
                            onDragDeltaY(dy)
                        }
                        true
                    }
                    else -> false
                }
            }
        }
        handleWrap.addView(
            View(context).apply {
                background = GradientDrawable().apply {
                    setColor(0x55ffffff)
                    cornerRadius = px(99).toFloat()
                }
            },
            LayoutParams(px(36), px(3)),
        )
        addView(handleWrap, LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // Header row: icon + title + Speak + Copy/Copy all + Close
        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(
            ImageView(context).apply {
                setImageResource(R.drawable.ic_handsoff_logo)
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LayoutParams(px(15), px(15)).apply { marginEnd = px(7) },
        )
        header.addView(titleView, LayoutParams(0, WRAP_CONTENT, 1f))
        header.addView(
            speakBtn,
            LayoutParams(px(28), px(28)).apply { marginEnd = px(6) },
        )
        header.addView(
            copyBtn,
            LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = px(6) },
        )

        val closeBtn = TextView(context).apply {
            text = "×"
            setTextColor(0xb3ffffff.toInt())
            textSize = 17f
            gravity = Gravity.CENTER
            contentDescription = context.getString(R.string.answer_card_close)
            background = GradientDrawable().apply {
                setColor(0x1affffff)
                cornerRadius = px(999).toFloat()
            }
            setOnClickListener { onDismissRequested() }
        }
        header.addView(closeBtn, LayoutParams(px(26), px(26)))
        addView(header, LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // Scrollable content body holding either prose text OR structured Extract copy-cards
        val scrollInner = LinearLayout(context).apply {
            orientation = VERTICAL
            addView(
                bodyView,
                LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = px(8) },
            )
            addView(
                fieldsContainer,
                LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = px(8) },
            )
        }
        contentScroll.addView(scrollInner, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(contentScroll, LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // Extracted entity chips (phone, email, URL, date/time)
        entityScroll.addView(entityRow, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        addView(
            entityScroll,
            LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = px(10) },
        )

        // Contextual footer actions (Insert into field / Follow up)
        actionsRow.addView(
            insertBtn,
            LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = px(8) },
        )
        actionsRow.addView(followUpBtn, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        addView(
            actionsRow,
            LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = px(10) },
        )
    }

    fun setSpeaking(active: Boolean) {
        speakBtn.text = if (active) "⏹" else "🔊"
        speakBtn.contentDescription = context.getString(
            if (active) R.string.copilot_stop_speak_cd else R.string.copilot_speak_cd,
        )
        speakBtn.background = GradientDrawable().apply {
            setColor(if (active) 0x3322d3ee else 0x1fffffff)
            cornerRadius = px(999).toFloat()
            if (active) setStroke(maxOf(1, px(1)), 0x9922d3ee.toInt())
        }
    }

    fun setContent(
        title: String,
        body: String,
        insertableText: String? = null,
        entities: List<ExtractedEntity> = emptyList(),
        extractedFields: List<ExtractedField> = emptyList(),
    ) {
        currentBody = body.trim()
        insertablePayload = insertableText?.trim()?.takeIf { it.isNotEmpty() }
        titleView.text = title.trim().ifEmpty { context.getString(R.string.app_name) }
        copyBtn.text = context.getString(
            if (extractedFields.isNotEmpty()) R.string.copilot_copy_all else R.string.answer_card_copy,
        )

        if (extractedFields.isNotEmpty()) {
            bodyView.visibility = View.GONE
            fieldsContainer.removeAllViews()
            extractedFields.forEachIndexed { idx, field ->
                fieldsContainer.addView(
                    buildFieldRow(field),
                    LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                        if (idx > 0) topMargin = px(6)
                    },
                )
            }
            fieldsContainer.visibility = View.VISIBLE
        } else {
            fieldsContainer.visibility = View.GONE
            bodyView.text = currentBody
            bodyView.maxLines = 36
            bodyView.visibility = View.VISIBLE
        }

        entityRow.removeAllViews()
        if (extractedFields.isEmpty() && entities.isNotEmpty()) {
            entities.forEach { entity ->
                val chip = TextView(context).apply {
                    text = entityChipLabel(entity)
                    setTextColor(0xff22d3ee.toInt())
                    textSize = 11.5f
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    background = GradientDrawable().apply {
                        setColor(0x1a22d3ee)
                        cornerRadius = px(999).toFloat()
                        setStroke(maxOf(1, px(1)), 0x4422d3ee)
                    }
                    setPadding(px(10), px(5), px(10), px(5))
                    setOnClickListener { handleEntityClick(entity) }
                }
                entityRow.addView(
                    chip,
                    LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = px(6) },
                )
            }
            entityScroll.visibility = View.VISIBLE
        } else {
            entityScroll.visibility = View.GONE
        }

        val showInsert = insertablePayload != null && onInsertRequested != null
        val showFollowUp = onFollowUpRequested != null
        insertBtn.visibility = if (showInsert) View.VISIBLE else View.GONE
        followUpBtn.visibility = if (showFollowUp) View.VISIBLE else View.GONE
        actionsRow.visibility = if (showInsert || showFollowUp) View.VISIBLE else View.GONE
        contentScroll.scrollTo(0, 0)
    }

    private fun buildFieldRow(field: ExtractedField): LinearLayout = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = GradientDrawable().apply {
            setColor(0x8c141923.toInt())
            cornerRadius = px(12).toFloat()
            setStroke(maxOf(1, px(1)), 0x26ffffff)
        }
        setPadding(px(11), px(8), px(8), px(8))

        val col = LinearLayout(context).apply { orientation = VERTICAL }
        col.addView(
            TextView(context).apply {
                text = field.label.uppercase()
                setTextColor(0xff22d3ee.toInt())
                textSize = 10.5f
                letterSpacing = 0.04f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            },
        )
        col.addView(
            TextView(context).apply {
                text = field.value
                setTextColor(Color.WHITE)
                textSize = 13.5f
                maxLines = 3
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, px(2), px(6), 0)
            },
        )
        addView(col, LayoutParams(0, WRAP_CONTENT, 1f))

        if (field.isUrl && (field.value.startsWith("https://", true) || field.value.startsWith("http://", true))) {
            val openBtn = TextView(context).apply {
                text = "↗"
                setTextColor(0xff22d3ee.toInt())
                textSize = 13f
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    setColor(0x1f22d3ee)
                    cornerRadius = px(999).toFloat()
                }
                setOnClickListener { openSafeUrl(field.value) }
            }
            addView(openBtn, LayoutParams(px(28), px(28)).apply { marginEnd = px(6) })
        }

        val rowCopy = TextView(context).apply {
            text = context.getString(R.string.answer_card_copy)
            setTextColor(0xff22d3ee.toInt())
            textSize = 11.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            background = GradientDrawable().apply {
                setColor(0x2222d3ee)
                cornerRadius = px(999).toFloat()
            }
            setPadding(px(9), px(4), px(9), px(4))
            setOnClickListener { copyText(field.value) }
        }
        addView(rowCopy, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
    }

    private fun entityChipLabel(entity: ExtractedEntity): String {
        val icon = when (entity.type) {
            EntityType.PHONE -> "☎"
            EntityType.EMAIL -> "✉"
            EntityType.URL -> "↗"
            EntityType.DATE_TIME -> "◷"
        }
        val shortVal = if (entity.value.length > 26) entity.value.take(24) + "…" else entity.value
        return "$icon $shortVal"
    }

    private fun handleEntityClick(entity: ExtractedEntity) {
        if (entity.type == EntityType.URL && openSafeUrl(entity.value)) return
        copyText(entity.value)
    }

    private fun openSafeUrl(rawUrl: String): Boolean {
        if (!rawUrl.startsWith("https://", true) && !rawUrl.startsWith("http://", true)) return false
        return runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(rawUrl))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    private fun copyText(value: String) {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return
        runCatching {
            val cm = context.getSystemService(ClipboardManager::class.java)
            cm?.setPrimaryClip(ClipData.newPlainText("Screen HandsOff", trimmed))
            Toast.makeText(context, context.getString(R.string.answer_card_copied), Toast.LENGTH_SHORT).show()
        }
    }
}
