// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.providers

import android.util.Base64
import android.util.Log
import com.balarakesh.handsoff.agent.ActionParser
import com.balarakesh.handsoff.agent.PromptBuilder
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Bidirectional WebSocket transport for Google Gemini Live API (`BidiGenerateContent`).
 * Supports:
 * - Real-time 16 kHz PCM16LE mic audio streaming
 * - Adaptive <= 1 FPS JPEG screen frame streaming with WS backpressure guard
 * - 24 kHz PCM16LE assistant audio playback + barge-in interruption
 * - Tool calling (`toolCall` -> `toolResponse`)
 * - Low-latency VAD, mediaResolution, sliding-window context compression & safe setup fallback
 * - Session resumption with exponential backoff reconnect
 */
class GeminiLiveTransport(
    private val model: String,
    private val apiKey: String,
    private val baseUrl: String = ProviderType.GEMINI.defaultBaseUrl,
    private val callbacks: Callbacks,
    private val client: OkHttpClient = defaultWsClient(),
    private val memoryBlock: String = "",
    private val mediaResolution: String? = DEFAULT_MEDIA_RESOLUTION,
    private val networkMonitor: NetworkQualityMonitor? = null,
) : AutoCloseable {

    interface Callbacks {
        fun onReady()
        fun onAudioOut(pcm24k: ByteArray)
        fun onTranscript(text: String)
        fun onUserTranscript(text: String, isFinal: Boolean) {}
        fun onInterrupted()
        fun onToolCall(callId: String, name: String, args: JSONObject)
        fun onError(message: String)
        fun onClosed()
    }

    companion object {
        const val MIN_FRAME_INTERVAL_MS = 1000L // Idle Gemini Live video cap: <= 1 FPS
        const val FORCE_FRAME_INTERVAL_MS = 180L // Immediate post-action screen refresh guard
        const val MAX_WS_QUEUE_BYTES_FOR_VIDEO = 48_000L
        const val DEFAULT_MEDIA_RESOLUTION = "MEDIA_RESOLUTION_LOW"
        const val MAX_RECONNECT_ATTEMPTS = 3
        const val CONNECT_TIMEOUT_SECONDS = 45L
        internal val RECONNECT_BACKOFF_MS = longArrayOf(300L, 900L, 2000L)

        fun defaultWsClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()

        fun buildWsUrl(restBaseUrl: String): String {
            val trimmed = restBaseUrl.trim().trimEnd('/')
            if ((trimmed.startsWith("wss://") || trimmed.startsWith("ws://")) && trimmed.contains("BidiGenerateContent")) {
                return trimmed
            }
            val uri = URI(trimmed)
            val scheme = if (uri.scheme == "http" || uri.scheme == "ws") "ws" else "wss"
            val host = uri.authority ?: "generativelanguage.googleapis.com"
            val version = uri.path.split('/').firstOrNull { it.startsWith("v") } ?: "v1beta"
            return "$scheme://$host/ws/google.ai.generativelanguage.$version.GenerativeService.BidiGenerateContent"
        }

        fun buildSetupPayload(
            model: String,
            systemInstruction: String = PromptBuilder.GEMINI_LIVE_SYSTEM_PROMPT,
            tools: JSONArray = ActionParser.liveToolDeclarations(),
            resumptionHandle: String? = null,
            mediaResolution: String? = DEFAULT_MEDIA_RESOLUTION,
            includeLatencyTuning: Boolean = true,
        ): JSONObject {
            val resource = if (model.startsWith("models/")) model else "models/$model"
            val resumption = JSONObject()
            if (!resumptionHandle.isNullOrBlank()) {
                resumption.put("handle", resumptionHandle)
            }
            val generationConfig = JSONObject()
                .put("responseModalities", JSONArray().put("AUDIO"))
            // HandsOff: no speechConfig sent — native-audio Live models reject/ignore
            // an explicit language code and it broke setup; language is steered by prompt.
            if (includeLatencyTuning && !mediaResolution.isNullOrBlank()) {
                generationConfig.put("mediaResolution", mediaResolution)
            }
            val realtimeInputConfig = JSONObject()
                .put("activityHandling", "START_OF_ACTIVITY_INTERRUPTS")
            if (includeLatencyTuning) {
                realtimeInputConfig.put(
                    "automaticActivityDetection",
                    JSONObject()
                        .put("disabled", false)
                        // HandsOff (fix): low start sensitivity ignores random room noises;
                        // low end sensitivity + longer silence lets the speaker finish
                        // a sentence. Real human voice still interrupts (activityHandling).
                        .put("startOfSpeechSensitivity", "START_SENSITIVITY_LOW")
                        .put("endOfSpeechSensitivity", "END_SENSITIVITY_LOW")
                        .put("silenceDurationMs", 1200),
                )
            }
            val compression = if (includeLatencyTuning) {
                JSONObject()
                    .put("triggerTokens", 24000)
                    .put("slidingWindow", JSONObject().put("targetTokens", 12000))
            } else {
                JSONObject().put("slidingWindow", JSONObject())
            }
            val setup = JSONObject()
                .put("model", resource)
                .put("generationConfig", generationConfig)
                .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemInstruction))))
                .put("tools", JSONArray().put(JSONObject().put("functionDeclarations", tools)))
                .put("outputAudioTranscription", JSONObject())
                .put("inputAudioTranscription", JSONObject())
                .put("realtimeInputConfig", realtimeInputConfig)
                .put("contextWindowCompression", compression)
                .put("sessionResumption", resumption)
            return JSONObject().put("setup", setup)
        }

        internal fun shouldSendFrame(
            nowMs: Long,
            lastFrameAtMs: Long,
            force: Boolean,
            queueSizeBytes: Long,
            networkTier: NetworkTier,
            visualHash: Long,
            lastSentVisualHash: Long,
            uiFingerprint: String,
            lastSentUiFingerprint: String,
        ): Boolean {
            if (queueSizeBytes >= MAX_WS_QUEUE_BYTES_FOR_VIDEO) return false
            if (!force && networkTier == NetworkTier.SLOW) return false
            val minGap = if (force) FORCE_FRAME_INTERVAL_MS else MIN_FRAME_INTERVAL_MS
            if (nowMs - lastFrameAtMs < minGap) return false
            if (!force &&
                visualHash != 0L &&
                visualHash == lastSentVisualHash &&
                (uiFingerprint.isEmpty() || uiFingerprint == lastSentUiFingerprint)
            ) {
                return false
            }
            return true
        }
    }

    private val closed = AtomicBoolean(false)
    private val ready = AtomicBoolean(false)
    private val attemptReady = AtomicBoolean(false)
    private val useMinimalSetup = AtomicBoolean(false)
    private val reconnectAttempts = AtomicInteger(0)
    private val connectAttempt = AtomicInteger(0)
    private val lastFrameAtMs = AtomicLong(0L)
    private val lastSentVisualHash = AtomicLong(0L)
    @Volatile private var lastSentUiFingerprint: String = ""
    @Volatile private var ws: WebSocket? = null
    @Volatile private var resumptionHandle: String? = null
    @Volatile private var rotating = false
    private val reconnectScheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "HandsOff-LiveReconnect").apply { isDaemon = true }
    }

    fun queueSizeBytes(): Long = ws?.queueSize() ?: 0L

    internal fun isUsingMinimalSetup(): Boolean = useMinimalSetup.get()

    fun connect() {
        if (closed.get()) return
        if (apiKey.isBlank()) {
            callbacks.onError("Missing Gemini API key")
            return
        }
        // HandsOff (fix): watchdog — if setupComplete never arrives, fail instead
        // of hanging on "Connecting…" until the session cap.
        attemptReady.set(false)
        val attempt = connectAttempt.incrementAndGet()
        runCatching {
            reconnectScheduler.schedule({
                if (!attemptReady.get() && !closed.get() && connectAttempt.get() == attempt) {
                    close()
                    callbacks.onError("Gemini Live connection timed out")
                }
            }, CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        }
        val url = buildWsUrl(baseUrl)
        val request = Request.Builder()
            .url(url)
            .header("x-goog-api-key", apiKey)
            .build()

        ws = client.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    if (closed.get()) { webSocket.cancel(); return }
                    val sysPrompt = if (memoryBlock.isNotBlank()) {
                        "${PromptBuilder.GEMINI_LIVE_SYSTEM_PROMPT}\n\n$memoryBlock"
                    } else {
                        PromptBuilder.GEMINI_LIVE_SYSTEM_PROMPT
                    }
                    val setup = buildSetupPayload(
                        model = model,
                        systemInstruction = sysPrompt,
                        resumptionHandle = resumptionHandle,
                        mediaResolution = mediaResolution,
                        includeLatencyTuning = !useMinimalSetup.get(),
                    )
                    webSocket.send(setup.toString())
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    handleServerMessage(text)
                }

                override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
                    handleServerMessage(bytes.utf8())
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (closed.get()) return
                    val code = response?.code
                    if (!ready.get() && !useMinimalSetup.get() && useMinimalSetup.compareAndSet(false, true)) {
                        Log.w("HandsOff", "Gemini Live setup failed before ready; retrying minimal setup")
                        rotateSocket(immediate = true)
                        return
                    }
                    if (!rotating && resumptionHandle != null && ready.get()) {
                        val attempt = reconnectAttempts.getAndIncrement()
                        if (attempt < MAX_RECONNECT_ATTEMPTS) {
                            val delayMs = RECONNECT_BACKOFF_MS[attempt]
                            Log.i("HandsOff", "Scheduling Gemini Live reconnect attempt ${attempt + 1} in ${delayMs}ms")
                            runCatching {
                                reconnectScheduler.schedule({ rotateSocket(immediate = true) }, delayMs, TimeUnit.MILLISECONDS)
                            }.onFailure {
                                callbacks.onError("Gemini Live reconnect failed: ${sanitizeError(t.message ?: t.javaClass.simpleName, apiKey)}")
                            }
                            return
                        }
                    }
                    val detail = sanitizeError(t.message ?: t.javaClass.simpleName, apiKey)
                    callbacks.onError(if (code != null) "Gemini Live HTTP $code: $detail" else "Gemini Live error: $detail")
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (closed.get() || rotating) return
                    if (!ready.get() && !useMinimalSetup.get() && useMinimalSetup.compareAndSet(false, true)) {
                        Log.w("HandsOff", "Gemini Live closed before setupComplete (code=$code); retrying minimal setup")
                        rotateSocket(immediate = true)
                        return
                    }
                    callbacks.onClosed()
                }
            },
        )
    }

    fun sendAudioChunk(pcm16k: ByteArray) {
        if (closed.get() || !attemptReady.get() || pcm16k.isEmpty()) return
        val msg = JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "audio",
                JSONObject()
                    .put("mimeType", "audio/pcm;rate=16000")
                    .put("data", encodeBase64(pcm16k)),
            ),
        )
        ws?.send(msg.toString())
    }

    fun sendScreenFrame(
        jpeg: ByteArray,
        nowMs: Long = System.currentTimeMillis(),
        force: Boolean = false,
        visualHash: Long = 0L,
        uiFingerprint: String = "",
    ): Boolean {
        if (closed.get() || !attemptReady.get() || jpeg.isEmpty()) return false
        val queued = ws?.queueSize() ?: 0L
        networkMonitor?.recordQueueBytes(queued)
        val tier = networkMonitor?.currentTier() ?: NetworkTier.FAST
        val prev = lastFrameAtMs.get()
        if (!shouldSendFrame(
                nowMs = nowMs,
                lastFrameAtMs = prev,
                force = force,
                queueSizeBytes = queued,
                networkTier = tier,
                visualHash = visualHash,
                lastSentVisualHash = lastSentVisualHash.get(),
                uiFingerprint = uiFingerprint,
                lastSentUiFingerprint = lastSentUiFingerprint,
            )
        ) {
            return false
        }
        if (!lastFrameAtMs.compareAndSet(prev, nowMs)) return false
        if (visualHash != 0L) lastSentVisualHash.set(visualHash)
        if (uiFingerprint.isNotEmpty()) lastSentUiFingerprint = uiFingerprint
        val msg = JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "video",
                JSONObject()
                    .put("mimeType", "image/jpeg")
                    .put("data", encodeBase64(jpeg)),
            ),
        )
        return ws?.send(msg.toString()) == true
    }

    fun sendTextContext(text: String) {
        if (closed.get() || !attemptReady.get() || text.isBlank()) return
        val msg = JSONObject().put("realtimeInput", JSONObject().put("text", text))
        ws?.send(msg.toString())
    }

    fun sendToolResponse(callId: String, name: String, responseObj: JSONObject) {
        if (closed.get()) return
        val fnResp = JSONObject()
            .put("id", callId)
            .put("name", name)
            .put("response", responseObj)
        val payload = JSONObject().put(
            "toolResponse",
            JSONObject().put("functionResponses", JSONArray().put(fnResp)),
        )
        ws?.send(payload.toString())
    }

    internal fun handleServerMessage(raw: String) {
        if (closed.get()) return
        val msg = runCatching { JSONObject(raw) }.getOrNull() ?: return

        msg.optJSONObject("error")?.let { err ->
            if (!ready.get() && !closed.get() && useMinimalSetup.compareAndSet(false, true)) {
                Log.w("HandsOff", "Gemini Live setup rejected optional tuning; retrying minimal setup")
                if (ws != null) rotateSocket(immediate = true)
                return
            }
            val detail = sanitizeError(err.optString("message", err.optString("status", "unknown")), apiKey)
            callbacks.onError("Gemini Live error: $detail")
            return
        }

        val resumption = msg.optJSONObject("sessionResumptionUpdate") ?: msg.optJSONObject("session_resumption_update")
        if (resumption != null) {
            val handle = resumption.optString("newHandle", resumption.optString("new_handle", ""))
            if (handle.isNotBlank()) resumptionHandle = handle
        }

        if (msg.has("goAway") || msg.has("go_away")) {
            if (resumptionHandle != null) rotateSocket(immediate = true)
        }

        if (msg.has("setupComplete") || msg.has("setup_complete")) {
            val wasReady = ready.getAndSet(true)
            attemptReady.set(true)
            rotating = false
            reconnectAttempts.set(0)
            if (!wasReady) callbacks.onReady()
            return
        }

        val toolCall = msg.optJSONObject("toolCall")
        if (toolCall != null) {
            val calls = toolCall.optJSONArray("functionCalls")
            if (calls != null) {
                for (i in 0 until calls.length()) {
                    val fc = calls.optJSONObject(i) ?: continue
                    val id = fc.optString("id", "")
                    val name = fc.optString("name", "")
                    val args = fc.optJSONObject("args") ?: JSONObject()
                    if (name.isNotBlank()) callbacks.onToolCall(id, name, args)
                }
            }
        }

        val serverContent = msg.optJSONObject("serverContent") ?: msg.optJSONObject("server_content") ?: return
        if (serverContent.optBoolean("interrupted", false)) {
            callbacks.onInterrupted()
            return
        }

        val inTx = serverContent.optJSONObject("inputTranscription") ?: serverContent.optJSONObject("input_transcription")
        val inText = inTx?.optString("text", "").orEmpty()
        val turnComplete = serverContent.optBoolean("turnComplete", false) ||
            serverContent.optBoolean("turn_complete", false) ||
            serverContent.optBoolean("generationComplete", false) ||
            serverContent.optBoolean("generation_complete", false)
        if (inText.isNotEmpty() || turnComplete) {
            callbacks.onUserTranscript(inText, turnComplete)
        }

        val outTx = serverContent.optJSONObject("outputTranscription") ?: serverContent.optJSONObject("output_transcription")
        outTx?.optString("text", "")?.takeIf { it.isNotBlank() }?.let(callbacks::onTranscript)

        val modelTurn = serverContent.optJSONObject("modelTurn") ?: serverContent.optJSONObject("model_turn") ?: return
        val parts = modelTurn.optJSONArray("parts") ?: return
        for (i in 0 until parts.length()) {
            val part = parts.optJSONObject(i) ?: continue
            if (part.optBoolean("thought", false)) continue
            val inline = part.optJSONObject("inlineData") ?: part.optJSONObject("inline_data")
            if (inline != null) {
                val b64 = inline.optString("data", "")
                if (b64.isNotEmpty()) {
                    val audio = decodeBase64(b64)
                    if (audio.isNotEmpty()) callbacks.onAudioOut(audio)
                }
            }
            val text = part.optString("text", "")
            if (text.isNotBlank()) callbacks.onTranscript(text)
        }
    }

    private fun rotateSocket(immediate: Boolean = true) {
        if (closed.get() || rotating) return
        rotating = true
        Log.i("HandsOff", "Rotating Gemini Live WebSocket (minimal=${useMinimalSetup.get()}, resume=${resumptionHandle != null})")
        val old = ws
        ws = null
        old?.close(1000, "resuming")
        if (immediate) {
            connect()
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        ready.set(false)
        runCatching { reconnectScheduler.shutdownNow() }
        ws?.close(1000, "session ended")
        ws = null
    }

    private fun decodeBase64(b64: String): ByteArray =
        try {
            Base64.decode(b64, Base64.DEFAULT)
        } catch (_: Throwable) {
            java.util.Base64.getDecoder().decode(b64)
        }
}
