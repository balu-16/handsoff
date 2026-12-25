// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.balarakesh.handsoff.R
import com.balarakesh.handsoff.overlay.VoiceBarsView
import com.balarakesh.handsoff.overlay.VoiceLevels
// HandsOff: AppUpdateManager import removed with the updater.
import com.balarakesh.handsoff.wake.SileroVadEngine
import com.balarakesh.handsoff.wake.SpeechEmbeddingEngine
import com.balarakesh.handsoff.wake.VoiceprintMatcher
import com.balarakesh.handsoff.wake.WakeChimePlayer
import com.balarakesh.handsoff.wake.WakeModelManager
import com.balarakesh.handsoff.wake.WakeProfileStore
import com.balarakesh.handsoff.wake.WakeWordService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Pure OLED Siri-style setup, 3-sample voiceprint enrollment, and live verification
 * screen for HandsOff's offline custom Wake Word & Voice Match engine.
 */
class WakeWordSetupActivity : ComponentActivity() {
    companion object {
        const val EXTRA_RESUME_WAKE = "resume_wake"
        private const val REQUIRED_SAMPLES = 3
        private const val SAMPLE_RATE = SileroVadEngine.SAMPLE_RATE
        private const val CHUNK_SAMPLES = SileroVadEngine.CHUNK_SAMPLES
        private val PRESET_PHRASES = listOf("Hey HandsOff", "يا هاندز أوف", "يا صاحبي")
    }

    private lateinit var store: WakeProfileStore
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var downloadJob: Job? = null
    private var captureJob: Job? = null
    private var isCapturing = false
    private var isTesting = false
    private var updatingUi = false
    private var pendingActionAfterMic: (() -> Unit)? = null

    private val enrolledTemplates = mutableListOf<VoiceprintMatcher.EnrolledTemplate>()
    private val enrolledPcm = mutableListOf<ShortArray>()

    // View references
    private lateinit var scrollView: ScrollView
    private lateinit var packCard: LinearLayout
    private lateinit var enrollCard: LinearLayout
    private lateinit var packBadge: TextView
    private lateinit var packSub: TextView
    private lateinit var packProgress: ProgressBar
    private lateinit var downloadBtn: Button
    private lateinit var phraseField: EditText
    private lateinit var enrollOrb: HandsOffOrbView
    private lateinit var voiceBars: VoiceBarsView
    private val stepDots = ArrayList<View>(REQUIRED_SAMPLES)
    private lateinit var enrollStatus: TextView
    private lateinit var recordBtn: Button
    private lateinit var testBtn: Button
    private lateinit var negativeBtn: Button
    private lateinit var testResultView: TextView
    private lateinit var consistencyView: TextView
    private lateinit var masterSwitch: Switch
    private lateinit var voiceMatchSwitch: Switch
    private lateinit var chimeSwitch: Switch
    private lateinit var sensitivityValue: TextView
    private lateinit var resetBtn: Button

