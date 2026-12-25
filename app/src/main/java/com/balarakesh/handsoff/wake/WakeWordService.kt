// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.wake

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.balarakesh.handsoff.R
import com.balarakesh.handsoff.providers.ProviderStore
import com.balarakesh.handsoff.providers.SessionMode
import com.balarakesh.handsoff.service.AgentForegroundService
import com.balarakesh.handsoff.service.ControlAccessibilityService
import com.balarakesh.handsoff.ui.MainActivity
import com.balarakesh.handsoff.ui.WakeWordSetupActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Low-power offline Wake Word & Voice Match Foreground Service (`microphone` type).
 *
 * - Runs Silero VAD v5 + Google 96-D Speech Embeddings + Sakoe-Chiba Cosine-DTW locally.
 * - Releases `AudioRecord` BEFORE playing the chime and launching [AgentForegroundService]
 *   to guarantee zero microphone contention.
 * - Resumes automatically after an active agent session finishes.
 */
class WakeWordService : Service() {
    companion object {
        const val CHANNEL_ID = "handsoff_wake"
        const val NOTIFICATION_ID = 3
        const val BOOT_RESUME_NOTIFICATION_ID = 4
        const val ACTION_STOP = "com.balarakesh.handsoff.WAKE_STOP"
        const val ACTION_RESUME = "com.balarakesh.handsoff.WAKE_RESUME"

        private const val SAMPLE_RATE = SileroVadEngine.SAMPLE_RATE
        private const val CHUNK_SAMPLES = SileroVadEngine.CHUNK_SAMPLES
        private const val PRE_ROLL_SAMPLES = 5_120 // 320 ms circular buffer
        private const val MAX_UTTERANCE_SAMPLES = 35_200 // 2.2 s max wake phrase
        private const val MIN_UTTERANCE_SAMPLES = 4_800 // 0.30 s minimum speech
        private const val END_SILENCE_CHUNKS = 9 // ~288 ms silence
        private const val QUIET_RESET_CHUNKS = 13 // ~416 ms silence after continuous speech
        private const val TRIGGER_COOLDOWN_MS = 2_200L

        @Volatile
        var isListening: Boolean = false
            private set

        @Volatile
        private var activeService: WakeWordService? = null

        fun start(context: Context) {
            val appCtx = context.applicationContext
            if (appCtx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
            val store = WakeProfileStore(appCtx)
            if (!store.isWakeEnabled() || !store.hasEnrolledProfile() || !WakeModelManager.isPackReady(appCtx)) return
            runCatching {
                appCtx.startForegroundService(Intent(appCtx, WakeWordService::class.java))
            }.onFailure { err ->
                Log.w("HandsOff", "Could not start WakeWordService", err)
            }
        }

        fun stop(context: Context) {
            val appCtx = context.applicationContext
            runCatching { appCtx.stopService(Intent(appCtx, WakeWordService::class.java)) }
        }

        /** Immediately releases the microphone so live session or enrollment can record cleanly. */
        fun pauseForSession() {
            activeService?.pauseListeningLoop()
        }

        /** Called when an active HandsOff voice session finishes so hands-free listening resumes. */
        fun onAgentSessionEnded(context: Context) {
            val appCtx = context.applicationContext
            val store = WakeProfileStore(appCtx)
            if (!store.isWakeEnabled() || !store.hasEnrolledProfile() || !WakeModelManager.isPackReady(appCtx)) return
            val svc = activeService
            if (svc != null) {
                svc.scheduleResumeListening(1_200L)
            } else {
                start(appCtx)
            }
        }

        /**
         * Android 14/15 forbids starting `microphone` FGS directly from `BOOT_COMPLETED`.
         * Posts a clean 1-tap notification to resume hands-free Wake Word safely.
         */
        fun postBootResumeNotification(context: Context) {
            val appCtx = context.applicationContext
            val nm = appCtx.getSystemService(NotificationManager::class.java) ?: return
            ensureChannel(appCtx, nm)
            val resumeIntent = PendingIntent.getActivity(
                appCtx,
                21,
                Intent(appCtx, WakeWordSetupActivity::class.java)
                    .putExtra(WakeWordSetupActivity.EXTRA_RESUME_WAKE, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val note = NotificationCompat.Builder(appCtx, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_handsoff_tile)
                .setContentTitle(appCtx.getString(R.string.wake_boot_title))
                .setContentText(appCtx.getString(R.string.wake_boot_body))
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setAutoCancel(true)
                .setSilent(true)
                .setContentIntent(resumeIntent)
                .build()
            nm.notify(BOOT_RESUME_NOTIFICATION_ID, note)
        }

        private fun ensureChannel(context: Context, nm: NotificationManager) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.wake_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
                enableLights(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var listenJob: Job? = null
    private var resumeJob: Job? = null
    private var vadEngine: SileroVadEngine? = null
    private var embeddingEngine: SpeechEmbeddingEngine? = null
    @Volatile
    private var paused = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            WakeProfileStore(applicationContext).setWakeEnabled(false)
            stopSelf()
            return START_NOT_STICKY
        }

        val store = WakeProfileStore(applicationContext)
        if (!store.isWakeEnabled() ||
            !store.hasEnrolledProfile() ||
            !WakeModelManager.isPackReady(applicationContext) ||
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            stopSelf()
            return START_NOT_STICKY
        }

        val nm = getSystemService(NotificationManager::class.java)
        nm?.let {
            ensureChannel(this, it)
            it.cancel(BOOT_RESUME_NOTIFICATION_ID)
        }

        val started = runCatching {
            val notif = buildNotification(store.phraseName())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                )
            } else {
                startForeground(NOTIFICATION_ID, notif)
            }
            true
        }.getOrDefault(false)

        if (!started) {
            stopSelf()
            return START_NOT_STICKY
        }

        activeService = this
        if (AgentForegroundService.active == null) {
            paused = false
            startListeningLoop()
        } else {
            paused = true
        }
        return START_STICKY
    }

    override fun onDestroy() {
        isListening = false
        if (activeService === this) activeService = null
        listenJob?.cancel()
        resumeJob?.cancel()
        runCatching { vadEngine?.close() }
        runCatching { embeddingEngine?.close() }
        vadEngine = null
        embeddingEngine = null
        scope.cancel()
        super.onDestroy()
    }

    private fun pauseListeningLoop() {
        paused = true
        isListening = false
        resumeJob?.cancel()
        listenJob?.cancel()
        listenJob = null
    }

    private fun scheduleResumeListening(delayMs: Long) {
        resumeJob?.cancel()
        resumeJob = scope.launch {
            delay(delayMs)
            if (!isActive) return@launch
            if (AgentForegroundService.active != null) return@launch
            val store = WakeProfileStore(applicationContext)
            if (!store.isWakeEnabled() || !store.hasEnrolledProfile()) {
                stopSelf()
                return@launch
            }
            paused = false
            startListeningLoop()
        }
    }

    @SuppressLint("MissingPermission")
    private fun startListeningLoop() {
        if (listenJob?.isActive == true) return
        listenJob = scope.launch {
            val store = WakeProfileStore(applicationContext)
            val profile = store.loadProfile() ?: run {
                stopSelf()
                return@launch
            }
            val vad = vadEngine ?: runCatching {
                SileroVadEngine(WakeModelManager.modelFile(applicationContext, WakeModelManager.SILERO_VAD_FILE))
            }.onFailure { err ->
                Log.w("HandsOff", "WakeWordService failed to load Silero VAD", err)
            }.getOrNull()?.also { vadEngine = it } ?: run {
                stopSelf()
                return@launch
            }
            val emb = embeddingEngine ?: runCatching {
                SpeechEmbeddingEngine(
                    melModelFile = WakeModelManager.modelFile(applicationContext, WakeModelManager.MEL_SPECTROGRAM_FILE),
                    embeddingModelFile = WakeModelManager.modelFile(applicationContext, WakeModelManager.EMBEDDING_MODEL_FILE),
                )
            }.onFailure { err ->
                Log.w("HandsOff", "WakeWordService failed to load speech embedding models", err)
            }.getOrNull()?.also { embeddingEngine = it } ?: run {
                stopSelf()
                return@launch
            }

            val audioMgr = getSystemService(AudioManager::class.java)
            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            val bufSize = maxOf(minBuf * 2, CHUNK_SAMPLES * 8)

            var recorder: AudioRecord? = null
            val preRoll = ShortArray(PRE_ROLL_SAMPLES)
            var preRollIdx = 0
            var preRollFilled = false
            val chunk = ShortArray(CHUNK_SAMPLES)
            val utterance = ArrayList<Short>(MAX_UTTERANCE_SAMPLES)
            var inSpeech = false
            var silenceChunks = 0
            var skipUntilSilence = false
            var quietResetChunks = 0
            var lastTriggerMs = 0L

            try {
                while (isActive && !paused) {
                    // Back off cleanly during phone calls or when an active session holds the mic.
                    val inCall = audioMgr?.mode == AudioManager.MODE_IN_CALL ||
                        audioMgr?.mode == AudioManager.MODE_IN_COMMUNICATION
                    if (AgentForegroundService.active != null || inCall) {
                        recorder?.let {
                            runCatching { it.stop(); it.release() }
                            recorder = null
                        }
                        isListening = false
                        delay(800L)
                        continue
                    }

                    if (recorder == null) {
                        val candidate = openAudioRecorderWithFallback(bufSize)
                        if (candidate == null) {
                            isListening = false
                            delay(1_200L)
                            continue
                        }
                        runCatching { candidate.startRecording() }.onFailure { err ->
                            Log.w("HandsOff", "WakeWordService startRecording failed", err)
                            runCatching { candidate.release() }
                            delay(1_200L)
                            continue
                        }
                        vad.resetState()
                        recorder = candidate
                        isListening = true
                    }

                    val read = recorder!!.read(chunk, 0, CHUNK_SAMPLES)
                    if (read <= 0) {
                        delay(20L)
                        continue
                    }
                    if (read < CHUNK_SAMPLES) continue

                    val prob = runCatching { vad.speechProbability(chunk) }.getOrDefault(0f)
                    if (skipUntilSilence) {
                        if (prob < 0.30f) quietResetChunks++ else quietResetChunks = 0
                        if (quietResetChunks >= QUIET_RESET_CHUNKS) {
                            skipUntilSilence = false
                            quietResetChunks = 0
                            preRollIdx = 0
                            preRollFilled = false
                        }
                        continue
                    }
                    if (!inSpeech) {
                        for (s in chunk) {
                            preRoll[preRollIdx] = s
                            preRollIdx = (preRollIdx + 1) % PRE_ROLL_SAMPLES
                            if (preRollIdx == 0) preRollFilled = true
                        }
                        if (prob >= 0.45f) {
                            inSpeech = true
                            silenceChunks = 0
                            utterance.clear()
                            if (preRollFilled) {
                                for (i in preRollIdx until PRE_ROLL_SAMPLES) utterance.add(preRoll[i])
                            }
                            for (i in 0 until preRollIdx) utterance.add(preRoll[i])
                            for (s in chunk) utterance.add(s)
                        }
                    } else {
                        for (s in chunk) utterance.add(s)
                        if (prob < 0.35f) silenceChunks++ else silenceChunks = 0
                        val timedOut = utterance.size >= MAX_UTTERANCE_SAMPLES
                        if (timedOut && silenceChunks < END_SILENCE_CHUNKS) {
                            // Continuous Speech Guard: ongoing conversation — discard instead of slicing mid-sentence!
                            inSpeech = false
                            silenceChunks = 0
                            skipUntilSilence = true
                            quietResetChunks = 0
                            utterance.clear()
                            preRollIdx = 0
                            preRollFilled = false
                            continue
                        }
                        if (silenceChunks >= END_SILENCE_CHUNKS) {
                            inSpeech = false
                            silenceChunks = 0
                            if (utterance.size >= MIN_UTTERANCE_SAMPLES &&
                                System.currentTimeMillis() - lastTriggerMs >= TRIGGER_COOLDOWN_MS
                            ) {
                                val pcm = ShortArray(utterance.size) { utterance[it] }
                                val candidate = runCatching { emb.extract(pcm) }
                                    .onFailure { err -> Log.w("HandsOff", "WakeWordService embedding extract failed", err) }
                                    .getOrNull()
                                if (candidate != null) {
                                    val result = VoiceprintMatcher.evaluate(
                                        candidate = candidate,
                                        profile = profile,
                                        sensitivity = store.sensitivity(),
                                        voiceMatchOnly = store.isVoiceMatchOnly(),
                                    )
                                    if (result.accepted) {
                                        lastTriggerMs = System.currentTimeMillis()
                                        Log.i("HandsOff", "Wake word matched (${(result.confidence * 100).toInt()}%, voice=${(result.speakerSimilarity * 100).toInt()}%)")
                                        // CRITICAL: release AudioRecord BEFORE chime & live session launch!
                                        recorder?.let {
                                            runCatching { it.stop(); it.release() }
                                            recorder = null
                                        }
                                        isListening = false
                                        paused = true
                                        if (store.isChimeEnabled()) WakeChimePlayer.play()
                                        launchLiveAssistant()
                                        break
                                    }
                                }
                            }
                            utterance.clear()
                            preRollIdx = 0
                            preRollFilled = false
                        }
                    }
                }
            } finally {
                isListening = false
                recorder?.let { runCatching { it.stop(); it.release() } }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun openAudioRecorderWithFallback(bufSize: Int): AudioRecord? {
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
                Log.w("HandsOff", "WakeWordService AudioRecord failed for source=$source", err)
            }.getOrNull()
            if (rec != null && rec.state == AudioRecord.STATE_INITIALIZED) return rec
            rec?.let { runCatching { it.release() } }
        }
        return null
    }

    private fun launchLiveAssistant() {
        val cfg = ProviderStore(applicationContext).load()
        val ax = ControlAccessibilityService.instance
        val canDirect = ax != null &&
            ax.canTakeScreenshotNow() &&
            cfg.useZeroPromptCapture &&
            cfg.validateForMode(SessionMode.GEMINI_LIVE) == null
        if (canDirect) {
            runCatching {
                applicationContext.startForegroundService(
                    Intent(applicationContext, AgentForegroundService::class.java)
                        .putExtra(AgentForegroundService.EXTRA_MODE, SessionMode.GEMINI_LIVE.id)
                        .putExtra(AgentForegroundService.EXTRA_TASK, "")
                        .putExtra(AgentForegroundService.EXTRA_STAY_IN_APP, true),
                )
            }
        } else {
            runCatching {
                applicationContext.startActivity(
                    Intent(applicationContext, MainActivity::class.java)
                        .putExtra(MainActivity.EXTRA_AUTO_START, true)
                        .putExtra(MainActivity.EXTRA_STAY_IN_APP, true)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                )
            }
        }
    }

    private fun buildNotification(phrase: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            22,
            Intent(this, WakeWordSetupActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            23,
            Intent(this, WakeWordService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_handsoff_tile)
            .setContentTitle(getString(R.string.wake_notif_title, phrase))
            .setContentText(getString(R.string.wake_notif_body))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openIntent)
            .addAction(0, getString(R.string.wake_pause_action), stopIntent)
            .build()
    }
}
