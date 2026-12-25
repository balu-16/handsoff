// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import com.balarakesh.handsoff.R
import com.balarakesh.handsoff.agent.AgentAction
import com.balarakesh.handsoff.agent.AppLauncher
import com.balarakesh.handsoff.agent.InstantCommands
import com.balarakesh.handsoff.copilot.CopilotAction
import com.balarakesh.handsoff.copilot.CopilotContextHolder
import com.balarakesh.handsoff.copilot.CopilotEntityExtractor
import com.balarakesh.handsoff.copilot.CopilotPromptBuilder
import com.balarakesh.handsoff.copilot.CopilotScreenReader
import com.balarakesh.handsoff.copilot.CopilotTurn
import com.balarakesh.handsoff.copilot.ReplyTone
import com.balarakesh.handsoff.copilot.ScreenSnapshot
import com.balarakesh.handsoff.overlay.AnswerCardView
import com.balarakesh.handsoff.providers.ProviderStore
import com.balarakesh.handsoff.providers.SessionMode
import com.balarakesh.handsoff.providers.VisionProviderFactory
import com.balarakesh.handsoff.routines.RoutineDatabase
import com.balarakesh.handsoff.routines.RoutineExecutor
import com.balarakesh.handsoff.routines.RoutineMatcher
import com.balarakesh.handsoff.service.AgentForegroundService
import com.balarakesh.handsoff.service.ControlAccessibilityService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Pure OLED Spotlight Command Bar & 1-Tap Screen Copilot.
 * Launches silently over any app with zero MediaProjection popup:
 * - Reads password-redacted UI text first (Text-First fast path)
 * - Captures a single Accessibility screenshot only for visual screens/queries
 * - Runs instant commands & saved routines offline in < 0.1s
 * - Displays answers in the upgraded draggable AnswerCardView with Insert / Follow up / Entity chips
 */
class SpotlightCopilotActivity : ComponentActivity() {
    private lateinit var store: ProviderStore
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var activeJob: Job? = null

    private var snapshot = ScreenSnapshot()
    private var selectedAction: CopilotAction? = null
    private var selectedTone: ReplyTone = ReplyTone.FRIENDLY
    private val history = mutableListOf<CopilotTurn>()
    private var isClosing = false
    private var lastDragRawY = 0f
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var isSpeaking = false
    private var pendingSpeakText: String? = null

    private lateinit var scrim: FrameLayout
    private lateinit var panel: LinearLayout
    private lateinit var contextBadge: TextView
    private lateinit var safetyBanner: LinearLayout
    private lateinit var noControlsBanner: LinearLayout
    private lateinit var noKeyBanner: LinearLayout
    private lateinit var toneRow: LinearLayout
    private lateinit var commandInput: EditText
    private lateinit var sendBtn: TextView
    private lateinit var loadingRow: LinearLayout
    private lateinit var loadingText: TextView
    private lateinit var answerCard: AnswerCardView

    private val actionChips = LinkedHashMap<CopilotAction, TextView>()
    private val toneChips = LinkedHashMap<ReplyTone, TextView>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = ProviderStore(this)
        snapshot = CopilotContextHolder.consumeFreshOrCapture(this, ControlAccessibilityService.instance)

