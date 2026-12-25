// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.overlay

import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
import android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
import android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
import android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
import android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
import android.view.WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
import android.widget.FrameLayout
import android.widget.TextView
import com.balarakesh.handsoff.R
import com.balarakesh.handsoff.copilot.CopilotContextHolder
import com.balarakesh.handsoff.service.ControlAccessibilityService
import com.balarakesh.handsoff.ui.SpotlightCopilotActivity
import kotlin.math.roundToInt

/**
 * Coordinates HandsOff's Accessibility overlay windows:
 * floating HUD pill (touchable Stop button), cyan glider cursor, highlight ink rings,
 * transient reply capsule (default), opt-in draggable OLED Answer Card, and confirmation card.
 */
class OverlayManager(
    private val service: ControlAccessibilityService,
    announcementMs: Long = 3500L,
    private val useAnswerCard: Boolean = false,
    private val onStopRequested: () -> Unit = {},
) : AutoCloseable {
    private val windowMgr = service.getSystemService(WindowManager::class.java)!!
    private val density = service.resources.displayMetrics.density
    private fun px(dp: Int): Int = (dp * density).roundToInt()

    private val screenHeight = windowMgr.maximumWindowMetrics.bounds.height()
    private val safeTop = windowMgr.maximumWindowMetrics.windowInsets
        .getInsetsIgnoringVisibility(WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout())
        .top

    private val inkCanvas = InkView(service)
    private val cursorOverlay = PointerView(service)
    private val statusBanner = BannerView(service, displayDurationMs = announcementMs)
    private val floatingPill = FloatingHudPill(
        context = service,
        onStop = onStopRequested,
        onGliderTap = { openScreenCopilot() },
    )
    val confirm = ConfirmOverlay(service)

    private var answerCard: AnswerCardView? = null
    private var answerCardParams: WindowManager.LayoutParams? = null

    private val passthroughRoot = FrameLayout(service).apply {
        clipChildren = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        addView(inkCanvas, MATCH_PARENT, MATCH_PARENT)
        addView(
            statusBanner,
            FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                setMargins(px(16), safeTop + px(58), px(16), px(48))
            },
        )
    }

    init {
        cursorOverlay.setSafeTop(safeTop)
        floatingPill.onDockSlotMoved = { cx, cy -> cursorOverlay.setDockTarget(cx, cy) }
        cursorOverlay.connecting()
        // Window 1: ink highlights & status banner (non-touchable).
        windowMgr.addView(passthroughRoot, makeParams(MATCH_PARENT, MATCH_PARENT, FLAG_NOT_TOUCHABLE or FLAG_KEEP_SCREEN_ON))
        // Window 2: floating HUD pill (touchable for Stop button).
        windowMgr.addView(
            floatingPill,
            makeParams(WRAP_CONTENT, WRAP_CONTENT, 0).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = safeTop + px(8)
            },
        )
        // Window 3: glider cursor ABOVE the pill so it sits cleanly inside the left dock slot while passing all touches through.
        windowMgr.addView(cursorOverlay, makeParams(MATCH_PARENT, MATCH_PARENT, FLAG_NOT_TOUCHABLE))
    }

    fun setPillState(label: String, accentColor: Int = 0xff22d3ee.toInt()) {
        floatingPill.setState(label, accentColor)
        cursorOverlay.setAccentColor(accentColor)
    }

    fun setCursorBusy(busy: Boolean) {
        cursorOverlay.setBusy(busy)
    }

    fun returnCursorToDock() {
        cursorOverlay.returnToDockNow()
    }

    private fun openScreenCopilot() {
        runCatching {
            CopilotContextHolder.captureBeforeLaunch(service, service)
            val intent = Intent(service, SpotlightCopilotActivity::class.java)
                .addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION,
                )
            service.startActivity(intent)
        }
    }

    fun connected(voice: Boolean) {
        if (voice) cursorOverlay.greet() else cursorOverlay.finishConnecting()
    }

    fun announce(message: String): Boolean {
        val cleaned = message.trim()
        if (cleaned.isEmpty()) return false
        if (useAnswerCard) {
            return showAnswer("", cleaned)
        }
        return statusBanner.show(cleaned).also { shown ->
            if (shown) cursorOverlay.dismissGreeting()
        }
    }

    fun showAnswer(title: String, text: String): Boolean {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return false
        cursorOverlay.dismissGreeting()
        if (!useAnswerCard) {
            val combined = if (title.isNotBlank()) "$title: $cleaned" else cleaned
            return statusBanner.show(combined)
        }
        statusBanner.dismiss()
        val existing = answerCard
        if (existing != null && existing.parent != null) {
            existing.setContent(title, cleaned)
            return true
        }
        val cardWidth = (windowMgr.maximumWindowMetrics.bounds.width() - px(32)).coerceIn(px(260), px(420))
        val params = makeParams(cardWidth, WRAP_CONTENT, 0).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = safeTop + px(62)
        }
        val card = AnswerCardView(
            context = service,
            onDragDeltaY = { dy ->
                val p = answerCardParams ?: return@AnswerCardView
                val maxY = (screenHeight - px(160)).coerceAtLeast(safeTop + px(62))
                p.y = (p.y + dy).coerceIn(safeTop + px(56), maxY)
                answerCard?.takeIf { it.parent != null }?.let { v ->
                    runCatching { windowMgr.updateViewLayout(v, p) }
                }
            },
            onDismissRequested = { dismissAnswerCard() },
        )
        card.setContent(title, cleaned)
        answerCard = card
        answerCardParams = params
        return runCatching {
            windowMgr.addView(card, params)
            true
        }.getOrDefault(false)
    }

    fun dismissAnswerCard() {
        val card = answerCard ?: return
        answerCard = null
        answerCardParams = null
        if (card.parent != null) {
            runCatching { windowMgr.removeViewImmediate(card) }
        }
    }

    fun highlight(x: Float, y: Float, radius: Float = 36f, label: String = "", colorHex: String = "#22D3EE"): Boolean {
        if (!passthroughRoot.isAttachedToWindow) return false
        return inkCanvas.addHighlight(x, y, radius, label, colorHex).also { shown ->
            if (shown) cursorOverlay.dismissGreeting()
        }
    }

    fun clearInk() {
        inkCanvas.clear()
        statusBanner.dismiss()
    }

    fun point(x: Float, y: Float, press: Boolean, travelMs: Long = 65L) {
        cursorOverlay.point(x, y, press, travelMs)
    }

    fun drag(fromX: Float, fromY: Float, toX: Float, toY: Float, durationMs: Long = 200L) {
        cursorOverlay.drag(fromX, fromY, toX, toY, durationMs)
    }

    fun targetChanged(available: Boolean) {
        inkCanvas.clear()
        statusBanner.dismiss()
        cursorOverlay.targetChanged(available)
    }

    fun showEndPill(message: String): Boolean {
        if (ControlAccessibilityService.instance !== service || passthroughRoot.parent == null) return false
        close()
        val glider = service.getDrawable(R.drawable.ic_cursor)?.apply { setBounds(0, 0, px(18), px(18)) }
        val pill = TextView(service).apply {
            text = message
            setTextColor(Color.WHITE)
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(0xe60c1017.toInt())
                cornerRadius = px(999).toFloat()
                setStroke(maxOf(1, px(1)), 0x33ffffff)
            }
            if (glider != null) setCompoundDrawables(glider, null, null, null)
            compoundDrawablePadding = px(8)
            setPadding(px(16), px(9), px(16), px(9))
        }
        windowMgr.addView(
            pill,
            makeParams(WRAP_CONTENT, WRAP_CONTENT, FLAG_NOT_TOUCHABLE).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = safeTop + px(8)
            },
        )
        service.keepEndPill(pill, 4200L)
        return true
    }

    override fun close() {
        confirm.dismiss()
        dismissAnswerCard()
        VoiceLevels.reset()
        inkCanvas.clear()
        statusBanner.dismiss()
        cursorOverlay.hide()
        if (cursorOverlay.parent != null) {
            runCatching { windowMgr.removeViewImmediate(cursorOverlay) }
        }
        if (floatingPill.parent != null) {
            runCatching { windowMgr.removeViewImmediate(floatingPill) }
        }
        if (passthroughRoot.parent != null) {
            runCatching { windowMgr.removeViewImmediate(passthroughRoot) }
        }
    }

    private fun makeParams(w: Int, h: Int, extraFlags: Int): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            w,
            h,
            TYPE_ACCESSIBILITY_OVERLAY,
            FLAG_NOT_FOCUSABLE or FLAG_LAYOUT_IN_SCREEN or extraFlags,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            setFitInsetsTypes(0)
            layoutInDisplayCutoutMode = LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
}
