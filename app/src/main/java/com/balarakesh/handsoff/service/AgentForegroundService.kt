// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.service

import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.util.Log
import android.view.WindowManager
import android.widget.Toast
import com.balarakesh.handsoff.R
import com.balarakesh.handsoff.agent.AgentOrchestrator
import com.balarakesh.handsoff.agent.AppLauncher
import com.balarakesh.handsoff.agent.AppSkillsRegistry
import com.balarakesh.handsoff.agent.LiveTranscriptFastPath
import com.balarakesh.handsoff.agent.PromptBuilder
import com.balarakesh.handsoff.capture.AccessibilityScreenCapturer
import com.balarakesh.handsoff.capture.AudioStreamer
import com.balarakesh.handsoff.copilot.CopilotPromptBuilder
import java.util.Locale
import com.balarakesh.handsoff.capture.FrameCapturer
import com.balarakesh.handsoff.capture.ScreenCapturer
import com.balarakesh.handsoff.input.GestureDispatcher
import com.balarakesh.handsoff.memory.MemoryDatabase
import com.balarakesh.handsoff.memory.MemoryEngine
import com.balarakesh.handsoff.overlay.OverlayManager
import com.balarakesh.handsoff.overlay.VoiceLevels
import com.balarakesh.handsoff.providers.GeminiLiveTransport
import com.balarakesh.handsoff.providers.NetworkQualityMonitor
import com.balarakesh.handsoff.providers.ProviderStore
import com.balarakesh.handsoff.providers.SessionMode
import com.balarakesh.handsoff.providers.SpeedProfile
import com.balarakesh.handsoff.providers.VisionProviderFactory
import com.balarakesh.handsoff.scheduler.ScheduledTask
import com.balarakesh.handsoff.scheduler.ScheduledTaskDatabase
import com.balarakesh.handsoff.scheduler.TaskRunStatus
import com.balarakesh.handsoff.ui.MainActivity
import com.balarakesh.handsoff.AppInfo
// HandsOff: updater gate removed (pendingUpdate block deleted).
import com.balarakesh.handsoff.wake.WakeWordService
import com.balarakesh.handsoff.widget.HandsOffWidget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Foreground service managing the full lifecycle of an HandsOff session
 * in either Mode 1 (Gemini Live real-time WebSocket) or Mode 2 (Smart Vision multi-provider).
 */