        buildUi()
        renderContextState()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                dismissAnimated()
            }
        })

        // Smooth GPU-composited entrance
        scrim.alpha = 0f
        panel.alpha = 0f
        panel.translationY = -UiKit.dp(this, 24).toFloat()
        scrim.animate().alpha(1f).setDuration(170L).start()
        panel.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(200L)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        snapshot = CopilotContextHolder.consumeFreshOrCapture(this, ControlAccessibilityService.instance)
        history.clear()
        answerCard.visibility = View.GONE
        loadingRow.visibility = View.GONE
        renderContextState()
    }

    private fun buildUi() {
        scrim = FrameLayout(this).apply {
            setBackgroundColor(0x38000000.toInt())
            isClickable = true
            isFocusable = true
            setOnClickListener { dismissAnimated() }
        }

        val maxPanelWidth = (resources.displayMetrics.widthPixels - UiKit.dp(this, 28))
            .coerceIn(UiKit.dp(this, 260), UiKit.dp(this, 380))

        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            isFocusable = true
            elevation = UiKit.dp(this@SpotlightCopilotActivity, 14).toFloat()
            background = GradientDrawable().apply {
                setColor(0xb3090e17.toInt())
                cornerRadius = UiKit.dp(this@SpotlightCopilotActivity, 20).toFloat()
                setStroke(maxOf(1, UiKit.dp(this@SpotlightCopilotActivity, 1)), 0x5522d3ee)
            }
            setPadding(
                UiKit.dp(this@SpotlightCopilotActivity, 12),
                UiKit.dp(this@SpotlightCopilotActivity, 10),
                UiKit.dp(this@SpotlightCopilotActivity, 12),
                UiKit.dp(this@SpotlightCopilotActivity, 12),
            )
        }

        // Draggable pill handle at top of Screen HandsOff
        val dragTouch = View.OnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastDragRawY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = event.rawY - lastDragRawY
                    lastDragRawY = event.rawY
                    val maxDrag = (scrim.height - panel.height - UiKit.dp(this@SpotlightCopilotActivity, 24))
                        .coerceAtLeast(UiKit.dp(this@SpotlightCopilotActivity, 220))
                        .toFloat()
                    panel.translationY = (panel.translationY + dy).coerceIn(0f, maxDrag)
                    true
                }
                else -> false
            }
        }
        val dragHandleWrap = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, UiKit.dp(this@SpotlightCopilotActivity, 6))
            setOnTouchListener(dragTouch)
        }
        dragHandleWrap.addView(
            View(this).apply {
                background = GradientDrawable().apply {
                    setColor(0x55ffffff)
                    cornerRadius = UiKit.dp(this@SpotlightCopilotActivity, 99).toFloat()
                }
            },
            LinearLayout.LayoutParams(UiKit.dp(this, 34), UiKit.dp(this, 4)),
        )
        panel.addView(dragHandleWrap, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // Compact single-line header: glider + title + inline badge + Mic + Close
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setOnTouchListener(dragTouch)
        }
        header.addView(
            ImageView(this).apply {
                setImageResource(R.drawable.ic_handsoff_logo)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LinearLayout.LayoutParams(UiKit.dp(this, 16), UiKit.dp(this, 16)).apply {
                marginEnd = UiKit.dp(this@SpotlightCopilotActivity, 6)
            },
        )
        val titleWrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleWrap.addView(
            TextView(this).apply {
                text = getString(R.string.copilot_title)
                setTextColor(UiKit.TEXT)
                textSize = 14f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                maxLines = 1
            },
        )
        contextBadge = TextView(this).apply {
            setTextColor(UiKit.CYAN)
            textSize = 11f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(UiKit.dp(this@SpotlightCopilotActivity, 8), 0, UiKit.dp(this@SpotlightCopilotActivity, 6), 0)
        }
        titleWrap.addView(contextBadge, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        header.addView(titleWrap, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

        val micBtn = ImageButton(this).apply {
            setImageResource(android.R.drawable.ic_btn_speak_now)
            imageTintList = ColorStateList.valueOf(UiKit.CYAN)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            contentDescription = getString(R.string.copilot_mic_cd)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x2822d3ee)
                setStroke(maxOf(1, UiKit.dp(this@SpotlightCopilotActivity, 1)), 0x4422d3ee)
            }
            setPadding(UiKit.dp(this@SpotlightCopilotActivity, 6), UiKit.dp(this@SpotlightCopilotActivity, 6), UiKit.dp(this@SpotlightCopilotActivity, 6), UiKit.dp(this@SpotlightCopilotActivity, 6))
            setOnClickListener { switchToVoiceSession() }
        }
        header.addView(
            micBtn,
            LinearLayout.LayoutParams(UiKit.dp(this, 30), UiKit.dp(this, 30)).apply {
                marginEnd = UiKit.dp(this@SpotlightCopilotActivity, 6)
            },
        )

        val closeBtn = TextView(this).apply {
            text = "×"
            setTextColor(UiKit.MUTED)
            textSize = 18f
            gravity = Gravity.CENTER
            contentDescription = getString(R.string.answer_card_close)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x24ffffff)
            }
            setOnClickListener { dismissAnimated() }
        }
        header.addView(closeBtn, LinearLayout.LayoutParams(UiKit.dp(this, 28), UiKit.dp(this, 28)))
        panel.addView(header, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // Safety banner (protected banking/sensitive apps)
        safetyBanner = makeBanner(
            text = getString(R.string.copilot_protected_app),
            bgColor = 0x26f59e0b,
            borderColor = 0x66f59e0b,
            textColor = UiKit.AMBER,
            actionLabel = null,
            onAction = null,
        )
        panel.addView(safetyBanner, topMarginParams(10))

        // Missing Accessibility banner (optional — still lets user run general queries)
        noControlsBanner = makeBanner(
            text = getString(R.string.copilot_no_controls),
            bgColor = 0x1a3b82f6,
            borderColor = 0x443b82f6,
            textColor = UiKit.TEXT,
            actionLabel = getString(R.string.copilot_enable_btn),
            onAction = {
                runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                dismissAnimated()
            },
        )
        panel.addView(noControlsBanner, topMarginParams(10))

        // Missing API key banner (offline commands & routines still work!)
        noKeyBanner = makeBanner(
            text = getString(R.string.copilot_no_key_offline_hint),
            bgColor = 0x26f59e0b,
            borderColor = 0x55f59e0b,
            textColor = UiKit.AMBER,
            actionLabel = getString(R.string.copilot_setup_btn),
            onAction = {
                startActivity(Intent(this, ProviderSettingsActivity::class.java))
                dismissAnimated()
            },
        )
        panel.addView(noKeyBanner, topMarginParams(10))

        // 4 One-Tap Quick Action Chips
        val chipScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
        }
        val chipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val quickSpecs = listOf(
            CopilotAction.SUMMARIZE to getString(R.string.copilot_action_summarize),
            CopilotAction.TRANSLATE to getString(R.string.copilot_action_translate),
            CopilotAction.DRAFT_REPLY to getString(R.string.copilot_action_reply),
            CopilotAction.EXTRACT_DATA to getString(R.string.copilot_action_extract),
        )
        quickSpecs.forEach { (action, label) ->
            val chip = TextView(this).apply {
                text = label
                textSize = 12f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setPadding(
                    UiKit.dp(this@SpotlightCopilotActivity, 11),
                    UiKit.dp(this@SpotlightCopilotActivity, 6),
                    UiKit.dp(this@SpotlightCopilotActivity, 11),
                    UiKit.dp(this@SpotlightCopilotActivity, 6),
                )
                setOnClickListener { onQuickActionClicked(action) }
            }
            actionChips[action] = chip
            chipRow.addView(
                chip,
                LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                    marginEnd = UiKit.dp(this@SpotlightCopilotActivity, 6)
                },
            )
        }
        chipScroll.addView(chipRow, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        panel.addView(chipScroll, topMarginParams(9))

        // Reply tone row (only visible when Draft Reply is selected)
        toneRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        val tones = listOf(
            ReplyTone.FRIENDLY to getString(R.string.copilot_tone_friendly),
            ReplyTone.PROFESSIONAL to getString(R.string.copilot_tone_professional),
            ReplyTone.SHORT to getString(R.string.copilot_tone_short),
        )
        tones.forEach { (tone, label) ->
            val tChip = TextView(this).apply {
                text = label
                textSize = 12f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setPadding(
                    UiKit.dp(this@SpotlightCopilotActivity, 12),
                    UiKit.dp(this@SpotlightCopilotActivity, 5),
                    UiKit.dp(this@SpotlightCopilotActivity, 12),
                    UiKit.dp(this@SpotlightCopilotActivity, 5),
                )
                setOnClickListener {
                    selectedTone = tone
                    updateChipStyles()
                    executeCopilot(CopilotAction.DRAFT_REPLY)
                }
            }
            toneChips[tone] = tChip
            toneRow.addView(
                tChip,
                LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                    marginEnd = UiKit.dp(this@SpotlightCopilotActivity, 6)
                },
            )
        }
        panel.addView(toneRow, topMarginParams(8))

        // Compact translucent silent input bar + Send button
        val inputWrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(0x99161b24.toInt())
                cornerRadius = UiKit.dp(this@SpotlightCopilotActivity, 14).toFloat()
                setStroke(maxOf(1, UiKit.dp(this@SpotlightCopilotActivity, 1)), 0x33ffffff)
            }
            setPadding(
                UiKit.dp(this@SpotlightCopilotActivity, 12),
                UiKit.dp(this@SpotlightCopilotActivity, 3),
                UiKit.dp(this@SpotlightCopilotActivity, 5),
                UiKit.dp(this@SpotlightCopilotActivity, 3),
            )
        }
        commandInput = EditText(this).apply {
            hint = getString(R.string.copilot_input_hint)
            setTextColor(UiKit.TEXT)
            setHintTextColor(0xff9ca3af.toInt())
            textSize = 13.5f
            background = null
            maxLines = 2
            imeOptions = EditorInfo.IME_ACTION_SEND
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    submitCustomQuery()
                    true
                } else {
                    false
                }
            }
        }
        inputWrap.addView(commandInput, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

        sendBtn = TextView(this).apply {
            text = getString(R.string.copilot_send_btn)
            setTextColor(0xff041016.toInt())
            textSize = 12f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            background = GradientDrawable().apply {
                setColor(UiKit.CYAN)
                cornerRadius = UiKit.dp(this@SpotlightCopilotActivity, 999).toFloat()
            }
            setPadding(
                UiKit.dp(this@SpotlightCopilotActivity, 12),
                UiKit.dp(this@SpotlightCopilotActivity, 6),
                UiKit.dp(this@SpotlightCopilotActivity, 12),
                UiKit.dp(this@SpotlightCopilotActivity, 6),
            )
            setOnClickListener { submitCustomQuery() }
        }
        inputWrap.addView(
            sendBtn,
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                marginStart = UiKit.dp(this@SpotlightCopilotActivity, 6)
            },
        )
        panel.addView(inputWrap, topMarginParams(8))

        // Loading indicator row
        loadingRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(UiKit.dp(this@SpotlightCopilotActivity, 4), UiKit.dp(this@SpotlightCopilotActivity, 6), 0, 0)
        }
        loadingRow.addView(
            ProgressBar(this).apply {
                isIndeterminate = true
                indeterminateTintList = ColorStateList.valueOf(UiKit.CYAN)
            },
            LinearLayout.LayoutParams(UiKit.dp(this, 18), UiKit.dp(this, 18)).apply {
                marginEnd = UiKit.dp(this@SpotlightCopilotActivity, 10)
            },
        )
        loadingText = TextView(this).apply {
            setTextColor(UiKit.MUTED)
            textSize = 13.5f
        }
        loadingRow.addView(loadingText, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        panel.addView(loadingRow, topMarginParams(8))

        // Embedded AnswerCardView for crisp consistent result presentation
        answerCard = AnswerCardView(
            context = this,
            onDismissRequested = {
                stopSpeaking()
                answerCard.visibility = View.GONE
            },
            onInsertRequested = { text ->
                stopSpeaking()
                CopilotContextHolder.insertReplyAfterDismiss(this, text)
                dismissAnimated()
            },
            onFollowUpRequested = {
                commandInput.requestFocus()
                val imm = getSystemService(InputMethodManager::class.java)
                imm?.showSoftInput(commandInput, InputMethodManager.SHOW_IMPLICIT)
            },
            onSpeakToggleRequested = { text -> toggleSpeak(text) },
        ).apply {
            visibility = View.GONE
        }
        panel.addView(answerCard, topMarginParams(12))

        val lp = FrameLayout.LayoutParams(maxPanelWidth, WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
        scrim.addView(panel, lp)

        scrim.setOnApplyWindowInsetsListener { _, insets ->
            val bars = insets.getInsets(
                WindowInsets.Type.systemBars() or
                    WindowInsets.Type.displayCutout() or
                    WindowInsets.Type.ime(),
            )
            val navOffsetDp = if (AgentForegroundService.active != null) 56 else 20
            lp.topMargin = bars.top + UiKit.dp(this@SpotlightCopilotActivity, navOffsetDp)
            lp.bottomMargin = bars.bottom + UiKit.dp(this@SpotlightCopilotActivity, 14)
            panel.layoutParams = lp
            insets
        }
        setContentView(scrim)
        scrim.requestApplyInsets()
        updateChipStyles()
    }

    private fun renderContextState() {
        val cfg = store.load()
        val hasControls = ControlAccessibilityService.instance != null
        val needsKey = cfg.providerType.requiresApiKey && cfg.effectiveVisionKey().isBlank()

        contextBadge.text = when {
            snapshot.blockedBySafety -> getString(R.string.copilot_badge_protected)
            snapshot.appLabel.isNotBlank() -> {
                val mode = if (snapshot.preCapturedJpeg != null ||
                    CopilotScreenReader.shouldAttachScreenshot(snapshot.readableText, "", snapshot.packageName)
                ) {
                    getString(R.string.copilot_mode_vision)
                } else {
                    getString(R.string.copilot_mode_text_first)
                }
                "${snapshot.appLabel} · $mode"
            }
            else -> getString(R.string.copilot_badge_ready)
        }
        contextBadge.setTextColor(if (snapshot.blockedBySafety) UiKit.AMBER else UiKit.CYAN)

        safetyBanner.visibility = if (snapshot.blockedBySafety) View.VISIBLE else View.GONE
        noControlsBanner.visibility = if (!hasControls && !snapshot.blockedBySafety) View.VISIBLE else View.GONE
        noKeyBanner.visibility = if (needsKey && !snapshot.blockedBySafety) View.VISIBLE else View.GONE
        updateChipStyles()
    }

    private fun updateChipStyles() {
        val blocked = snapshot.blockedBySafety
        actionChips.forEach { (action, chip) ->
            val active = action == selectedAction
            chip.isEnabled = !blocked
            chip.alpha = if (blocked) 0.45f else 1f
            chip.setTextColor(if (active) UiKit.CYAN else UiKit.TEXT)
            chip.background = GradientDrawable().apply {
                setColor(if (active) 0x3022d3ee else 0x8c181c24.toInt())
                cornerRadius = UiKit.dp(this@SpotlightCopilotActivity, 999).toFloat()
                setStroke(
                    maxOf(1, UiKit.dp(this@SpotlightCopilotActivity, 1)),
                    if (active) UiKit.CYAN else 0x33ffffff,
                )
            }
        }
        toneRow.visibility = if (selectedAction == CopilotAction.DRAFT_REPLY && !blocked) View.VISIBLE else View.GONE
        toneChips.forEach { (tone, chip) ->
            val active = tone == selectedTone
            chip.setTextColor(if (active) 0xff041016.toInt() else UiKit.MUTED)
            chip.background = GradientDrawable().apply {
                setColor(if (active) UiKit.CYAN else 0x1affffff)
                cornerRadius = UiKit.dp(this@SpotlightCopilotActivity, 999).toFloat()
            }
        }
        sendBtn.isEnabled = !blocked
        sendBtn.alpha = if (blocked) 0.5f else 1f
    }

    private fun onQuickActionClicked(action: CopilotAction) {
        if (snapshot.blockedBySafety) return
        hideKeyboard()
        selectedAction = action
        updateChipStyles()
        executeCopilot(action)
    }

    private fun submitCustomQuery() {
        if (snapshot.blockedBySafety) return
        val query = commandInput.text?.toString().orEmpty().trim()
        if (query.isEmpty()) return
        commandInput.setText("")
        hideKeyboard()

        // 1. Offline Saved Routine fast-path (0 tokens, < 0.1s)
        val routine = runCatching {
            RoutineMatcher.findMatch(query, RoutineDatabase(this).listAll())
        }.getOrNull()
        if (routine != null) {
            runOfflineRoutine(routine)
            return
        }

        // 2. Offline Instant Commands fast-path (open app, Wi-Fi, timer, search)
        val instant = InstantCommands.match(query)
        if (instant != null && instant.isNotEmpty() && runInstantLocally(instant)) {
            return
        }

        selectedAction = CopilotAction.CUSTOM
        updateChipStyles()
        executeCopilot(CopilotAction.CUSTOM, customQuery = query)
    }

    private fun runOfflineRoutine(routine: com.balarakesh.handsoff.routines.SavedRoutine) {
        loadingRow.visibility = View.VISIBLE
        loadingText.text = getString(R.string.copilot_running_local, routine.name)
        activeJob?.cancel()
        activeJob = uiScope.launch {
            val report = withContext(Dispatchers.IO) {
                val res = RoutineExecutor.executeSync(applicationContext, routine)
                runCatching { RoutineDatabase(applicationContext).recordRun(routine.id, System.currentTimeMillis()) }
                res
            }
            loadingRow.visibility = View.GONE
            if (report.ok) {
                Toast.makeText(this@SpotlightCopilotActivity, report.summary, Toast.LENGTH_SHORT).show()
                dismissAnimated()
            } else {
                answerCard.setContent(routine.name, report.summary)
                answerCard.visibility = View.VISIBLE
            }
        }
    }

    private fun runInstantLocally(actions: List<AgentAction>): Boolean {
        val first = actions.firstOrNull() ?: return false
        val result: Pair<Boolean, String>? = when (first) {
            is AgentAction.OpenApp -> AppLauncher.openApp(this, first.query)
            is AgentAction.OpenSettings -> AppLauncher.openSettings(this, first.section)
            is AgentAction.WebSearch -> AppLauncher.openWebSearch(this, first.query)
            is AgentAction.OpenUrl -> AppLauncher.openSafeUrl(this, first.url)
            is AgentAction.DeviceShortcut -> AppLauncher.executeDeviceShortcut(this, first.kind, first.value, first.label)
            else -> null
        }
        if (result == null) return false
        if (result.first) {
            Toast.makeText(this, result.second, Toast.LENGTH_SHORT).show()
            dismissAnimated()
        } else {
            answerCard.setContent(getString(R.string.copilot_title), result.second)
            answerCard.visibility = View.VISIBLE
        }
        return true
    }

    private fun executeCopilot(action: CopilotAction, customQuery: String = "") {
        val liveActive = AgentForegroundService.hasActiveLiveVoice()
        // When HandsOff Live is already running, delegate spoken summarize & commands
        // directly to HandsOff Live so there is ONE controller and ZERO voice overlap.
        if (liveActive && (action == CopilotAction.SUMMARIZE || action == CopilotAction.CUSTOM)) {
            val livePrompt = if (action == CopilotAction.SUMMARIZE) {
                "Summarize the current screen concisely and clearly in the screen's language."
            } else {
                customQuery.trim()
            }
            if (livePrompt.isNotEmpty() && AgentForegroundService.dispatchLiveCommand(livePrompt)) {
                Toast.makeText(this, getString(R.string.copilot_sent_to_live), Toast.LENGTH_SHORT).show()
                dismissAnimated()
                return
            }
        }

        val cfg = store.load()
        if (cfg.providerType.requiresApiKey && cfg.effectiveVisionKey().isBlank()) {
            // Zero-key fast path: try Saved Routines & InstantCommands offline before asking for a key!
            if (action == CopilotAction.CUSTOM && customQuery.isNotBlank()) {
                val routines = RoutineDatabase(this).listAll()
                val matchedRoutine = RoutineMatcher.findMatch(customQuery, routines)
                if (matchedRoutine != null) {
                    val report = RoutineExecutor.executeSync(applicationContext, matchedRoutine)
                    answerCard.setContent(getString(R.string.copilot_offline_ran), report.summary)
                    answerCard.visibility = View.VISIBLE
                    return
                }
                val instant = InstantCommands.match(customQuery)
                if (!instant.isNullOrEmpty()) {
                    val results = instant.mapNotNull { act ->
                        when (act) {
                            is AgentAction.OpenApp -> AppLauncher.openApp(applicationContext, act.query).second
                            is AgentAction.OpenSettings -> AppLauncher.openSettings(applicationContext, act.section).second
                            is AgentAction.WebSearch -> AppLauncher.openWebSearch(applicationContext, act.query).second
                            is AgentAction.OpenUrl -> AppLauncher.openSafeUrl(applicationContext, act.url).second
                            is AgentAction.DeviceShortcut -> AppLauncher.executeDeviceShortcut(applicationContext, act.kind, act.value, act.label).second
                            else -> null
                        }
                    }
                    if (results.isNotEmpty()) {
                        answerCard.setContent(getString(R.string.copilot_offline_ran), results.joinToString("\n"))
                        answerCard.visibility = View.VISIBLE
                        return
                    }
                }
            }
            noKeyBanner.visibility = View.VISIBLE
            return
        }
        val title = when (action) {
            CopilotAction.SUMMARIZE -> getString(R.string.copilot_action_summarize)
            CopilotAction.TRANSLATE -> getString(R.string.copilot_action_translate)
            CopilotAction.DRAFT_REPLY -> getString(R.string.copilot_action_reply)
            CopilotAction.EXTRACT_DATA -> getString(R.string.copilot_action_extract)
            CopilotAction.CUSTOM -> snapshot.appLabel.ifBlank { getString(R.string.copilot_title) }
        }

        loadingRow.visibility = View.VISIBLE
        loadingText.text = if (snapshot.appLabel.isNotBlank()) {
            getString(R.string.copilot_reading_app, snapshot.appLabel)
        } else {
            getString(R.string.copilot_thinking)
        }
        answerCard.visibility = View.GONE

        activeJob?.cancel()
        stopSpeaking()
        activeJob = uiScope.launch {
            val startedMs = System.currentTimeMillis()
            try {
                val outcome = withContext(Dispatchers.IO) {
                    val ax = ControlAccessibilityService.instance
                    val wantsVision = snapshot.preCapturedJpeg != null ||
                        CopilotScreenReader.shouldAttachScreenshot(snapshot.readableText, customQuery, snapshot.packageName)
                    val jpeg = if (wantsVision) CopilotScreenReader.captureBestJpeg(snapshot, ax) else null
                    if (action != CopilotAction.CUSTOM && !snapshot.hasScreenContext() && jpeg == null) {
                        return@withContext null
                    }
                    val sysPrompt = CopilotPromptBuilder.buildSystemPrompt(action, selectedTone)
                    val userPrompt = CopilotPromptBuilder.buildUserPrompt(
                        action = action,
                        snapshot = snapshot,
                        customQuery = customQuery,
                        tone = selectedTone,
                        history = if (action == CopilotAction.CUSTOM) history.toList() else emptyList(),
                    )
                    val provider = VisionProviderFactory.createResilient(cfg)
                    val text = provider.generateText(
                        systemPrompt = sysPrompt,
                        userPrompt = userPrompt,
                        screenshotJpeg = jpeg,
                        maxOutputTokens = 1024,
                    )
                    text to (jpeg != null)
                }

                loadingRow.visibility = View.GONE
                if (outcome == null) {
                    answerCard.setContent(
                        title = getString(R.string.copilot_title),
                        body = getString(R.string.copilot_no_screen_data),
                    )
                    answerCard.visibility = View.VISIBLE
                    return@launch
                }
                val (reply, usedVision) = outcome
                val elapsedMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(1L)
                val cleanReply = CopilotPromptBuilder.cleanDisplayText(reply)
                if (action == CopilotAction.CUSTOM && customQuery.isNotEmpty()) {
                    history += CopilotTurn(customQuery, cleanReply)
                }
                val extractedFields = if (action == CopilotAction.EXTRACT_DATA) {
                    CopilotPromptBuilder.parseExtractedFields(cleanReply)
                } else {
                    emptyList()
                }
                val entities = if (extractedFields.isEmpty() && (action == CopilotAction.SUMMARIZE || action == CopilotAction.CUSTOM)) {
                    CopilotEntityExtractor.extract(cleanReply)
                } else {
                    emptyList()
                }
                val insertable = if (action == CopilotAction.DRAFT_REPLY) cleanReply else null
                val modeTag = if (usedVision) getString(R.string.copilot_mode_vision) else getString(R.string.copilot_mode_text_first)
                val cardTitle = "$title · $modeTag · ${elapsedMs}ms"

                answerCard.setContent(
                    title = cardTitle,
                    body = cleanReply,
                    insertableText = insertable,
                    entities = entities,
                    extractedFields = extractedFields,
                )
                answerCard.visibility = View.VISIBLE
                if (action == CopilotAction.SUMMARIZE && !AgentForegroundService.hasActiveLiveVoice()) {
                    speakText(cleanReply)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                loadingRow.visibility = View.GONE
                val msg = e.message?.take(220) ?: "Request failed"
                answerCard.setContent(getString(R.string.copilot_title), msg)
                answerCard.visibility = View.VISIBLE
            }
        }
    }

    private fun switchToVoiceSession() {
        val cfg = store.load()
        val hasMic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val ax = ControlAccessibilityService.instance
        if (hasMic && ax != null && ax.canTakeScreenshotNow() && cfg.useZeroPromptCapture &&
            cfg.validateForMode(SessionMode.GEMINI_LIVE) == null
        ) {
            startForegroundService(
                Intent(this, AgentForegroundService::class.java)
                    .putExtra(AgentForegroundService.EXTRA_MODE, SessionMode.GEMINI_LIVE.id)
                    .putExtra(AgentForegroundService.EXTRA_TASK, "")
                    .putExtra(AgentForegroundService.EXTRA_STAY_IN_APP, true),
            )
        } else {
            startActivity(
                Intent(this, MainActivity::class.java)
                    .putExtra(MainActivity.EXTRA_AUTO_START, true)
                    .putExtra(MainActivity.EXTRA_STAY_IN_APP, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            )
        }
        dismissAnimated()
    }

    private fun makeBanner(
        text: String,
        bgColor: Int,
        borderColor: Int,
        textColor: Int,
        actionLabel: String?,
        onAction: (() -> Unit)?,
    ): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        visibility = View.GONE
        background = GradientDrawable().apply {
            setColor(bgColor)
            cornerRadius = UiKit.dp(this@SpotlightCopilotActivity, 12).toFloat()
            setStroke(maxOf(1, UiKit.dp(this@SpotlightCopilotActivity, 1)), borderColor)
        }
        setPadding(
            UiKit.dp(this@SpotlightCopilotActivity, 12),
            UiKit.dp(this@SpotlightCopilotActivity, 8),
            UiKit.dp(this@SpotlightCopilotActivity, 12),
            UiKit.dp(this@SpotlightCopilotActivity, 8),
        )
        addView(
            TextView(this@SpotlightCopilotActivity).apply {
                this.text = text
                setTextColor(textColor)
                textSize = 12.5f
            },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f),
        )
        if (actionLabel != null && onAction != null) {
            addView(
                TextView(this@SpotlightCopilotActivity).apply {
                    this.text = actionLabel
                    setTextColor(UiKit.CYAN)
                    textSize = 12.5f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setPadding(UiKit.dp(this@SpotlightCopilotActivity, 10), UiKit.dp(this@SpotlightCopilotActivity, 4), 0, UiKit.dp(this@SpotlightCopilotActivity, 4))
                    setOnClickListener { onAction() }
                },
            )
        }
    }

    private fun topMarginParams(dpVal: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = UiKit.dp(this@SpotlightCopilotActivity, dpVal)
        }

    private fun hideKeyboard() {
        val imm = getSystemService(InputMethodManager::class.java)
        imm?.hideSoftInputFromWindow(commandInput.windowToken, 0)
    }

    private fun toggleSpeak(text: String) {
        if (isSpeaking) {
            stopSpeaking()
        } else {
            speakText(text)
        }
    }

    private fun speakText(rawText: String) {
        if (AgentForegroundService.hasActiveLiveVoice()) return
        val text = CopilotPromptBuilder.cleanDisplayText(rawText)
        if (text.isEmpty()) return
        val existing = tts
        if (existing == null) {
            pendingSpeakText = text
            tts = TextToSpeech(this) { status ->
                runOnUiThread {
                    if (status == TextToSpeech.SUCCESS) {
                        ttsReady = true
                        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                            override fun onStart(utteranceId: String?) {
                                runOnUiThread {
                                    isSpeaking = true
                                    answerCard.setSpeaking(true)
                                }
                            }
                            override fun onDone(utteranceId: String?) {
                                runOnUiThread {
                                    isSpeaking = false
                                    answerCard.setSpeaking(false)
                                }
                            }
                            @Deprecated("Deprecated in Java")
                            override fun onError(utteranceId: String?) {
                                runOnUiThread {
                                    isSpeaking = false
                                    answerCard.setSpeaking(false)
                                }
                            }
                        })
                        val queued = pendingSpeakText
                        pendingSpeakText = null
                        if (!queued.isNullOrEmpty() && !isClosing) {
                            dispatchTts(queued)
                        }
                    } else {
                        pendingSpeakText = null
                    }
                }
            }
            return
        }
        if (ttsReady) {
            dispatchTts(text)
        } else {
            pendingSpeakText = text
        }
    }

    private fun dispatchTts(text: String) {
        val engine = tts ?: return
        val locale = if (CopilotPromptBuilder.isPredominantlyArabic(text)) Locale("ar") else Locale.US
        runCatching { engine.language = locale }
        isSpeaking = true
        answerCard.setSpeaking(true)
        engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "handsoff_copilot_tts")
    }

    private fun stopSpeaking() {
        pendingSpeakText = null
        isSpeaking = false
        runCatching { tts?.stop() }
        if (::answerCard.isInitialized) {
            answerCard.setSpeaking(false)
        }
    }

    private fun dismissAnimated() {
        if (isClosing) return
        isClosing = true
        activeJob?.cancel()
        stopSpeaking()
        hideKeyboard()
        scrim.animate().alpha(0f).setDuration(140L).start()
        panel.animate()
            .alpha(0f)
            .translationY(panel.translationY - UiKit.dp(this, 16).toFloat())
            .setDuration(150L)
            .withEndAction {
                finish()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
                } else {
                    @Suppress("DEPRECATION")
                    overridePendingTransition(0, 0)
                }
            }
            .start()
    }

    override fun onDestroy() {
        activeJob?.cancel()
        stopSpeaking()
        runCatching { tts?.shutdown() }
        tts = null
        uiScope.cancel()
        super.onDestroy()
    }
}