    private val micPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val action = pendingActionAfterMic
        pendingActionAfterMic = null
        if (granted) {
            action?.invoke()
        } else {
            Toast.makeText(this, getString(R.string.wake_mic_required), Toast.LENGTH_LONG).show()
            syncUi()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = WakeProfileStore(this)

        scrollView = ScrollView(this).apply {
            setBackgroundColor(UiKit.BG)
            isFillViewport = true
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        scrollView.addView(content, MATCH_PARENT, WRAP_CONTENT)
        UiKit.applySystemBarPadding(scrollView, content, horizDp = 20, topExtraDp = 12, bottomExtraDp = 28)

        // Header
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, UiKit.dp(this@WakeWordSetupActivity, 18))
        }
        header.addView(UiKit.backButton(this) { finish() })
        header.addView(
            UiKit.pageTitle(this, getString(R.string.wake_title)).apply {
                textSize = 21f
                setPadding(UiKit.dp(this@WakeWordSetupActivity, 12), 0, UiKit.dp(this@WakeWordSetupActivity, 12), 0)
            },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f),
        )
        content.addView(header)

        // Card 1: Neural Pack Status / 1-Tap Download
        packCard = UiKit.card(this)
        val packTop = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        packTop.addView(
            UiKit.sectionTitle(this, getString(R.string.wake_pack_title)),
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f),
        )
        packBadge = UiKit.badge(this, "", 0x2622d3ee, UiKit.CYAN)
        packTop.addView(packBadge)
        packCard.addView(packTop)

        packSub = UiKit.caption(
            this,
            getString(
                R.string.wake_pack_sub,
                WakeModelManager.formatBytes(WakeModelManager.TOTAL_PACK_BYTES),
            ),
        ).apply {
            setPadding(0, UiKit.dp(this@WakeWordSetupActivity, 4), 0, UiKit.dp(this@WakeWordSetupActivity, 10))
        }
        packCard.addView(packSub)

        packProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressTintList = ColorStateList.valueOf(UiKit.CYAN)
            progressBackgroundTintList = ColorStateList.valueOf(UiKit.BORDER)
            visibility = View.GONE
        }
        packCard.addView(
            packProgress,
            LinearLayout.LayoutParams(MATCH_PARENT, UiKit.dp(this, 6)).apply {
                bottomMargin = UiKit.dp(this@WakeWordSetupActivity, 10)
            },
        )

        downloadBtn = UiKit.pillButton(
            this,
            getString(R.string.wake_pack_download_btn, WakeModelManager.formatBytes(WakeModelManager.TOTAL_PACK_BYTES)),
            primary = true,
        ).apply {
            setOnClickListener { startModelDownload() }
        }
        packCard.addView(downloadBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        content.addView(packCard)

        // Card 2: Custom Wake Phrase
        val phraseCard = UiKit.card(this)
        phraseCard.addView(UiKit.sectionTitle(this, getString(R.string.wake_phrase_title)))
        phraseCard.addView(UiKit.caption(this, getString(R.string.wake_phrase_sub)))

        val chipScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(0, UiKit.dp(this@WakeWordSetupActivity, 10), 0, UiKit.dp(this@WakeWordSetupActivity, 4))
        }
        val chipRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        PRESET_PHRASES.forEach { preset ->
            val chip = TextView(this).apply {
                text = preset
                setTextColor(UiKit.TEXT)
                textSize = 13f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                background = UiKit.roundedBg(this@WakeWordSetupActivity, UiKit.SURFACE_ALT, 999, UiKit.BORDER)
                setPadding(UiKit.dp(this@WakeWordSetupActivity, 14), UiKit.dp(this@WakeWordSetupActivity, 8), UiKit.dp(this@WakeWordSetupActivity, 14), UiKit.dp(this@WakeWordSetupActivity, 8))
                setOnClickListener {
                    phraseField.setText(preset)
                    phraseField.setSelection(preset.length)
                    store.setPhraseName(preset)
                }
            }
            chipRow.addView(
                chip,
                LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                    marginEnd = UiKit.dp(this@WakeWordSetupActivity, 8)
                },
            )
        }
        chipScroll.addView(chipRow)
        phraseCard.addView(chipScroll)

        phraseField = UiKit.field(this, getString(R.string.wake_phrase_hint)).apply {
            setText(store.phraseName())
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    val value = s?.toString().orEmpty().trim()
                    if (value.isNotEmpty()) store.setPhraseName(value)
                }
            })
        }
        phraseCard.addView(phraseField)
        content.addView(phraseCard)

        // Card 3: Siri-Style Voiceprint Enrollment & Live Tester
        enrollCard = UiKit.card(this).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(UiKit.dp(this@WakeWordSetupActivity, 16), UiKit.dp(this@WakeWordSetupActivity, 20), UiKit.dp(this@WakeWordSetupActivity, 16), UiKit.dp(this@WakeWordSetupActivity, 18))
        }
        enrollCard.addView(
            UiKit.sectionTitle(this, getString(R.string.wake_enroll_title)).apply {
                gravity = Gravity.CENTER
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT),
        )
        consistencyView = UiKit.caption(this, "").apply {
            gravity = Gravity.CENTER
            setTextColor(UiKit.GREEN)
            visibility = View.GONE
            setPadding(0, UiKit.dp(this@WakeWordSetupActivity, 2), 0, 0)
        }
        enrollCard.addView(consistencyView, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        enrollOrb = HandsOffOrbView(this).apply {
            configureGlider(visible = true, offsetYFraction = 0f)
        }
        enrollCard.addView(
            enrollOrb,
            LinearLayout.LayoutParams(UiKit.dp(this, 128), UiKit.dp(this, 128)).apply {
                topMargin = UiKit.dp(this@WakeWordSetupActivity, 10)
                bottomMargin = UiKit.dp(this@WakeWordSetupActivity, 10)
            },
        )

        voiceBars = VoiceBarsView(this)
        enrollCard.addView(
            voiceBars,
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                bottomMargin = UiKit.dp(this@WakeWordSetupActivity, 10)
            },
        )

        val dotsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        repeat(REQUIRED_SAMPLES) {
            val dot = View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(UiKit.BORDER)
                }
            }
            stepDots += dot
            dotsRow.addView(
                dot,
                LinearLayout.LayoutParams(UiKit.dp(this, 10), UiKit.dp(this, 10)).apply {
                    marginStart = UiKit.dp(this@WakeWordSetupActivity, 6)
                    marginEnd = UiKit.dp(this@WakeWordSetupActivity, 6)
                },
            )
        }
        enrollCard.addView(
            dotsRow,
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                bottomMargin = UiKit.dp(this@WakeWordSetupActivity, 10)
            },
        )

        enrollStatus = UiKit.caption(this, getString(R.string.wake_enroll_idle)).apply {
            gravity = Gravity.CENTER
            textSize = 14f
            setPadding(UiKit.dp(this@WakeWordSetupActivity, 8), 0, UiKit.dp(this@WakeWordSetupActivity, 8), UiKit.dp(this@WakeWordSetupActivity, 14))
        }
        enrollCard.addView(enrollStatus, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        recordBtn = UiKit.pillButton(this, getString(R.string.wake_record_btn, 1, REQUIRED_SAMPLES), primary = true).apply {
            setOnClickListener { onRecordClicked() }
        }
        enrollCard.addView(
            recordBtn,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                bottomMargin = UiKit.dp(this@WakeWordSetupActivity, 8)
            },
        )

        testBtn = UiKit.pillButton(this, getString(R.string.wake_test_start), primary = false).apply {
            setOnClickListener { toggleLiveTest() }
        }
        enrollCard.addView(
            testBtn,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                bottomMargin = UiKit.dp(this@WakeWordSetupActivity, 8)
            },
        )

        negativeBtn = UiKit.pillButton(
            this,
            getString(R.string.wake_negative_btn, 0),
            primary = false,
            fill = UiKit.SURFACE_ALT,
            ink = UiKit.CYAN,
            strokeColor = 0x3322d3ee,
        ).apply {
            textSize = 13f
            setOnClickListener { onRecordNegativeClicked() }
        }
        enrollCard.addView(negativeBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        testResultView = UiKit.caption(this, "").apply {
            gravity = Gravity.CENTER
            textSize = 13.5f
            visibility = View.GONE
            setPadding(0, UiKit.dp(this@WakeWordSetupActivity, 10), 0, 0)
        }
        enrollCard.addView(testResultView, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        content.addView(enrollCard)

        // Card 4: Settings & Controls
        val settingsCard = UiKit.card(this)
        settingsCard.addView(UiKit.sectionTitle(this, getString(R.string.wake_settings_title)))

        masterSwitch = addSwitchRow(
            settingsCard,
            getString(R.string.wake_enable_title),
            getString(R.string.wake_enable_sub),
            store.isWakeEnabled(),
        ) { checked ->
            if (updatingUi) return@addSwitchRow
            if (checked) {
                if (!WakeModelManager.isPackReady(this)) {
                    updatingUi = true
                    masterSwitch.isChecked = false
                    updatingUi = false
                    guideUserToDownloadPack()
                    return@addSwitchRow
                }
                if (!store.hasEnrolledProfile()) {
                    updatingUi = true
                    masterSwitch.isChecked = false
                    updatingUi = false
                    guideUserToEnroll()
                    return@addSwitchRow
                }
                ensureMicAndRun {
                    stopCaptureAndTest()
                    store.setWakeEnabled(true)
                    WakeWordService.start(this)
                    syncUi()
                }
            } else {
                store.setWakeEnabled(false)
                WakeWordService.stop(this)
                syncUi()
            }
        }

        voiceMatchSwitch = addSwitchRow(
            settingsCard,
            getString(R.string.wake_voice_match_title),
            getString(R.string.wake_voice_match_sub),
            store.isVoiceMatchOnly(),
        ) { checked ->
            store.setVoiceMatchOnly(checked)
        }

        chimeSwitch = addSwitchRow(
            settingsCard,
            getString(R.string.wake_chime_title),
            getString(R.string.wake_chime_sub),
            store.isChimeEnabled(),
        ) { checked ->
            store.setChimeEnabled(checked)
            if (checked) {
                uiScope.launch(Dispatchers.IO) { WakeChimePlayer.play() }
            }
        }

        val sensRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, UiKit.dp(this@WakeWordSetupActivity, 12), 0, UiKit.dp(this@WakeWordSetupActivity, 10))
            setOnClickListener {
                if (!WakeModelManager.isPackReady(this@WakeWordSetupActivity)) {
                    guideUserToDownloadPack()
                } else {
                    showSensitivityPicker()
                }
            }
        }
        val sensTextCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        sensTextCol.addView(
            TextView(this).apply {
                text = getString(R.string.wake_sensitivity_title)
                setTextColor(UiKit.TEXT)
                textSize = 14.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            },
        )
        sensTextCol.addView(UiKit.caption(this, getString(R.string.wake_sensitivity_sub)))
        sensRow.addView(sensTextCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        sensitivityValue = UiKit.badge(this, sensitivityLabel(store.sensitivity()), 0x2622d3ee, UiKit.CYAN)
        sensRow.addView(sensitivityValue)
        settingsCard.addView(sensRow)

        resetBtn = UiKit.pillButton(
            this,
            getString(R.string.wake_reset_btn),
            primary = false,
            fill = UiKit.SURFACE_ALT,
            ink = UiKit.DANGER,
            strokeColor = 0x44ef4444,
        ).apply {
            setOnClickListener {
                stopCaptureAndTest()
                WakeWordService.stop(this@WakeWordSetupActivity)
                enrolledTemplates.clear()
                enrolledPcm.clear()
                store.clearProfile()
                testResultView.visibility = View.GONE
                enrollStatus.text = getString(R.string.wake_enroll_idle)
                enrollStatus.setTextColor(UiKit.MUTED)
                syncUi()
            }
        }
        settingsCard.addView(
            resetBtn,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = UiKit.dp(this@WakeWordSetupActivity, 8)
            },
        )
        content.addView(settingsCard)

        setContentView(scrollView)
        syncUi()

        if (intent?.getBooleanExtra(EXTRA_RESUME_WAKE, false) == true &&
            store.isWakeEnabled() &&
            store.hasEnrolledProfile() &&
            WakeModelManager.isPackReady(this)
        ) {
            ensureMicAndRun {
                WakeWordService.start(this)
                Toast.makeText(this, getString(R.string.wake_resumed_toast), Toast.LENGTH_SHORT).show()
                syncUi()
            }
        }
    }

    override fun onDestroy() {
        packCard.removeCallbacks(resetPackBorderRunnable)
        stopCaptureAndTest()
        downloadJob?.cancel()
        uiScope.cancel()
        super.onDestroy()
    }

    override fun onPause() {
        stopCaptureAndTest()
        super.onPause()
    }

    private fun addSwitchRow(
        parent: LinearLayout,
        title: String,
        subtitle: String,
        initial: Boolean,
        onChanged: (Boolean) -> Unit,
    ): Switch {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, UiKit.dp(this@WakeWordSetupActivity, 10), 0, UiKit.dp(this@WakeWordSetupActivity, 10))
        }
        val textCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        textCol.addView(
            TextView(this).apply {
                text = title
                setTextColor(UiKit.TEXT)
                textSize = 14.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            },
        )
        textCol.addView(UiKit.caption(this, subtitle))
        row.addView(textCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        val sw = Switch(this).apply {
            isChecked = initial
            thumbTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(UiKit.CYAN, 0xff9ca3af.toInt()),
            )
            trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(0x5522d3ee, UiKit.BORDER),
            )
            setOnCheckedChangeListener { _, checked -> onChanged(checked) }
        }
        row.addView(sw)
        parent.addView(row)
        return sw
    }

    private fun syncUi() {
        val packReady = WakeModelManager.isPackReady(this)
        val profile = store.loadProfile()
        val enrolledCount = if (profile != null && enrolledTemplates.isEmpty()) REQUIRED_SAMPLES else enrolledTemplates.size

        if (packReady) {
            packBadge.text = getString(R.string.badge_active)
            packBadge.setTextColor(UiKit.GREEN)
            packBadge.background = UiKit.roundedBg(this, 0x2622c55e, 999, 0)
            downloadBtn.visibility = View.GONE
            packProgress.visibility = View.GONE
        } else {
            packBadge.text = getString(R.string.wake_pack_needed)
            packBadge.setTextColor(UiKit.AMBER)
            packBadge.background = UiKit.roundedBg(this, 0x26f59e0b, 999, 0)
            downloadBtn.visibility = View.VISIBLE
        }

        stepDots.forEachIndexed { idx, view ->
            val filled = idx < enrolledCount
            (view.background as? GradientDrawable)?.setColor(
                when {
                    filled -> UiKit.GREEN
                    isCapturing && idx == enrolledTemplates.size -> UiKit.CYAN
                    else -> UiKit.BORDER
                },
            )
        }

        if (profile != null && enrolledTemplates.isEmpty()) {
            consistencyView.text = getString(
                R.string.wake_calibrated_summary,
                profile.phraseName,
                profile.consistencyScore.toInt(),
            )
            consistencyView.visibility = View.VISIBLE
            recordBtn.text = getString(R.string.wake_reenroll_btn)
        } else {
            consistencyView.visibility = View.GONE
            val nextTake = (enrolledTemplates.size + 1).coerceAtMost(REQUIRED_SAMPLES)
            recordBtn.text = if (isCapturing) {
                getString(R.string.wake_listening_sample)
            } else {
                getString(R.string.wake_record_btn, nextTake, REQUIRED_SAMPLES)
            }
        }

        // Keep buttons clickable when pack is missing so tapping them smoothly scrolls to & highlights the download card.
        recordBtn.isEnabled = !isCapturing && !isTesting
        recordBtn.alpha = if (packReady) 1f else 0.68f
        testBtn.isEnabled = !isCapturing
        testBtn.alpha = if (packReady && profile != null) 1f else 0.68f
        testBtn.text = getString(if (isTesting) R.string.wake_test_stop else R.string.wake_test_start)
        negativeBtn.visibility = if (profile != null) View.VISIBLE else View.GONE
        negativeBtn.isEnabled = !isCapturing && !isTesting
        negativeBtn.alpha = if (packReady && profile != null) 1f else 0.68f
        negativeBtn.text = getString(R.string.wake_negative_btn, profile?.negativeTemplates?.size ?: 0)
        resetBtn.visibility = if (profile != null || enrolledTemplates.isNotEmpty()) View.VISIBLE else View.GONE
        sensitivityValue.text = sensitivityLabel(store.sensitivity())
        updatingUi = true
        try {
            masterSwitch.isChecked = store.isWakeEnabled() && packReady && profile != null
        } finally {
            updatingUi = false
        }
        enrollOrb.setLive(isCapturing || isTesting)
        voiceBars.setAccentColor(if (isCapturing || isTesting) UiKit.CYAN else UiKit.ACCENT)
    }

    private fun startModelDownload() {
        if (downloadJob?.isActive == true) return
        downloadBtn.isEnabled = false
        packProgress.visibility = View.VISIBLE
        packProgress.progress = 0
        packSub.text = getString(R.string.wake_downloading_file, 0, "Silero VAD v5")

        downloadJob = uiScope.launch {
            val result = WakeModelManager.ensureModelsDownloaded(this@WakeWordSetupActivity) { pct, fileLabel ->
                runOnUiThread {
                    packProgress.progress = pct
                    packSub.text = getString(R.string.wake_downloading_file, pct, fileLabel)
                }
            }
            downloadBtn.isEnabled = true
            result.onSuccess {
                packSub.text = getString(
                    R.string.wake_pack_sub,
                    WakeModelManager.formatBytes(WakeModelManager.TOTAL_PACK_BYTES),
                )
                packSub.setTextColor(UiKit.MUTED)
                Toast.makeText(this@WakeWordSetupActivity, getString(R.string.wake_pack_ready_toast), Toast.LENGTH_SHORT).show()
            }.onFailure { err ->
                packSub.text = err.message ?: "Download failed"
                Toast.makeText(this@WakeWordSetupActivity, err.message ?: "Download failed", Toast.LENGTH_LONG).show()
            }
            syncUi()
        }
    }

    private fun guideUserToDownloadPack() {
        scrollView.smoothScrollTo(0, 0)
        packSub.text = getString(R.string.wake_pack_guide_hint)
        packSub.setTextColor(UiKit.AMBER)
        packCard.background = GradientDrawable().apply {
            setColor(UiKit.SURFACE)
            cornerRadius = UiKit.dp(this@WakeWordSetupActivity, 16).toFloat()
            setStroke(UiKit.dp(this@WakeWordSetupActivity, 2), UiKit.AMBER)
        }
        downloadBtn.animate().cancel()
        downloadBtn.animate().scaleX(1.045f).scaleY(1.045f).setDuration(140L).withEndAction {
            downloadBtn.animate().scaleX(1f).scaleY(1f).setDuration(140L).withEndAction {
                downloadBtn.animate().scaleX(1.045f).scaleY(1.045f).setDuration(140L).withEndAction {
                    downloadBtn.animate().scaleX(1f).scaleY(1f).setDuration(140L).start()
                }.start()
            }.start()
        }.start()
        packCard.removeCallbacks(resetPackBorderRunnable)
        packCard.postDelayed(resetPackBorderRunnable, 1800L)
    }

    private val resetPackBorderRunnable = Runnable {
        packCard.background = UiKit.roundedBg(this, UiKit.SURFACE, 16, UiKit.BORDER)
    }

    private fun guideUserToEnroll() {
        scrollView.smoothScrollTo(0, enrollCard.top)
        enrollStatus.text = getString(R.string.wake_enroll_idle)
        enrollStatus.setTextColor(UiKit.AMBER)
        recordBtn.animate().cancel()
        recordBtn.animate().scaleX(1.04f).scaleY(1.04f).setDuration(140L).withEndAction {
            recordBtn.animate().scaleX(1f).scaleY(1f).setDuration(140L).start()
        }.start()
    }

    private fun onRecordClicked() {
        if (!WakeModelManager.isPackReady(this)) {
            guideUserToDownloadPack()
            return
        }
        val phrase = phraseField.text?.toString().orEmpty().trim()
        if (phrase.isNotEmpty()) store.setPhraseName(phrase)

        // If already enrolled and user taps Re-enroll, start fresh 3 takes.
        if (store.hasEnrolledProfile() && enrolledTemplates.isEmpty()) {
            enrolledTemplates.clear()
            enrolledPcm.clear()
        }
        ensureMicAndRun { captureEnrollmentSample() }
    }

    private sealed class CaptureOutcome {
        data class Ok(val pcm: ShortArray, val template: VoiceprintMatcher.EnrolledTemplate) : CaptureOutcome()
        data class Failed(val message: String) : CaptureOutcome()
    }

    @SuppressLint("MissingPermission")
    private fun captureEnrollmentSample() {
        stopCaptureAndTest(resumeWake = false)
        WakeWordService.pauseForSession()
        isCapturing = true
        val takeNum = enrolledTemplates.size + 1
        enrollStatus.text = getString(R.string.wake_say_phrase_now, store.phraseName(), takeNum, REQUIRED_SAMPLES)
        enrollStatus.setTextColor(UiKit.CYAN)
        syncUi()

        captureJob = uiScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                captureSingleUtteranceAndEmbed { phaseMsg ->
                    runOnUiThread {
                        if (isCapturing) {
                            enrollStatus.text = phaseMsg
                            enrollStatus.setTextColor(UiKit.CYAN)
                        }
                    }
                }
            }
            isCapturing = false
            VoiceLevels.reset()
            when (outcome) {
                is CaptureOutcome.Failed -> {
                    enrollStatus.text = outcome.message
                    enrollStatus.setTextColor(UiKit.AMBER)
                    syncUi()
                }
                is CaptureOutcome.Ok -> {
                    enrolledPcm += outcome.pcm
                    enrolledTemplates += outcome.template

                    if (enrolledTemplates.size < REQUIRED_SAMPLES) {
                        enrollStatus.text = getString(R.string.wake_sample_saved, enrolledTemplates.size, REQUIRED_SAMPLES)
                        enrollStatus.setTextColor(UiKit.GREEN)
                        syncUi()
                    } else {
                        val cal = VoiceprintMatcher.calibrate(store.phraseName(), enrolledTemplates.toList())
                        cal.onSuccess { profile ->
                            store.saveProfile(profile, enrolledPcm.toList())
                            store.setWakeEnabled(true)
                            WakeWordService.start(applicationContext)
                            enrolledTemplates.clear()
                            enrolledPcm.clear()
                            enrollStatus.text = getString(
                                R.string.wake_enroll_done_active,
                                profile.consistencyScore.toInt(),
                                profile.phraseName,
                            )
                            enrollStatus.setTextColor(UiKit.GREEN)
                            if (store.isChimeEnabled()) {
                                launch(Dispatchers.IO) { WakeChimePlayer.play() }
                            }
                        }.onFailure { err ->
                            enrolledTemplates.clear()
                            enrolledPcm.clear()
                            enrollStatus.text = err.message ?: getString(R.string.wake_sample_too_quiet)
                            enrollStatus.setTextColor(UiKit.AMBER)
                        }
                        syncUi()
                    }
                }
            }
        }
    }

    private fun toggleLiveTest() {
        if (isTesting) {
            stopCaptureAndTest()
            syncUi()
            return
        }
        if (!WakeModelManager.isPackReady(this)) {
            guideUserToDownloadPack()
            return
        }
        if (!store.hasEnrolledProfile()) {
            guideUserToEnroll()
            return
        }
        ensureMicAndRun { startLiveTestLoop() }
    }

    private fun onRecordNegativeClicked() {
        if (!WakeModelManager.isPackReady(this)) {
            guideUserToDownloadPack()
            return
        }
        if (!store.hasEnrolledProfile()) {
            guideUserToEnroll()
            return
        }
        ensureMicAndRun { captureNegativeSample() }
    }

    private fun captureNegativeSample() {
        stopCaptureAndTest(resumeWake = false)
        WakeWordService.pauseForSession()
        isCapturing = true
        enrollStatus.text = getString(R.string.wake_negative_prompt)
        enrollStatus.setTextColor(UiKit.CYAN)
        syncUi()

        captureJob = uiScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                captureSingleUtteranceAndEmbed { phaseMsg ->
                    runOnUiThread {
                        if (isCapturing) {
                            enrollStatus.text = phaseMsg
                            enrollStatus.setTextColor(UiKit.CYAN)
                        }
                    }
                }
            }
            isCapturing = false
            VoiceLevels.reset()
            when (outcome) {
                is CaptureOutcome.Failed -> {
                    enrollStatus.text = outcome.message
                    enrollStatus.setTextColor(UiKit.AMBER)
                }
                is CaptureOutcome.Ok -> {
                    val count = store.addNegativeTemplate(outcome.template)
                    enrollStatus.text = getString(R.string.wake_negative_saved, count)
                    enrollStatus.setTextColor(UiKit.GREEN)
                }
            }
            syncUi()
        }
    }

    @SuppressLint("MissingPermission")
    private fun startLiveTestLoop() {
        stopCaptureAndTest(resumeWake = false)
        WakeWordService.pauseForSession()
        val profile = store.loadProfile() ?: return
        isTesting = true
        testResultView.visibility = View.VISIBLE
        testResultView.text = getString(R.string.wake_test_listening, profile.phraseName)
        testResultView.setTextColor(UiKit.CYAN)
        syncUi()

        captureJob = uiScope.launch(Dispatchers.IO) {
            val vad = runCatching {
                SileroVadEngine(WakeModelManager.modelFile(applicationContext, WakeModelManager.SILERO_VAD_FILE))
            }.onFailure { err ->
                Log.w("HandsOff", "Live test failed to load Silero VAD", err)
            }.getOrNull() ?: run {
                withContext(Dispatchers.Main) {
                    isTesting = false
                    testResultView.text = getString(R.string.wake_sample_too_quiet)
                    testResultView.setTextColor(UiKit.AMBER)
                    syncUi()
                }
                return@launch
            }
            val emb = runCatching {
                SpeechEmbeddingEngine(
                    melModelFile = WakeModelManager.modelFile(applicationContext, WakeModelManager.MEL_SPECTROGRAM_FILE),
                    embeddingModelFile = WakeModelManager.modelFile(applicationContext, WakeModelManager.EMBEDDING_MODEL_FILE),
                )
            }.onFailure { err ->
                Log.w("HandsOff", "Live test failed to load embedding models", err)
            }.getOrNull() ?: run {
                vad.close()
                withContext(Dispatchers.Main) {
                    isTesting = false
                    testResultView.text = getString(R.string.wake_sample_too_quiet)
                    testResultView.setTextColor(UiKit.AMBER)
                    syncUi()
                }
                return@launch
            }
            val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val recorder = openAudioRecorder(maxOf(minBuf * 2, CHUNK_SAMPLES * 8))
            if (recorder == null) {
                vad.close()
                emb.close()
                withContext(Dispatchers.Main) {
                    isTesting = false
                    testResultView.text = getString(R.string.wake_mic_busy)
                    testResultView.setTextColor(UiKit.AMBER)
                    syncUi()
                }
                return@launch
            }

            try {
                recorder.startRecording()
                val preRoll = ShortArray(5_120)
                var preIdx = 0
                var preFilled = false
                val chunk = ShortArray(CHUNK_SAMPLES)
                val utterance = ArrayList<Short>(38_400)
                var inSpeech = false
                var silence = 0

                while (isActive && isTesting) {
                    val read = recorder.read(chunk, 0, CHUNK_SAMPLES)
                    if (read < CHUNK_SAMPLES) {
                        delay(16L)
                        continue
                    }
                    VoiceLevels.pulse((SileroVadEngine.computeRmsEnergy(chunk) * 5f).coerceIn(0f, 1f), System.currentTimeMillis() / 120f)
                    val prob = runCatching { vad.speechProbability(chunk) }.getOrDefault(0f)
                    if (!inSpeech) {
                        for (s in chunk) {
                            preRoll[preIdx] = s
                            preIdx = (preIdx + 1) % preRoll.size
                            if (preIdx == 0) preFilled = true
                        }
                        if (prob >= 0.55f) {
                            inSpeech = true
                            silence = 0
                            utterance.clear()
                            if (preFilled) for (i in preIdx until preRoll.size) utterance.add(preRoll[i])
                            for (i in 0 until preIdx) utterance.add(preRoll[i])
                            for (s in chunk) utterance.add(s)
                        }
                    } else {
                        for (s in chunk) utterance.add(s)
                        if (prob < 0.35f) silence++ else silence = 0
                        if (silence >= 10 || utterance.size >= 38_400) {
                            inSpeech = false
                            silence = 0
                            if (utterance.size >= 4_800) {
                                val pcm = ShortArray(utterance.size) { utterance[it] }
                                val candidate = runCatching { emb.extract(pcm) }.getOrNull()
                                if (candidate != null) {
                                    val res = VoiceprintMatcher.evaluate(
                                        candidate = candidate,
                                        profile = profile,
                                        sensitivity = store.sensitivity(),
                                        voiceMatchOnly = store.isVoiceMatchOnly(),
                                    )
                                    val phrasePct = ((1f - (res.phonemeDistance / 0.65f)).coerceIn(0f, 1f) * 100f).toInt()
                                    val voicePct = (res.speakerSimilarity.coerceIn(0f, 1f) * 100f).toInt()
                                    if (res.accepted && store.isChimeEnabled()) WakeChimePlayer.play()
                                    withContext(Dispatchers.Main) {
                                        testResultView.text = if (res.accepted) {
                                            getString(R.string.wake_test_match, phrasePct, voicePct)
                                        } else {
                                            getString(R.string.wake_test_reject, phrasePct, voicePct, res.reason)
                                        }
                                        testResultView.setTextColor(if (res.accepted) UiKit.GREEN else UiKit.AMBER)
                                    }
                                }
                            }
                            utterance.clear()
                            preIdx = 0
                            preFilled = false
                        }
                    }
                }
            } finally {
                runCatching { recorder.stop(); recorder.release() }
                runCatching { vad.close() }
                runCatching { emb.close() }
                VoiceLevels.reset()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun captureSingleUtteranceAndEmbed(onPhase: (String) -> Unit): CaptureOutcome {
        val vad = runCatching {
            SileroVadEngine(WakeModelManager.modelFile(applicationContext, WakeModelManager.SILERO_VAD_FILE))
        }.onFailure { err ->
            Log.w("HandsOff", "Enrollment failed to load Silero VAD", err)
        }.getOrNull() ?: return CaptureOutcome.Failed(getString(R.string.wake_sample_too_quiet) + " (VAD init failed)")

        val emb = runCatching {
            SpeechEmbeddingEngine(
                melModelFile = WakeModelManager.modelFile(applicationContext, WakeModelManager.MEL_SPECTROGRAM_FILE),
                embeddingModelFile = WakeModelManager.modelFile(applicationContext, WakeModelManager.EMBEDDING_MODEL_FILE),
            )
        }.onFailure { err ->
            Log.w("HandsOff", "Enrollment failed to load embedding models", err)
        }.getOrNull() ?: run {
            runCatching { vad.close() }
            return CaptureOutcome.Failed(getString(R.string.wake_sample_too_quiet) + " (model init failed)")
        }

        // Outer finally keeps `emb` alive until AFTER `emb.extract(pcm)` finishes!
        return try {
            val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val recorder = openAudioRecorder(maxOf(minBuf * 2, CHUNK_SAMPLES * 8))
            if (recorder == null) {
                return CaptureOutcome.Failed(getString(R.string.wake_mic_busy))
            }

            val collected = ArrayList<Short>(SAMPLE_RATE * 4)
            val preRoll = ShortArray(4_800)
            var preIdx = 0
            var preFilled = false
            val chunk = ShortArray(CHUNK_SAMPLES)
            var inSpeech = false
            var silenceAfterSpeech = 0
            var peakRms = 0f
            val startedAt = System.currentTimeMillis()

            try {
                recorder.startRecording()
                while (System.currentTimeMillis() - startedAt < 6_500L && isCapturing) {
                    val read = recorder.read(chunk, 0, CHUNK_SAMPLES)
                    if (read < CHUNK_SAMPLES) continue
                    val rms = SileroVadEngine.computeRmsEnergy(chunk)
                    if (rms > peakRms) peakRms = rms
                    VoiceLevels.pulse((rms * 7f).coerceIn(0f, 1f), System.currentTimeMillis() / 110f)
                    val prob = runCatching { vad.speechProbability(chunk) }
                        .onFailure { err -> Log.w("HandsOff", "Enrollment VAD inference failed", err) }
                        .getOrDefault(0f)
                    if (!inSpeech) {
                        for (s in chunk) {
                            preRoll[preIdx] = s
                            preIdx = (preIdx + 1) % preRoll.size
                            if (preIdx == 0) preFilled = true
                        }
                        if (prob >= 0.38f || rms >= 0.022f) {
                            inSpeech = true
                            onPhase(getString(R.string.wake_hearing_you))
                            if (preFilled) for (i in preIdx until preRoll.size) collected.add(preRoll[i])
                            for (i in 0 until preIdx) collected.add(preRoll[i])
                            for (s in chunk) collected.add(s)
                        }
                    } else {
                        for (s in chunk) collected.add(s)
                        if (prob < 0.25f && rms < 0.012f) silenceAfterSpeech++ else silenceAfterSpeech = 0
                        if (silenceAfterSpeech >= 13 || collected.size >= SAMPLE_RATE * 3.5) {
                            break
                        }
                    }
                }
            } finally {
                runCatching { recorder.stop(); recorder.release() }
                runCatching { vad.close() }
            }

            if (!inSpeech) {
                Log.w("HandsOff", "Enrollment detected no speech (peakRms=$peakRms)")
                return CaptureOutcome.Failed(getString(R.string.wake_sample_too_quiet))
            }
            if (collected.size < 4_800) {
                Log.w("HandsOff", "Enrollment utterance too short (${collected.size} samples, peakRms=$peakRms)")
                return CaptureOutcome.Failed(getString(R.string.wake_sample_too_quiet))
            }

            onPhase(getString(R.string.wake_processing_sample))
            val pcm = ShortArray(collected.size) { collected[it] }
            val template = runCatching { emb.extract(pcm) }
                .onFailure { err -> Log.w("HandsOff", "Enrollment embedding extract failed", err) }
                .getOrNull()
                ?: return CaptureOutcome.Failed(getString(R.string.wake_sample_too_quiet) + " (feature extract failed)")
            CaptureOutcome.Ok(pcm, template)
        } finally {
            runCatching { emb.close() }
        }
    }

    @SuppressLint("MissingPermission")
    private fun openAudioRecorder(bufSize: Int): AudioRecord? {
        val sources = intArrayOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC)
        for (source in sources) {
            val rec = runCatching {
                AudioRecord(
                    source,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufSize,
                )
            }.onFailure { err ->
                Log.w("HandsOff", "AudioRecord init failed for source=$source", err)
            }.getOrNull()
            if (rec != null && rec.state == AudioRecord.STATE_INITIALIZED) return rec
            rec?.let { runCatching { it.release() } }
        }
        return null
    }

    private fun stopCaptureAndTest(resumeWake: Boolean = true) {
        isCapturing = false
        isTesting = false
        captureJob?.cancel()
        captureJob = null
        VoiceLevels.reset()
        if (resumeWake && store.isWakeEnabled() && store.hasEnrolledProfile() && WakeModelManager.isPackReady(this)) {
            WakeWordService.onAgentSessionEnded(this)
        }
    }

    private fun showSensitivityPicker() {
        val current = store.sensitivity()
        val opts = listOf(
            DarkSheets.SheetOption("strict", getString(R.string.wake_sens_strict), getString(R.string.wake_sens_strict_sub)),
            DarkSheets.SheetOption("balanced", getString(R.string.wake_sens_balanced), getString(R.string.wake_sens_balanced_sub)),
            DarkSheets.SheetOption("sensitive", getString(R.string.wake_sens_sensitive), getString(R.string.wake_sens_sensitive_sub)),
        )
        DarkSheets.showPickerSheet(
            context = this,
            title = getString(R.string.wake_sensitivity_title),
            subtitle = getString(R.string.wake_sensitivity_sub),
            options = opts,
            selectedId = current.id,
            searchable = false,
        ) { chosen ->
            store.setSensitivity(VoiceprintMatcher.WakeSensitivity.fromId(chosen.id))
            syncUi()
        }
    }

    private fun sensitivityLabel(s: VoiceprintMatcher.WakeSensitivity): String = when (s) {
        VoiceprintMatcher.WakeSensitivity.STRICT -> getString(R.string.wake_sens_strict)
        VoiceprintMatcher.WakeSensitivity.BALANCED -> getString(R.string.wake_sens_balanced)
        VoiceprintMatcher.WakeSensitivity.SENSITIVE -> getString(R.string.wake_sens_sensitive)
    }

    private fun ensureMicAndRun(action: () -> Unit) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            action()
        } else {
            pendingActionAfterMic = action
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
}
