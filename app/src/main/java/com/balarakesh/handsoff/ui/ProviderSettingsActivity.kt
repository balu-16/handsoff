// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.ui

import android.content.ClipboardManager
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import com.balarakesh.handsoff.R
import com.balarakesh.handsoff.accessibility.ShizukuRebinder
import com.balarakesh.handsoff.providers.ModelCatalog
import com.balarakesh.handsoff.providers.OpenRouterOAuth
import com.balarakesh.handsoff.providers.ProviderConfig
import com.balarakesh.handsoff.providers.ProviderStore
import com.balarakesh.handsoff.providers.ProviderType
import com.balarakesh.handsoff.providers.SessionMode
import com.balarakesh.handsoff.providers.SmartModelSelector
import com.balarakesh.handsoff.providers.SpeedProfile
import com.balarakesh.handsoff.providers.VisionProviderFactory
import com.balarakesh.handsoff.service.KeepAliveService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Refined Dark OLED Provider & Model settings:
 * - Clean vertical provider cards showing connection state & masked key fingerprints
 * - Seamless 1-tap OpenRouter OAuth PKCE or AI Studio / Groq key paste
 * - Google AI Studio key powers Gemini Live Voice automatically by default (no duplicate key field)
 * - Searchable Dark OLED bottom sheets for ALL provider & model pickers (zero stock Spinners)
 * - Auto-fetches live models on sign-in/paste and auto-picks fast Vision, Thinking & Live models
 */
class ProviderSettingsActivity : ComponentActivity() {
    companion object {
        const val EXTRA_ONBOARDING = "onboarding"
    }

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var store: ProviderStore
    private lateinit var currentConfig: ProviderConfig
    private var selectedType: ProviderType = ProviderType.GEMINI
    private var isOnboarding = false
    private var editingKey = false

    private val oauth = OpenRouterOAuth()
    private var activeOAuth: OpenRouterOAuth.Session? = null
    private var fetchDebounceJob: Job? = null
    private var suppressWatcher = false

    private lateinit var providerListContainer: LinearLayout
    private lateinit var activeProviderRow: LinearLayout
    private lateinit var connectionCard: LinearLayout
    private lateinit var connectHeaderIcon: ImageView
    private lateinit var connectHeaderTitle: TextView
    private lateinit var connectHeaderHint: TextView
    private lateinit var connectedBanner: LinearLayout
    private lateinit var connectedKeyLabel: TextView
    private lateinit var connectedRoleBadge: TextView
    private lateinit var keyEntrySection: LinearLayout
    private lateinit var oauthBtn: Button
    private lateinit var orDivider: TextView
    private lateinit var primaryKeyActionBtn: Button
    private lateinit var getKeyBtn: Button
    private lateinit var baseUrlContainer: LinearLayout
    private lateinit var baseUrlInput: EditText
    private lateinit var apiKeyContainer: LinearLayout
    private lateinit var apiKeyInput: EditText
    private lateinit var autoStatus: TextView

    private lateinit var modelsCard: LinearLayout
    private lateinit var liveModelRowContainer: LinearLayout
    private lateinit var liveModelRow: LinearLayout
    private lateinit var visionModelRow: LinearLayout
    private lateinit var thinkingModelRow: LinearLayout
    private lateinit var fallbackNote: TextView
    private lateinit var testStatus: TextView

    private lateinit var confirmSwitch: Switch
    private lateinit var speakSwitch: Switch
    private lateinit var memorySwitch: Switch
    private lateinit var answerCardSwitch: Switch
    private lateinit var stayInAppSwitch: Switch
    private lateinit var assistSpotlightSwitch: Switch
    private lateinit var zeroPromptCaptureSwitch: Switch
    private lateinit var keepAliveSwitch: Switch
    private lateinit var shizukuSwitch: Switch
    private lateinit var speedProfileRow: LinearLayout
    private lateinit var maxStepsInput: EditText

    private var currentSpeedProfile: SpeedProfile = SpeedProfile.AUTO
    private var currentVisionModel: String = ""
    private var currentThinkingModel: String = ""
    private var currentLiveModel: String = ProviderConfig.DEFAULT_GEMINI_LIVE_MODEL
    private var autoFallbacks: List<String> = emptyList()
    private var fetchedVisionModels: List<ModelCatalog.ModelItem> = emptyList()
    private var fetchedLiveModels: List<ModelCatalog.ModelItem> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        isOnboarding = intent.getBooleanExtra(EXTRA_ONBOARDING, false)
        store = ProviderStore(this)
        currentConfig = store.load()
        selectedType = currentConfig.providerType
        currentVisionModel = currentConfig.visionModel
        currentThinkingModel = currentConfig.thinkingModel
        currentLiveModel = currentConfig.geminiLiveModel
        currentSpeedProfile = currentConfig.speedProfile
        autoFallbacks = currentConfig.fallbackModels

        val scroll = ScrollView(this).apply {
            setBackgroundColor(UiKit.BG)
            isFillViewport = true
        }
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(content, MATCH_PARENT, WRAP_CONTENT)
        UiKit.applySystemBarPadding(scroll, content, horizDp = 22, topExtraDp = 12, bottomExtraDp = 28)