class AgentForegroundService : Service() {
    companion object {
        const val ACTION_STOP = "com.balarakesh.handsoff.ACTION_STOP"
        const val EXTRA_PROJECTION = "projection"
        const val EXTRA_MODE = "mode"
        const val EXTRA_TASK = "task"
        const val EXTRA_STAY_IN_APP = "stay_in_app"
        const val EXTRA_SCHEDULED_TASK_ID = "scheduled_task_id"
        private const val SESSION_MAX_MS = 10 * 60 * 1000L
        private const val SCHEDULED_SESSION_MAX_MS = 2 * 60 * 1000L

        fun scheduledTaskIntent(context: Context, task: ScheduledTask): Intent {
            val cfg = runCatching { ProviderStore(context).load() }.getOrNull()
            val mode = if (cfg != null && cfg.validateForMode(SessionMode.SMART_VISION) == null) {
                SessionMode.SMART_VISION
            } else {
                cfg?.mode ?: SessionMode.SMART_VISION
            }
            return Intent(context, AgentForegroundService::class.java)
                .putExtra(EXTRA_MODE, mode.id)
                .putExtra(EXTRA_TASK, task.prompt)
                .putExtra(EXTRA_SCHEDULED_TASK_ID, task.id)
                .putExtra(EXTRA_STAY_IN_APP, true)
        }

        fun triggerPromptIntent(context: Context, title: String, prompt: String): Intent {
            val cfg = runCatching { ProviderStore(context).load() }.getOrNull()
            val mode = if (cfg != null && cfg.validateForMode(SessionMode.SMART_VISION) == null) {
                SessionMode.SMART_VISION
            } else {
                cfg?.mode ?: SessionMode.SMART_VISION
            }
            return Intent(context, AgentForegroundService::class.java)
                .putExtra(EXTRA_MODE, mode.id)
                .putExtra(EXTRA_TASK, prompt)
                .putExtra(EXTRA_STAY_IN_APP, true)
        }

        private val _status = MutableStateFlow("Idle")
        val status = _status.asStateFlow()

        @Volatile
        var active: AgentForegroundService? = null
            private set

        /**
         * Returns the latest JPEG frame captured by the active live session without
         * opening a second screen capture pipeline or contending with `takeScreenshot()`.
         */
        fun latestLiveFrameJpeg(maxAgeMs: Long = 3_500L): ByteArray? {
            val frame = active?.capturer?.latestFrame() ?: return null
            val age = System.currentTimeMillis() - frame.timestampMs
            return if (age in 0L..maxAgeMs && frame.jpeg.isNotEmpty()) frame.jpeg else null
        }

        /**
         * Shares the active session's [FrameCapturer] to grab a frame on the single
         * capture channel when Screen HandsOff runs alongside a live session.
         */
        suspend fun captureSharedFrameJpeg(timeoutMs: Long = 1_600L): ByteArray? {
            val cap = active?.capturer ?: return null
            latestLiveFrameJpeg(2_500L)?.let { return it }
            return runCatching { cap.captureFreshFrame(afterMs = 0L, timeoutMs = timeoutMs)?.jpeg }.getOrNull()
        }

        fun hasActiveLiveVoice(): Boolean = active?.liveTransport != null

        /**
         * Routes a Screen HandsOff command directly into the running Gemini Live voice session
         * so HandsOff Live stays the single speaker and executor with zero voice overlap.
         */
        fun dispatchLiveCommand(prompt: String): Boolean {
            val svc = active ?: return false
            val live = svc.liveTransport ?: return false
            val trimmed = prompt.trim()
            if (trimmed.isEmpty()) return false
            latestLiveFrameJpeg(3_500L)?.let { frame ->
                runCatching { live.sendScreenFrame(frame, force = true) }
            }
            live.sendTextContext(trimmed)
            return true
        }

        internal fun resolveForegroundServiceTypes(
            hasProjection: Boolean,
            isLiveVoice: Boolean,
            sdkInt: Int,
        ): Int {
            var types = 0
            if (hasProjection) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            if (isLiveVoice) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            if (types == 0 && sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                types = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            }
            return types
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var ax: ControlAccessibilityService
    private lateinit var screenBounds: Rect

    private var overlay: OverlayManager? = null
    private var activeGestures: GestureDispatcher? = null
    @Volatile
    private var capturer: FrameCapturer? = null
    private var orchestrator: AgentOrchestrator? = null
    private var audioStreamer: AudioStreamer? = null
    @Volatile
    private var liveTransport: GeminiLiveTransport? = null
    private var networkMonitor: NetworkQualityMonitor? = null
    private var framePumpJob: Job? = null
    private var fastPathJob: Job? = null
    private var liveFastPath: LiveTranscriptFastPath? = null
    private var tts: TextToSpeech? = null
    private var receiverRegistered = false
    private var activeScheduledTaskId: String? = null
    private var scheduledStartedAtMs: Long = 0L

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            stopSession("Screen locked")
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSession("Stopped")
            return START_NOT_STICKY
        }
        if (active != null) return START_NOT_STICKY

        val projection = extractProjectionIntent(intent)
        val access = ControlAccessibilityService.instance
        if (access == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        val config = ProviderStore(this).load()
        val canUseZeroPrompt = config.useZeroPromptCapture && access.canTakeScreenshotNow()
        if (projection == null && !canUseZeroPrompt) {
            stopSelf()
            return START_NOT_STICKY
        }
        val modeId = intent?.getStringExtra(EXTRA_MODE) ?: config.mode.id
        val mode = SessionMode.entries.firstOrNull { it.id == modeId } ?: config.mode
        val task = intent?.getStringExtra(EXTRA_TASK).orEmpty().trim()
        val scheduledTaskId = intent?.getStringExtra(EXTRA_SCHEDULED_TASK_ID)?.takeIf { it.isNotBlank() }
        activeScheduledTaskId = scheduledTaskId
        scheduledStartedAtMs = if (scheduledTaskId != null) System.currentTimeMillis() else 0L

        val validationError = config.validateForMode(mode)
        if (validationError != null) {
            Toast.makeText(this, validationError, Toast.LENGTH_LONG).show()
            stopSelf()
            return START_NOT_STICKY
        }

        ax = access
        ax.dismissEndAlert()
        WakeWordService.pauseForSession()
        active = this
        AppLauncher.warmCacheAsync(applicationContext)
        _status.value = getString(R.string.connecting)

        val nm = getSystemService(NotificationManager::class.java)!!
        nm.createNotificationChannel(
            NotificationChannel("handsoff_session", getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW),
        )
        val stopPending = PendingIntent.getService(
            this,
            0,
            Intent(this, javaClass).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val note = Notification.Builder(this, "handsoff_session")
            .setSmallIcon(R.drawable.ic_handsoff_tile)
            .setContentTitle(getString(R.string.session_active))
            .setContentText(getString(R.string.session_tap_stop))
            .setContentIntent(stopPending)
            .setOngoing(true)
            .build()

        val fgTypes = resolveForegroundServiceTypes(
            hasProjection = projection != null,
            isLiveVoice = mode == SessionMode.GEMINI_LIVE,
            sdkInt = Build.VERSION.SDK_INT,
        )
        if (fgTypes != 0) {
            startForeground(1, note, fgTypes)
        } else {
            startForeground(1, note)
        }

        val screenOffFilter = IntentFilter(Intent.ACTION_SCREEN_OFF)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(screenOffReceiver, screenOffFilter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(screenOffReceiver, screenOffFilter)
        }
        receiverRegistered = true

        try {
            val wm = ax.getSystemService(WindowManager::class.java)!!
            screenBounds = Rect(wm.maximumWindowMetrics.bounds)
            val density = resources.displayMetrics.densityDpi

            val ov = OverlayManager(
                service = ax,
                useAnswerCard = config.useAnswerCard,
                onStopRequested = { main.post { stopSession("Stopped") } },
            ).also { overlay = it }
            val gestures = GestureDispatcher(ax, screenBounds, ov).also { activeGestures = it }
            val memoryEngine = if (config.memoryEnabled) MemoryEngine(MemoryDatabase(this)) else null
            val netMon = NetworkQualityMonitor(this).also {
                it.refreshFromSystem()
                networkMonitor = it
            }
            HandsOffWidget.refresh(this)
            val cap: FrameCapturer = if (projection != null) {
                ScreenCapturer(
                    context = this,
                    projectionData = projection,
                    screenWidth = screenBounds.width(),
                    screenHeight = screenBounds.height(),
                    densityDpi = density,
                    onStopped = { main.post { stopSession("Screen sharing stopped") } },
                    // HandsOff: banking/blocked apps produce no capturable frames.
                    isBlocked = { ax.isCurrentPackageBlocked() },
                )
            } else {
                AccessibilityScreenCapturer(
                    service = ax,
                    onNoAccess = {
                        main.post { stopSession("Re-enable HandsOff Controls to allow screen capture") }
                    },
                )
            }.also {
                capturer = it
                val forceLow = config.speedProfile == SpeedProfile.DATA_SAVER ||
                    (config.speedProfile == SpeedProfile.AUTO && netMon.isSlowNetwork())
                it.setLowBandwidth(forceLow)
                // Keep MediaProjection hot (250ms); AccessibilityScreenCapturer enforces its own >=950ms idle poll.
                it.start(minIntervalMs = 250L)
            }

            if (config.speakReplies && mode == SessionMode.SMART_VISION) {
                tts = TextToSpeech(this) { /* ready on callback */ }
            }

            val runtimeCtx = PromptBuilder.RuntimeContext(
                appVersion = AppInfo.installedVersionName(this),
                androidRelease = Build.VERSION.RELEASE.orEmpty().ifBlank { "unknown" },
                sdkInt = Build.VERSION.SDK_INT,
                deviceModel = "${Build.MANUFACTURER.orEmpty()} ${Build.MODEL.orEmpty()}".trim().ifBlank { "Android device" },
                captureMode = if (projection != null) "MediaProjection" else "Zero-Prompt Accessibility Capture",
                providerName = config.providerType.displayName.substringBefore(" ("),
                modelName = if (mode == SessionMode.GEMINI_LIVE) config.geminiLiveModel else config.visionModel,
                speedProfile = config.speedProfile.label,
                memoryEnabled = config.memoryEnabled,
                preferredLanguage = "English (en-US)",
            )
            val runtimeBlock = PromptBuilder.buildRuntimeContextBlock(runtimeCtx)

            val brain = AgentOrchestrator(
                service = ax,
                screenBounds = screenBounds,
                capturer = cap,
                overlay = ov,
                gestures = gestures,
                config = config,
                onSpeak = { text ->
                    // HandsOff (fix): speak Arabic text with an Arabic voice, everything else
                    // with the device-locale voice instead of one fixed default.
                    runCatching {
                        val loc = if (CopilotPromptBuilder.isPredominantlyArabic(text)) Locale("ar") else Locale.US
                        tts?.setLanguage(loc)
                        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "handsoff_reply")
                    }
                },
                onStatus = { statusText ->
                    _status.value = statusText
                    main.post {
                        ov.setPillState(statusText, 0xff22d3ee.toInt())
                        ov.announce(statusText)
                    }
                },
                memory = memoryEngine,
                onPostActionFramePush = { settledAtMs ->
                    // Launch asynchronously so Gemini receives toolResponse immediately without waiting on JPEG capture.
                    scope.launch {
                        netMon.refreshFromSystem()
                        liveTransport?.queueSizeBytes()?.let(netMon::recordQueueBytes)
                        val forceLow = config.speedProfile == SpeedProfile.DATA_SAVER ||
                            (config.speedProfile == SpeedProfile.AUTO && netMon.isSlowNetwork())
                        cap.setLowBandwidth(forceLow)
                        val frame = cap.captureFreshFrame(afterMs = settledAtMs - 80L, timeoutMs = 450L) ?: cap.latestFrame()
                        frame?.let {
                            liveTransport?.sendScreenFrame(
                                jpeg = it.jpeg,
                                force = true,
                                visualHash = it.visualHash,
                                uiFingerprint = orchestrator?.latestUiFingerprint().orEmpty(),
                            )
                        }
                    }
                },
                networkMonitor = netMon,
                runtimeContextBlock = runtimeBlock,
            ).also { orchestrator = it }

            val stayInApp = intent?.getBooleanExtra(EXTRA_STAY_IN_APP, false) == true || config.stayInCurrentApp
            val preHomeRev = ax.currentUiRevision()
            if (!stayInApp) {
                ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            }
            val maxMs = if (scheduledTaskId != null) SCHEDULED_SESSION_MAX_MS else SESSION_MAX_MS
            main.postDelayed({ stopSession(getString(R.string.pill_timeout), timedOut = true) }, maxMs)

            if (mode == SessionMode.GEMINI_LIVE) {
                startGeminiLive(config, brain, cap, ov, memoryEngine, runtimeBlock)
            } else {
                startSmartVision(config, task, brain, ov, waitForHome = !stayInApp, preHomeRev = preHomeRev)
            }
        } catch (e: Exception) {
            Log.e("HandsOff", "Failed to start session", e)
            stopSession("Startup failed. Check your internet connection and your Gemini API key, then tap Start again.")
        }

        return START_NOT_STICKY
    }

    private fun startSmartVision(
        config: com.balarakesh.handsoff.providers.ProviderConfig,
        task: String,
        brain: AgentOrchestrator,
        ov: OverlayManager,
        waitForHome: Boolean,
        preHomeRev: Long,
    ) {
        if (task.isBlank()) {
            stopSession("Enter or speak a task first")
            return
        }
        ov.connected(voice = false)
        ov.targetChanged(true)
        ov.setCursorBusy(true)
        ov.setPillState(getString(R.string.working), 0xff3b82f6.toInt())
        _status.value = getString(R.string.working)

        val pulseJob = scope.launch {
            var phase = 0f
            while (isActive) {
                VoiceLevels.pulse(0.42f, phase)
                phase += 0.35f
                delay(70L)
            }
        }

        scope.launch {
            if (waitForHome) {
                ax.awaitUiSettle(
                    sinceRevision = preHomeRev,
                    expectPackageChangeFrom = packageName,
                    minSettleMs = 80L,
                    maxWaitMs = 450L,
                )
            }
            val provider = VisionProviderFactory.createResilient(
                config = config,
                onLatencySample = { ms -> networkMonitor?.recordRtt(ms) },
            ) { from, to, reason ->
                val label = if (reason == "slow primary") "Turbo switch → ${to.substringAfter(':')}" else "Switching to ${to.substringAfter(':')}"
                main.post { ov.setPillState(label, 0xfff59e0b.toInt()) }
                Log.i("HandsOff", "Fallback from $from to $to ($reason)")
            }
            val thinking = VisionProviderFactory.createThinking(config)
            val result = try {
                brain.runSmartVisionTask(task, provider, thinking)
            } finally {
                main.post { ov.setCursorBusy(false) }
            }
            pulseJob.cancel()
            VoiceLevels.reset()
            main.post { stopSession(result, timedOut = false) }
        }
    }

    private fun startGeminiLive(
        config: com.balarakesh.handsoff.providers.ProviderConfig,
        brain: AgentOrchestrator,
        cap: FrameCapturer,
        ov: OverlayManager,
        memory: MemoryEngine?,
        runtimeBlock: String = "",
    ) {
        val memBlock = buildString {
            if (runtimeBlock.isNotBlank()) appendLine(runtimeBlock)
            val oem = AppSkillsRegistry.oemHint(Build.MANUFACTURER)
            if (oem.isNotBlank()) {
                if (isNotEmpty()) appendLine()
                appendLine(oem)
            }
            val recalled = memory?.recall(task = "", activeApp = null)?.toFencedBlock().orEmpty()
            if (recalled.isNotBlank()) {
                if (isNotEmpty()) appendLine()
                append(recalled)
            }
        }
        val initialLowNet = networkMonitor?.isSlowNetwork() == true
        val liveMediaRes = if (config.speedProfile == SpeedProfile.AUTO && !initialLowNet) {
            "MEDIA_RESOLUTION_MEDIUM"
        } else {
            "MEDIA_RESOLUTION_LOW"
        }
        val fastPath = LiveTranscriptFastPath().also { liveFastPath = it }
        val transport = GeminiLiveTransport(
            model = config.geminiLiveModel,
            apiKey = config.effectiveGeminiLiveKey(),
            memoryBlock = memBlock,
            mediaResolution = liveMediaRes,
            networkMonitor = networkMonitor,
            callbacks = object : GeminiLiveTransport.Callbacks {
                override fun onReady() {
                    main.post {
                        ov.connected(voice = true)
                        ov.targetChanged(true)
                        ov.setPillState(getString(R.string.listening), 0xff22d3ee.toInt())
                        _status.value = getString(R.string.listening)
                    }
                    audioStreamer = AudioStreamer(scope) { pcm ->
                        VoiceLevels.pushPcm16(pcm, AudioStreamer.IN_SAMPLE_RATE)
                        liveTransport?.sendAudioChunk(pcm)
                    }.also { it.start() }

                    framePumpJob = scope.launch {
                        while (isActive) {
                            networkMonitor?.let { nm ->
                                nm.refreshFromSystem()
                                liveTransport?.queueSizeBytes()?.let(nm::recordQueueBytes)
                                val forceLow = config.speedProfile == SpeedProfile.DATA_SAVER ||
                                    (config.speedProfile == SpeedProfile.AUTO && nm.isSlowNetwork())
                                cap.setLowBandwidth(forceLow)
                            }
                            val suppressIdle = config.speedProfile == SpeedProfile.DATA_SAVER ||
                                networkMonitor?.isSlowNetwork() == true
                            if (!suppressIdle) {
                                cap.latestFrame()?.let { frame ->
                                    liveTransport?.sendScreenFrame(
                                        jpeg = frame.jpeg,
                                        visualHash = frame.visualHash,
                                        uiFingerprint = brain.latestUiFingerprint(),
                                    )
                                }
                            }
                            delay(1000L)
                        }
                    }
                }

                override fun onAudioOut(pcm24k: ByteArray) {
                    VoiceLevels.pushPcm16(pcm24k, AudioStreamer.OUT_SAMPLE_RATE)
                    audioStreamer?.playPcm24k(pcm24k)
                }

                override fun onTranscript(text: String) {
                    main.post { ov.announce(text) }
                }

                override fun onUserTranscript(text: String, isFinal: Boolean) {
                    val utterance = fastPath.appendChunk(text, isFinal)
                    if (utterance.isBlank()) return
                    if (isFinal) {
                        brain.onLiveUserUtterance(utterance)
                    }
                    fastPathJob?.cancel()
                    fastPathJob = scope.launch {
                        if (!isFinal) delay(LiveTranscriptFastPath.DEBOUNCE_MS)
                        val action = fastPath.tryMatchCandidate(utterance, isFinal) ?: return@launch
                        main.post {
                            ov.setCursorBusy(true)
                            ov.setPillState("⚡ Instant…", 0xff22c55e.toInt())
                        }
                        try {
                            brain.executeFastPathAction(action)
                        } finally {
                            main.post {
                                if (active === this@AgentForegroundService) {
                                    ov.setCursorBusy(false)
                                    ov.setPillState(getString(R.string.listening), 0xff22d3ee.toInt())
                                }
                            }
                        }
                    }
                }

                override fun onInterrupted() {
                    fastPathJob?.cancel()
                    fastPath.reset()
                    audioStreamer?.flushPlayback()
                    VoiceLevels.reset()
                    main.post { ov.setCursorBusy(false) }
                }

                override fun onToolCall(callId: String, name: String, args: JSONObject) {
                    fastPathJob?.cancel()
                    fastPath.reset()
                    main.post {
                        ov.setCursorBusy(true)
                        ov.setPillState("Acting…", 0xff22c55e.toInt())
                    }
                    scope.launch {
                        try {
                            val response = brain.executeLiveToolCall(name, args)
                            liveTransport?.sendToolResponse(callId, name, response)
                        } finally {
                            main.post {
                                if (active === this@AgentForegroundService) {
                                    ov.setCursorBusy(false)
                                    ov.setPillState(getString(R.string.listening), 0xff22d3ee.toInt())
                                }
                            }
                        }
                    }
                }

                override fun onError(message: String) {
                    // HandsOff (fix): plain-language failure, no raw codes/messages.
                    main.post { stopSession("Couldn't connect. Check your internet connection and your Gemini API key, then tap Start again.") }
                }

                override fun onClosed() {
                    main.post { stopSession("Live session ended") }
                }
            },
        )
        liveTransport = transport
        transport.connect()
    }

    fun onWindowStateChanged() {
        if (active !== this) return
        val hasTarget = runCatching { ax.currentTarget() != null }.getOrDefault(false)
        main.post { overlay?.targetChanged(hasTarget) }
    }

    fun onHumanTouchTakeover() {
        if (active !== this) return
        // Immediately stop assistant audio playback and politely yield the cursor when the user touches the screen.
        audioStreamer?.flushPlayback()
        if (activeGestures?.isDispatching() != true) {
            main.post { overlay?.returnCursorToDock() }
        }
        if (liveTransport == null) {
            orchestrator?.cancel()
            main.post { overlay?.announce("Paused: human touch detected") }
        }
    }

    fun stopSession(reason: String? = null, timedOut: Boolean = false) {
        if (active !== this) return
        active = null
        activeGestures = null
        main.removeCallbacksAndMessages(null)
        framePumpJob?.cancel()
        fastPathJob?.cancel()
        liveFastPath?.reset()
        runCatching { orchestrator?.flushLiveMemory() }
        orchestrator?.cancel()
        liveTransport?.close()
        audioStreamer?.close()
        capturer?.close()
        runCatching { tts?.stop(); tts?.shutdown() }
        if (receiverRegistered) {
            runCatching { unregisterReceiver(screenOffReceiver) }
            receiverRegistered = false
        }
        ax.clearBinding()
        val shownPill = if (reason != null && timedOut) overlay?.showEndPill(reason) == true else false
        if (!shownPill) overlay?.close()
        overlay = null
        VoiceLevels.reset()
        HandsOffWidget.markSessionCompleted(this)
        HandsOffWidget.refresh(this)
        _status.value = reason ?: "Idle"
        if (reason != null && !shownPill) {
            Toast.makeText(this, reason, Toast.LENGTH_SHORT).show()
        }
        val finishedScheduledId = activeScheduledTaskId
        val startedAt = scheduledStartedAtMs
        activeScheduledTaskId = null
        scheduledStartedAtMs = 0L
        if (finishedScheduledId != null) {
            val summary = reason ?: "Completed"
            val failed = timedOut ||
                summary.startsWith("Provider error", ignoreCase = true) ||
                summary.startsWith("Startup failed", ignoreCase = true) ||
                summary.startsWith("Stopped", ignoreCase = true) ||
                summary.startsWith("Screen locked", ignoreCase = true) ||
                summary.startsWith("Reached max steps", ignoreCase = true) ||
                summary.startsWith("Re-enable", ignoreCase = true)
            val status = if (failed) TaskRunStatus.FAILED else TaskRunStatus.SUCCESS
            runCatching {
                ScheduledTaskDatabase(applicationContext).markRunResult(
                    taskId = finishedScheduledId,
                    status = status,
                    summary = summary,
                    startedAt = if (startedAt > 0L) startedAt else System.currentTimeMillis(),
                    finishedAt = System.currentTimeMillis(),
                )
            }
        }
        scope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        WakeWordService.onAgentSessionEnded(applicationContext)
        stopSelf()
    }

    override fun onDestroy() {
        stopSession()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun extractProjectionIntent(intent: Intent?): Intent? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_PROJECTION, Intent::class.java)
        } else {
            intent?.getParcelableExtra(EXTRA_PROJECTION)
        }
}