        // Header
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, UiKit.dp(this@ProviderSettingsActivity, 16))
        }
        header.addView(UiKit.backButton(this) { finish() }, LinearLayout.LayoutParams(UiKit.dp(this, 42), UiKit.dp(this, 42)))
        header.addView(
            UiKit.pageTitle(this, getString(if (isOnboarding) R.string.setup_provider_title else R.string.settings_title)).apply {
                textSize = 22f
                setPadding(UiKit.dp(this@ProviderSettingsActivity, 12), 0, 0, 0)
            },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f),
        )
        content.addView(header)

        // Active provider quick selector (styled Dark OLED sheet)
        val activeLabel = UiKit.caption(this, "Active provider").apply {
            setPadding(UiKit.dp(this@ProviderSettingsActivity, 2), 0, 0, 0)
        }
        content.addView(activeLabel)
        activeProviderRow = UiKit.selectorRow(this, selectedType.displayName) {
            showProviderPickerSheet()
        }
        content.addView(activeProviderRow)

        // Connected keys overview stack
        providerListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, UiKit.dp(this@ProviderSettingsActivity, 2), 0, UiKit.dp(this@ProviderSettingsActivity, 8))
        }
        content.addView(providerListContainer)

        // Dedicated connection card for the selected provider
        connectionCard = UiKit.card(this)
        val cardHead = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        connectHeaderIcon = ImageView(this).apply {
            setImageResource(providerIconRes(selectedType))
            imageTintList = ColorStateList.valueOf(accentFor(selectedType))
            contentDescription = null
        }
        cardHead.addView(
            connectHeaderIcon,
            LinearLayout.LayoutParams(UiKit.dp(this, 22), UiKit.dp(this, 22)).apply {
                marginEnd = UiKit.dp(this@ProviderSettingsActivity, 9)
            },
        )
        connectHeaderTitle = UiKit.sectionTitle(this, "").apply { setPadding(0, 0, 0, 0) }
        cardHead.addView(connectHeaderTitle, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        connectedRoleBadge = UiKit.badge(this, "Live Voice", 0x2622d3ee, UiKit.CYAN).apply {
            visibility = View.GONE
        }
        cardHead.addView(connectedRoleBadge)
        connectionCard.addView(cardHead)

        connectHeaderHint = UiKit.caption(this, "").apply {
            setPadding(0, UiKit.dp(this@ProviderSettingsActivity, 4), 0, UiKit.dp(this@ProviderSettingsActivity, 10))
        }
        connectionCard.addView(connectHeaderHint)

        // Connected state banner (shown when a key is already saved & user isn't replacing it)
        connectedBanner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = UiKit.roundedBg(this@ProviderSettingsActivity, 0x1a22c55e, 14, 0x5522c55e)
            setPadding(UiKit.dp(this@ProviderSettingsActivity, 14), UiKit.dp(this@ProviderSettingsActivity, 12), UiKit.dp(this@ProviderSettingsActivity, 12), UiKit.dp(this@ProviderSettingsActivity, 12))
            visibility = View.GONE
        }
        val connLeft = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        connLeft.addView(
            TextView(this).apply {
                text = "Connected"
                setTextColor(UiKit.GREEN)
                textSize = 14f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            },
        )
        connectedKeyLabel = UiKit.caption(this, "").apply { textSize = 12.5f }
        connLeft.addView(connectedKeyLabel)
        connectedBanner.addView(connLeft, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

        val replaceLink = miniAction("Replace", UiKit.TEXT) {
            editingKey = true
            renderConnectionState()
        }
        val disconnectLink = miniAction("Disconnect", UiKit.DANGER) {
            confirmDisconnect(selectedType)
        }
        connectedBanner.addView(replaceLink)
        connectedBanner.addView(disconnectLink)
        connectionCard.addView(connectedBanner)

        // Key / OAuth entry section
        keyEntrySection = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        oauthBtn = UiKit.pillButton(this, "Sign in with OpenRouter", primary = true).apply {
            setOnClickListener { startOpenRouterOAuth() }
        }
        keyEntrySection.addView(oauthBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        orDivider = UiKit.caption(this, "or connect with an API key").apply {
            gravity = Gravity.CENTER
            textSize = 12.5f
            setPadding(0, UiKit.dp(this@ProviderSettingsActivity, 12), 0, UiKit.dp(this@ProviderSettingsActivity, 8))
        }
        keyEntrySection.addView(orDivider)

        primaryKeyActionBtn = UiKit.pillButton(this, "Paste API key", primary = true).apply {
            setOnClickListener { pasteKeyFromClipboard() }
        }
        keyEntrySection.addView(primaryKeyActionBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        getKeyBtn = UiKit.pillButton(this, "Get free API key", primary = false).apply {
            setOnClickListener { openKeyPortal() }
        }
        keyEntrySection.addView(
            getKeyBtn,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = UiKit.dp(this@ProviderSettingsActivity, 8)
            },
        )

        baseUrlContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, UiKit.dp(this@ProviderSettingsActivity, 10), 0, 0)
        }
        baseUrlContainer.addView(UiKit.caption(this, "Server URL"))
        baseUrlInput = UiKit.field(this, "http://192.168.1.100:11434/v1").apply {
            setText(currentConfig.baseUrl)
        }
        baseUrlContainer.addView(baseUrlInput)
        keyEntrySection.addView(baseUrlContainer)

        apiKeyContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, UiKit.dp(this@ProviderSettingsActivity, 6), 0, 0)
        }
        apiKeyContainer.addView(UiKit.caption(this, "API key (encrypted on-device)"))
        apiKeyInput = UiKit.field(this, "Paste key here — models auto-load", password = true).apply {
            setText(currentConfig.apiKey)
        }
        apiKeyContainer.addView(apiKeyInput)
        keyEntrySection.addView(apiKeyContainer)

        connectionCard.addView(keyEntrySection)

        autoStatus = UiKit.caption(this, "").apply {
            setPadding(0, UiKit.dp(this@ProviderSettingsActivity, 8), 0, 0)
        }
        connectionCard.addView(autoStatus)
        content.addView(connectionCard)

        // Models Card (all pickers use custom Dark OLED bottom sheets)
        modelsCard = UiKit.card(this)
        val modelsHead = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        modelsHead.addView(UiKit.sectionTitle(this, "Models"), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        modelsHead.addView(
            miniAction("Refresh list", UiKit.CYAN) { fetchModelsNow(autoPick = true) },
        )
        modelsCard.addView(modelsHead)

        liveModelRowContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        liveModelRowContainer.addView(
            UiKit.caption(this, "Gemini Live Voice (uses your Google AI Studio key)").apply {
                setPadding(0, UiKit.dp(this@ProviderSettingsActivity, 6), 0, 0)
            },
        )
        liveModelRow = UiKit.selectorRow(this, currentLiveModel, badgeLabel = "LIVE") {
            showLiveModelSheet()
        }
        liveModelRowContainer.addView(liveModelRow)
        modelsCard.addView(liveModelRowContainer)

        modelsCard.addView(UiKit.caption(this, "Fast Vision model"))
        visionModelRow = UiKit.selectorRow(this, currentVisionModel) {
            showVisionModelSheet()
        }
        modelsCard.addView(visionModelRow)

        modelsCard.addView(UiKit.caption(this, "Thinking recovery model (optional)"))
        thinkingModelRow = UiKit.selectorRow(this, currentThinkingModel.ifBlank { "Same as vision" }) {
            showThinkingModelSheet()
        }
        modelsCard.addView(thinkingModelRow)

        fallbackNote = UiKit.caption(this, "").apply {
            textSize = 12.5f
            setPadding(0, UiKit.dp(this@ProviderSettingsActivity, 2), 0, UiKit.dp(this@ProviderSettingsActivity, 8))
        }
        modelsCard.addView(fallbackNote)

        testStatus = UiKit.caption(this, "").apply {
            setPadding(0, 0, 0, UiKit.dp(this@ProviderSettingsActivity, 8))
        }
        modelsCard.addView(testStatus)

        val testRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val testBtn = UiKit.pillButton(this, "Verify connection", primary = false).apply {
            setOnClickListener { runConnectionTest() }
        }
        val benchBtn = UiKit.pillButton(this, getString(R.string.speed_benchmark_btn), primary = false).apply {
            setOnClickListener { runFastestBenchmark() }
        }
        testRow.addView(
            testBtn,
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                marginEnd = UiKit.dp(this@ProviderSettingsActivity, 8)
            },
        )
        testRow.addView(benchBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        modelsCard.addView(testRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        content.addView(modelsCard)

        // Safety & Behavior (shown outside quick onboarding)
        if (!isOnboarding) {
            val safetyCard = UiKit.card(this)
            safetyCard.addView(UiKit.sectionTitle(this, "Safety & Behavior"))
            confirmSwitch = Switch(this).apply {
                text = "Ask before Send / Delete / Pay / Submit"
                setTextColor(UiKit.TEXT)
                isChecked = currentConfig.confirmationsEnabled
                setPadding(0, UiKit.dp(this@ProviderSettingsActivity, 6), 0, UiKit.dp(this@ProviderSettingsActivity, 6))
            }
            speakSwitch = Switch(this).apply {
                text = "Speak replies aloud (Android TTS)"
                setTextColor(UiKit.TEXT)
                isChecked = currentConfig.speakReplies
                setPadding(0, UiKit.dp(this@ProviderSettingsActivity, 6), 0, UiKit.dp(this@ProviderSettingsActivity, 6))
            }
            memorySwitch = Switch(this).apply {
                text = "Enable on-device memory & learning"
                setTextColor(UiKit.TEXT)
                isChecked = currentConfig.memoryEnabled
                setPadding(0, UiKit.dp(this@ProviderSettingsActivity, 6), 0, UiKit.dp(this@ProviderSettingsActivity, 6))
            }
            answerCardSwitch = Switch(this).apply {
                text = getString(R.string.setting_answer_card)
                setTextColor(UiKit.TEXT)
                isChecked = currentConfig.useAnswerCard
                setPadding(0, UiKit.dp(this@ProviderSettingsActivity, 6), 0, UiKit.dp(this@ProviderSettingsActivity, 6))
            }
            stayInAppSwitch = Switch(this).apply {
                text = getString(R.string.setting_stay_in_app)
                setTextColor(UiKit.TEXT)
                isChecked = currentConfig.stayInCurrentApp
                setPadding(0, UiKit.dp(this@ProviderSettingsActivity, 6), 0, UiKit.dp(this@ProviderSettingsActivity, 6))
            }
            assistSpotlightSwitch = Switch(this).apply {
                text = getString(R.string.setting_assist_spotlight)
                setTextColor(UiKit.TEXT)
                isChecked = currentConfig.assistLaunchesSpotlight
                setPadding(0, UiKit.dp(this@ProviderSettingsActivity, 6), 0, UiKit.dp(this@ProviderSettingsActivity, 6))
            }
            zeroPromptCaptureSwitch = Switch(this).apply {
                text = getString(R.string.setting_zero_prompt_capture)
                setTextColor(UiKit.TEXT)
                isChecked = currentConfig.useZeroPromptCapture
                setPadding(0, UiKit.dp(this@ProviderSettingsActivity, 6), 0, UiKit.dp(this@ProviderSettingsActivity, 6))
            }
            keepAliveSwitch = Switch(this).apply {
                text = getString(R.string.setting_always_ready_keep_alive)
                setTextColor(UiKit.TEXT)
                isChecked = currentConfig.alwaysReadyKeepAlive
                setPadding(0, UiKit.dp(this@ProviderSettingsActivity, 6), 0, UiKit.dp(this@ProviderSettingsActivity, 6))
            }
            shizukuSwitch = Switch(this).apply {
                text = getString(R.string.setting_shizuku_self_heal)
                setTextColor(UiKit.TEXT)
                isChecked = currentConfig.shizukuSelfHeal
                setPadding(0, UiKit.dp(this@ProviderSettingsActivity, 6), 0, UiKit.dp(this@ProviderSettingsActivity, 8))
                setOnCheckedChangeListener { _, checked ->
                    if (checked) {
                        if (!ShizukuRebinder.isShizukuRunning()) {
                            Toast.makeText(
                                this@ProviderSettingsActivity,
                                "Shizuku is not running on this device",
                                Toast.LENGTH_SHORT,
                            ).show()
                        } else if (!ShizukuRebinder.hasPermission()) {
                            ShizukuRebinder.requestPermission()
                        }
                    }
                }
            }
            safetyCard.addView(confirmSwitch)
            safetyCard.addView(speakSwitch)
            safetyCard.addView(memorySwitch)
            safetyCard.addView(answerCardSwitch)
            safetyCard.addView(stayInAppSwitch)
            safetyCard.addView(assistSpotlightSwitch)
            safetyCard.addView(zeroPromptCaptureSwitch)
            safetyCard.addView(keepAliveSwitch)
            safetyCard.addView(shizukuSwitch)

            safetyCard.addView(
                UiKit.caption(this, getString(R.string.setting_speed_mode)).apply {
                    setPadding(0, UiKit.dp(this@ProviderSettingsActivity, 8), 0, 0)
                },
            )
            speedProfileRow = UiKit.selectorRow(this, currentSpeedProfile.label) {
                showSpeedProfileSheet()
            }
            safetyCard.addView(speedProfileRow)

            val assistantBtn = UiKit.pillButton(this, getString(R.string.setting_digital_assistant), primary = false).apply {
                setOnClickListener {
                    runCatching { startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)) }
                        .onFailure { runCatching { startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)) } }
                }
            }
            safetyCard.addView(
                assistantBtn,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    bottomMargin = UiKit.dp(this@ProviderSettingsActivity, 10)
                },
            )

            safetyCard.addView(UiKit.caption(this, "Max steps per automated task (3..40)"))
            maxStepsInput = UiKit.field(this, "15").apply {
                inputType = InputType.TYPE_CLASS_NUMBER
                setText(currentConfig.maxSteps.toString())
            }
            safetyCard.addView(maxStepsInput)
            content.addView(safetyCard)
        } else {
            confirmSwitch = Switch(this).apply { isChecked = currentConfig.confirmationsEnabled }
            speakSwitch = Switch(this).apply { isChecked = currentConfig.speakReplies }
            memorySwitch = Switch(this).apply { isChecked = currentConfig.memoryEnabled }
            answerCardSwitch = Switch(this).apply { isChecked = currentConfig.useAnswerCard }
            stayInAppSwitch = Switch(this).apply { isChecked = currentConfig.stayInCurrentApp }
            assistSpotlightSwitch = Switch(this).apply { isChecked = currentConfig.assistLaunchesSpotlight }
            zeroPromptCaptureSwitch = Switch(this).apply { isChecked = currentConfig.useZeroPromptCapture }
            keepAliveSwitch = Switch(this).apply { isChecked = currentConfig.alwaysReadyKeepAlive }
            shizukuSwitch = Switch(this).apply { isChecked = currentConfig.shizukuSelfHeal }
            speedProfileRow = LinearLayout(this)
            maxStepsInput = EditText(this).apply { setText(currentConfig.maxSteps.toString()) }
        }

        val saveBtn = UiKit.pillButton(this, if (isOnboarding) "Save & continue" else "Save settings", primary = true).apply {
            setOnClickListener { saveAndExit() }
        }
        content.addView(saveBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = UiKit.dp(this@ProviderSettingsActivity, 6)
        })

        // Auto-fetch live models whenever a key is typed or pasted
        apiKeyInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (suppressWatcher) return
                val key = s?.toString()?.trim().orEmpty()
                if (key.length >= 16) scheduleAutoFetch()
            }
        })

        setContentView(scroll)
        renderAll()
        if (store.isConnected(selectedType) || !selectedType.requiresApiKey) {
            fetchModelsNow(autoPick = false)
        }
    }

    private fun renderAll() {
        renderActiveProviderRow()
        renderProviderCards()
        renderConnectionState()
        renderModelRows()
    }

    private fun renderActiveProviderRow() {
        activeProviderRow.findViewWithTag<TextView>("value")?.text = selectedType.displayName.substringBefore(" (")
        val badgeView = activeProviderRow.findViewWithTag<TextView>("badge")
        val isConn = store.isConnected(selectedType)
        if (badgeView != null) {
            badgeView.text = if (isConn) "Connected" else "Setup"
            badgeView.setTextColor(if (isConn) UiKit.GREEN else UiKit.MUTED)
            badgeView.background = UiKit.roundedBg(this, if (isConn) 0x2622c55e else 0x1affffff, 999, 0)
        }
    }

    private fun renderProviderCards() {
        providerListContainer.removeAllViews()
        val connected = store.connectedProviders()
        if (connected.size < 2) return

        providerListContainer.addView(
            UiKit.caption(this, "Your connected keys (${connected.size}) — tap to switch").apply {
                textSize = 12.5f
                setPadding(UiKit.dp(this@ProviderSettingsActivity, 2), UiKit.dp(this@ProviderSettingsActivity, 2), 0, UiKit.dp(this@ProviderSettingsActivity, 6))
            },
        )
        connected.forEach { type ->
            val isSelected = type == selectedType
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = UiKit.roundedBg(
                    this@ProviderSettingsActivity,
                    if (isSelected) 0x223b82f6 else UiKit.SURFACE,
                    14,
                    if (isSelected) 0x883b82f6.toInt() else UiKit.BORDER,
                )
                setPadding(UiKit.dp(this@ProviderSettingsActivity, 12), UiKit.dp(this@ProviderSettingsActivity, 10), UiKit.dp(this@ProviderSettingsActivity, 12), UiKit.dp(this@ProviderSettingsActivity, 10))
                setOnClickListener { selectProvider(type) }
            }
            val logoWrap = LinearLayout(this).apply {
                gravity = Gravity.CENTER
                val accent = accentFor(type)
                background = UiKit.roundedBg(
                    this@ProviderSettingsActivity,
                    (accent and 0x00ffffff) or 0x22000000,
                    10,
                    (accent and 0x00ffffff) or 0x44000000,
                )
                addView(
                    ImageView(this@ProviderSettingsActivity).apply {
                        setImageResource(providerIconRes(type))
                        imageTintList = ColorStateList.valueOf(accent)
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    },
                    LinearLayout.LayoutParams(UiKit.dp(this@ProviderSettingsActivity, 18), UiKit.dp(this@ProviderSettingsActivity, 18)),
                )
            }
            row.addView(logoWrap, LinearLayout.LayoutParams(UiKit.dp(this, 34), UiKit.dp(this, 34)).apply {
                marginEnd = UiKit.dp(this@ProviderSettingsActivity, 12)
            })

            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            col.addView(
                TextView(this).apply {
                    text = type.displayName.substringBefore(" (")
                    setTextColor(UiKit.TEXT)
                    textSize = 14.5f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
            )
            val masked = store.maskedKeyFor(type).ifBlank { "Local endpoint" }
            col.addView(UiKit.caption(this, "$masked · ${store.loadModelFor(type)}").apply {
                textSize = 12f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            row.addView(col, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

            if (isSelected) {
                row.addView(UiKit.badge(this, "Active", 0x2622d3ee, UiKit.CYAN))
            } else if (type == ProviderType.GEMINI) {
                row.addView(UiKit.badge(this, "Live", 0x2622c55e, UiKit.GREEN))
            }

            providerListContainer.addView(
                row,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    bottomMargin = UiKit.dp(this@ProviderSettingsActivity, 8)
                },
            )
        }
    }

    private fun renderConnectionState() {
        val isGemini = selectedType == ProviderType.GEMINI
        val isOpenRouter = selectedType == ProviderType.OPENROUTER
        val isOllama = selectedType == ProviderType.OLLAMA
        val isConn = store.isConnected(selectedType) && !editingKey

        connectHeaderIcon.setImageResource(providerIconRes(selectedType))
        connectHeaderIcon.imageTintList = ColorStateList.valueOf(accentFor(selectedType))
        connectHeaderTitle.text = selectedType.displayName.substringBefore(" (")
        connectedRoleBadge.visibility = if (isGemini) View.VISIBLE else View.GONE
        connectHeaderHint.text = when {
            isGemini -> "Free Google AI Studio key — powers Gemini Live Voice & Screen automatically by default."
            isOpenRouter -> "Sign in with 1 tap via OpenRouter OAuth PKCE for instant access to free vision models."
            selectedType == ProviderType.GROQ -> "Free GroqCloud key for ultra-fast OpenAI-compatible inference."
            isOllama -> "Connect your local Ollama server over LAN or Tailscale — 100% free and private."
            else -> selectedType.keyHint
        }

        if (isConn) {
            connectedBanner.visibility = View.VISIBLE
            connectedKeyLabel.text = if (isOllama) baseUrlInput.text.toString().trim() else store.maskedKeyFor(selectedType).ifBlank { "Configured" }
            keyEntrySection.visibility = View.GONE
        } else {
            connectedBanner.visibility = View.GONE
            keyEntrySection.visibility = View.VISIBLE
            oauthBtn.visibility = if (isOpenRouter) View.VISIBLE else View.GONE
            orDivider.visibility = if (isOpenRouter) View.VISIBLE else View.GONE
            primaryKeyActionBtn.visibility = if (selectedType.requiresApiKey) View.VISIBLE else View.GONE
            primaryKeyActionBtn.text = if (isGemini) "Paste Google AI Studio key" else "Paste API key from clipboard"
            // Style paste button as primary when OAuth isn't shown, secondary when OAuth is shown.
            primaryKeyActionBtn.background = UiKit.roundedBg(
                this,
                if (isOpenRouter) UiKit.SURFACE_ALT else UiKit.CTA_FILL,
                999,
                if (isOpenRouter) UiKit.BORDER else 0,
            )
            primaryKeyActionBtn.setTextColor(if (isOpenRouter) UiKit.TEXT else UiKit.CTA_INK)

            getKeyBtn.visibility = if (selectedType.requiresApiKey) View.VISIBLE else View.GONE
            getKeyBtn.text = when {
                isGemini -> "Get free key at AI Studio ↗"
                isOpenRouter -> "Get key at OpenRouter ↗"
                else -> "Get free key at Groq ↗"
            }
            apiKeyContainer.visibility = if (isOllama) View.GONE else View.VISIBLE
            baseUrlContainer.visibility = if (isOllama || selectedType == ProviderType.OPENAI_COMPATIBLE) View.VISIBLE else View.GONE
        }
    }

    private fun renderModelRows() {
        val showLive = selectedType == ProviderType.GEMINI || store.isConnected(ProviderType.GEMINI)
        liveModelRowContainer.visibility = if (showLive) View.VISIBLE else View.GONE
        liveModelRow.findViewWithTag<TextView>("value")?.text = currentLiveModel.ifBlank { ProviderConfig.DEFAULT_GEMINI_LIVE_MODEL }
        visionModelRow.findViewWithTag<TextView>("value")?.text = currentVisionModel.ifBlank { selectedType.defaultVisionModel }
        thinkingModelRow.findViewWithTag<TextView>("value")?.text = currentThinkingModel.ifBlank { "Same as vision (off)" }
        speedProfileRow.findViewWithTag<TextView>("value")?.text = currentSpeedProfile.label
        fallbackNote.text = if (autoFallbacks.isNotEmpty()) {
            "Auto failover: ${autoFallbacks.joinToString(", ")}"
        } else {
            "Models are fetched live and the fastest suitable models are selected automatically."
        }
    }

    private fun showProviderPickerSheet() {
        val options = ProviderType.entries.map { type ->
            val connected = store.isConnected(type)
            val sub = when {
                connected && type.requiresApiKey -> "Connected · ${store.maskedKeyFor(type)}"
                connected -> "Configured · ${store.loadBaseUrlFor(type)}"
                type == ProviderType.OPENROUTER -> "1-tap OAuth sign-in · :free vision models"
                type == ProviderType.GEMINI -> "Free AI Studio key · Default for Live Voice"
                type == ProviderType.OLLAMA -> "Local server · No API key required"
                else -> type.keyHint
            }
            DarkSheets.SheetOption(
                id = type.id,
                title = type.displayName.substringBefore(" ("),
                subtitle = sub,
                badge = when {
                    connected -> "Connected"
                    type == ProviderType.OPENROUTER -> "OAuth"
                    type == ProviderType.GEMINI -> "Live Voice"
                    else -> null
                },
                badgeColor = if (connected) UiKit.GREEN else UiKit.CYAN,
                badgeBg = if (connected) 0x2622c55e else 0x2622d3ee,
                iconRes = providerIconRes(type),
                iconTint = accentFor(type),
            )
        } + DarkSheets.SheetOption(
            id = "local_soon",
            title = getString(R.string.provider_local_title),
            subtitle = getString(R.string.provider_local_sub),
            badge = "SOON",
            badgeColor = UiKit.AMBER,
            badgeBg = 0x26f59e0b,
            iconRes = R.drawable.ic_provider_local,
            iconTint = UiKit.AMBER,
            disabled = true,
        )
        DarkSheets.showPickerSheet(
            context = this,
            title = "Choose AI provider",
            subtitle = "You can connect multiple keys and switch anytime.",
            options = options,
            selectedId = selectedType.id,
            searchable = false,
        ) { chosen ->
            if (chosen.id == "local_soon") {
                Toast.makeText(this, getString(R.string.provider_local_soon_toast), Toast.LENGTH_LONG).show()
            } else {
                selectProvider(ProviderType.fromId(chosen.id))
            }
        }
    }

    private fun showVisionModelSheet() {
        val source = fetchedVisionModels.ifEmpty {
            listOf(ModelCatalog.ModelItem(currentVisionModel.ifBlank { selectedType.defaultVisionModel }))
        }
        val options = source.map { item ->
            DarkSheets.SheetOption(
                id = item.id,
                title = item.id,
                subtitle = item.displayLabel.takeIf { it != item.id && !it.startsWith("[FREE]") },
                badge = if (item.free) "FREE" else null,
                badgeColor = UiKit.GREEN,
                badgeBg = 0x2622c55e,
            )
        } + DarkSheets.SheetOption("__custom__", "Enter model ID manually…", "Type any custom model name")

        DarkSheets.showPickerSheet(
            context = this,
            title = "Select Vision model",
            subtitle = "${options.size - 1} models available from ${selectedType.displayName.substringBefore(" (")}",
            options = options,
            selectedId = currentVisionModel,
            searchable = true,
            searchHint = "Search vision models…",
        ) { chosen ->
            if (chosen.id == "__custom__") {
                promptCustomModel("Custom Vision model ID", currentVisionModel) { id ->
                    currentVisionModel = id
                    renderModelRows()
                }
            } else {
                currentVisionModel = chosen.id
                renderModelRows()
            }
        }
    }

    private fun showThinkingModelSheet() {
        val baseOptions = mutableListOf(
            DarkSheets.SheetOption("", "Same as vision (off)", "Use your fast vision model for every step"),
        )
        fetchedVisionModels.forEach { item ->
            baseOptions += DarkSheets.SheetOption(
                id = item.id,
                title = item.id,
                badge = if (item.free) "FREE" else null,
                badgeColor = UiKit.GREEN,
                badgeBg = 0x2622c55e,
            )
        }
        baseOptions += DarkSheets.SheetOption("__custom__", "Enter model ID manually…")

        DarkSheets.showPickerSheet(
            context = this,
            title = "Select Thinking model",
            subtitle = "Optional stronger model used only after repeated step failures.",
            options = baseOptions,
            selectedId = currentThinkingModel,
            searchable = true,
            searchHint = "Search reasoning models…",
        ) { chosen ->
            if (chosen.id == "__custom__") {
                promptCustomModel("Custom Thinking model ID", currentThinkingModel) { id ->
                    currentThinkingModel = id
                    renderModelRows()
                }
            } else {
                currentThinkingModel = chosen.id
                renderModelRows()
            }
        }
    }

    private fun showLiveModelSheet() {
        val source = fetchedLiveModels.ifEmpty {
            listOf(ModelCatalog.ModelItem(ProviderConfig.DEFAULT_GEMINI_LIVE_MODEL, "Gemini Live (default)"))
        }
        val options = source.map { item ->
            DarkSheets.SheetOption(
                id = item.id,
                title = item.id,
                subtitle = item.displayLabel.takeIf { it != item.id },
                badge = "LIVE",
                badgeColor = UiKit.CYAN,
                badgeBg = 0x2622d3ee,
            )
        } + DarkSheets.SheetOption("__custom__", "Enter Live model ID manually…")

        DarkSheets.showPickerSheet(
            context = this,
            title = "Select Gemini Live Voice model",
            subtitle = "Uses your Google AI Studio key automatically.",
            options = options,
            selectedId = currentLiveModel,
            searchable = options.size >= 5,
            searchHint = "Search live models…",
        ) { chosen ->
            if (chosen.id == "__custom__") {
                promptCustomModel("Custom Gemini Live model ID", currentLiveModel) { id ->
                    currentLiveModel = id
                    renderModelRows()
                }
            } else {
                currentLiveModel = chosen.id
                renderModelRows()
            }
        }
    }

    private fun promptCustomModel(title: String, hint: String, onPick: (String) -> Unit) {
        DarkSheets.showInputSheet(this, title, hint.ifBlank { "model-id" }, "Apply") { value ->
            val clean = value.trim()
            if (clean.isNotEmpty()) onPick(clean)
        }
    }

    private fun selectProvider(type: ProviderType) {
        selectedType = type
        editingKey = false
        suppressWatcher = true
        baseUrlInput.setText(store.loadBaseUrlFor(type))
        apiKeyInput.setText(store.loadKeyFor(type))
        suppressWatcher = false
        currentVisionModel = store.loadModelFor(type)
        currentThinkingModel = store.loadThinkingModelFor(type)
        autoFallbacks = store.loadFallbacksFor(type)
        fetchedVisionModels = emptyList()
        testStatus.text = ""
        autoStatus.text = ""
        renderAll()
        if (store.isConnected(type) || !type.requiresApiKey) {
            fetchModelsNow(autoPick = false)
        }
    }

    private fun confirmDisconnect(type: ProviderType) {
        DarkSheets.showConfirmSheet(
            context = this,
            title = "Disconnect ${type.displayName.substringBefore(" (")}?",
            message = "This removes its encrypted API key from this phone.",
            confirmLabel = "Disconnect",
            destructive = true,
        ) {
            store.disconnect(type)
            suppressWatcher = true
            apiKeyInput.setText("")
            suppressWatcher = false
            editingKey = false
            autoStatus.text = ""
            renderAll()
        }
    }

    private fun scheduleAutoFetch() {
        fetchDebounceJob?.cancel()
        fetchDebounceJob = uiScope.launch {
            delay(550L)
            fetchModelsNow(autoPick = true)
        }
    }

    private fun startOpenRouterOAuth() {
        activeOAuth?.let { oauth.cancel(it) }
        val session = runCatching { oauth.begin() }.getOrElse { err ->
            Toast.makeText(this, "Could not start sign-in: ${err.message}", Toast.LENGTH_LONG).show()
            return
        }
        activeOAuth = session
        autoStatus.setTextColor(UiKit.CYAN)
        autoStatus.text = "Finish OpenRouter sign-in in your browser…"
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(session.authUrl)))
        }.onFailure {
            oauth.cancel(session)
            activeOAuth = null
            Toast.makeText(this, "No browser found to open OpenRouter sign-in", Toast.LENGTH_LONG).show()
            return
        }

        uiScope.launch {
            runCatching {
                val code = oauth.awaitCode(session)
                autoStatus.text = "Securing your OpenRouter key…"
                oauth.exchange(code, session.pkce.verifier)
            }.onSuccess { key ->
                activeOAuth = null
                suppressWatcher = true
                apiKeyInput.setText(key)
                suppressWatcher = false
                editingKey = false
                store.save(buildFormConfig())
                autoStatus.setTextColor(UiKit.GREEN)
                autoStatus.text = "Signed in with OpenRouter. Selecting best free models…"
                renderAll()
                fetchModelsNow(autoPick = true)
            }.onFailure { err ->
                activeOAuth = null
                autoStatus.setTextColor(UiKit.DANGER)
                autoStatus.text = err.message ?: "Sign-in cancelled"
            }
        }
    }

    private fun openKeyPortal() {
        val url = when (selectedType) {
            ProviderType.GEMINI -> "https://aistudio.google.com/apikey"
            ProviderType.OPENROUTER -> "https://openrouter.ai/keys"
            ProviderType.GROQ -> "https://console.groq.com/keys"
            else -> return
        }
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
    }

    private fun pasteKeyFromClipboard() {
        val cm = getSystemService(ClipboardManager::class.java)
        val clip = cm?.primaryClip?.getItemAt(0)?.text?.toString()?.trim().orEmpty()
        if (clip.isEmpty()) {
            Toast.makeText(this, "Clipboard is empty", Toast.LENGTH_SHORT).show()
            return
        }
        apiKeyInput.setText(clip)
        autoStatus.setTextColor(UiKit.CYAN)
        autoStatus.text = "Key pasted — checking models…"
        fetchModelsNow(autoPick = true)
    }

    private fun fetchModelsNow(autoPick: Boolean) {
        val draft = buildFormConfig()
        val urlErr = runCatching { ProviderConfig.validateBaseUrl(draft.baseUrl) }.exceptionOrNull()?.message
        if (urlErr != null) {
            autoStatus.setTextColor(UiKit.DANGER)
            autoStatus.text = urlErr
            return
        }
        if (draft.providerType.requiresApiKey && draft.effectiveVisionKey().isBlank()) return

        autoStatus.setTextColor(UiKit.CYAN)
        autoStatus.text = "Checking available models…"

        uiScope.launch {
            val result = withContext(Dispatchers.IO) { ModelCatalog.fetch(draft) }
            result.onSuccess { catalog ->
                fetchedVisionModels = catalog.visionModels
                if (catalog.liveModels.isNotEmpty()) fetchedLiveModels = catalog.liveModels

                val picked = SmartModelSelector.select(draft.providerType, catalog)
                if (autoPick || currentVisionModel.isBlank() || catalog.visionModels.none { it.id == currentVisionModel }) {
                    picked.vision?.let { currentVisionModel = it }
                    picked.thinking?.let { currentThinkingModel = it }
                    autoFallbacks = picked.fallbacks
                } else if (autoFallbacks.isEmpty()) {
                    autoFallbacks = picked.fallbacks
                }
                if (catalog.liveModels.isNotEmpty() && (autoPick || catalog.liveModels.none { it.id == currentLiveModel })) {
                    picked.live?.let { currentLiveModel = it }
                }

                // Persist valid key immediately after model discovery succeeds so multi-provider switching feels instant.
                if (draft.providerType.requiresApiKey && draft.apiKey.isNotBlank()) {
                    store.save(buildFormConfig())
                    editingKey = false
                }

                autoStatus.setTextColor(UiKit.GREEN)
                val liveInfo = if (catalog.liveModels.isNotEmpty()) " · ${catalog.liveModels.size} live voice" else ""
                autoStatus.text = "Ready — ${catalog.visionModels.size} models$liveInfo loaded. Fastest models selected."
                renderAll()
            }.onFailure { err ->
                autoStatus.setTextColor(UiKit.DANGER)
                autoStatus.text = err.message ?: "Could not fetch models"
            }
        }
    }

    private fun buildFormConfig(): ProviderConfig {
        val steps = maxStepsInput.text.toString().toIntOrNull()?.coerceIn(3, 40) ?: 15
        val key = apiKeyInput.text.toString().trim()
        val liveKey = if (selectedType == ProviderType.GEMINI && key.isNotBlank()) {
            key
        } else {
            store.loadKeyFor(ProviderType.GEMINI)
        }
        return currentConfig.copy(
            mode = SessionMode.GEMINI_LIVE,
            providerType = selectedType,
            baseUrl = baseUrlInput.text.toString().trim(),
            visionModel = currentVisionModel.trim().ifBlank { selectedType.defaultVisionModel },
            thinkingModel = currentThinkingModel.trim(),
            fallbackModels = autoFallbacks,
            geminiLiveModel = currentLiveModel.trim().ifBlank { ProviderConfig.DEFAULT_GEMINI_LIVE_MODEL },
            apiKey = key,
            geminiApiKey = liveKey,
            confirmationsEnabled = confirmSwitch.isChecked,
            speakReplies = speakSwitch.isChecked,
            memoryEnabled = memorySwitch.isChecked,
            useAnswerCard = answerCardSwitch.isChecked,
            stayInCurrentApp = stayInAppSwitch.isChecked,
            assistLaunchesSpotlight = assistSpotlightSwitch.isChecked,
            useZeroPromptCapture = zeroPromptCaptureSwitch.isChecked,
            speedProfile = currentSpeedProfile,
            alwaysReadyKeepAlive = keepAliveSwitch.isChecked,
            shizukuSelfHeal = shizukuSwitch.isChecked,
            maxSteps = steps,
        )
    }

    private fun showSpeedProfileSheet() {
        val options = SpeedProfile.entries.map { profile ->
            DarkSheets.SheetOption(
                id = profile.id,
                title = profile.label,
                subtitle = profile.subtitle,
            )
        }
        DarkSheets.showPickerSheet(
            context = this,
            title = getString(R.string.setting_speed_mode),
            subtitle = "Controls frame size, idle streaming, and slow-network fast path.",
            options = options,
            selectedId = currentSpeedProfile.id,
            searchable = false,
        ) { chosen ->
            currentSpeedProfile = SpeedProfile.fromId(chosen.id)
            renderModelRows()
        }
    }

    private fun runFastestBenchmark() {
        val draft = buildFormConfig()
        val urlErr = runCatching { ProviderConfig.validateBaseUrl(draft.baseUrl) }.exceptionOrNull()?.message
        if (urlErr != null) {
            testStatus.setTextColor(UiKit.DANGER)
            testStatus.text = urlErr
            return
        }
        testStatus.setTextColor(UiKit.CYAN)
        testStatus.text = "Benchmarking fastest model on your network…"
        uiScope.launch {
            val ranked = withContext(Dispatchers.IO) {
                VisionProviderFactory.benchmarkFastest(draft, maxCandidates = 3)
            }
            if (ranked.isEmpty()) {
                testStatus.setTextColor(UiKit.DANGER)
                testStatus.text = "No responsive model found during probe"
                return@launch
            }
            val (bestModel, bestMs) = ranked.first()
            currentVisionModel = bestModel
            val summary = ranked.joinToString(" · ") { (m, ms) -> "${m.substringAfterLast('/')}: ${ms}ms" }
            testStatus.setTextColor(UiKit.GREEN)
            testStatus.text = "Fastest: $bestModel (${bestMs}ms) — $summary"
            renderModelRows()
        }
    }

    private fun runConnectionTest() {
        val draft = buildFormConfig()
        val urlErr = runCatching { ProviderConfig.validateBaseUrl(draft.baseUrl) }.exceptionOrNull()?.message
        if (urlErr != null) {
            testStatus.setTextColor(UiKit.DANGER)
            testStatus.text = urlErr
            return
        }
        testStatus.setTextColor(UiKit.CYAN)
        testStatus.text = "Verifying ${draft.providerType.displayName.substringBefore(" (")}…"
        uiScope.launch {
            val result = withContext(Dispatchers.IO) {
                VisionProviderFactory.createResilient(draft).testConnection()
            }
            result.onSuccess { msg ->
                testStatus.setTextColor(UiKit.GREEN)
                testStatus.text = msg
            }.onFailure { err ->
                testStatus.setTextColor(UiKit.DANGER)
                testStatus.text = err.message ?: "Connection failed"
            }
        }
    }

    private fun saveAndExit() {
        val draft = buildFormConfig()
        val urlErr = runCatching { ProviderConfig.validateBaseUrl(draft.baseUrl) }.exceptionOrNull()?.message
        if (urlErr != null) {
            Toast.makeText(this, urlErr, Toast.LENGTH_LONG).show()
            return
        }
        store.save(draft)
        KeepAliveService.sync(this)
        setResult(RESULT_OK)
        if (!isOnboarding) {
            Toast.makeText(this, "Saved (${draft.providerType.displayName.substringBefore(" (")})", Toast.LENGTH_SHORT).show()
        }
        finish()
    }

    private fun miniAction(label: String, color: Int, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        setTextColor(color)
        textSize = 13f
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        setPadding(UiKit.dp(this@ProviderSettingsActivity, 10), UiKit.dp(this@ProviderSettingsActivity, 6), UiKit.dp(this@ProviderSettingsActivity, 4), UiKit.dp(this@ProviderSettingsActivity, 6))
        setOnClickListener { onClick() }
    }

    private fun providerIconRes(type: ProviderType): Int = when (type) {
        ProviderType.GEMINI -> R.drawable.ic_provider_gemini
        ProviderType.OPENROUTER -> R.drawable.ic_provider_openrouter
        ProviderType.GROQ -> R.drawable.ic_provider_groq
        ProviderType.OLLAMA -> R.drawable.ic_provider_ollama
        ProviderType.OPENAI_COMPATIBLE -> R.drawable.ic_provider_custom
    }

    private fun monogramFor(type: ProviderType): String = when (type) {
        ProviderType.GEMINI -> "G"
        ProviderType.OPENROUTER -> "OR"
        ProviderType.GROQ -> "Q"
        ProviderType.OLLAMA -> "O"
        ProviderType.OPENAI_COMPATIBLE -> "C"
    }

    private fun accentFor(type: ProviderType): Int = when (type) {
        ProviderType.GEMINI -> UiKit.CYAN
        ProviderType.OPENROUTER -> 0xffa78bfa.toInt()
        ProviderType.GROQ -> UiKit.AMBER
        ProviderType.OLLAMA -> UiKit.GREEN
        ProviderType.OPENAI_COMPATIBLE -> UiKit.ACCENT
    }

    override fun onDestroy() {
        activeOAuth?.let { oauth.cancel(it) }
        fetchDebounceJob?.cancel()
        uiScope.cancel()
        super.onDestroy()
    }
}
