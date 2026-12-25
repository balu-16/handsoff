// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.providers

import android.util.Base64
import com.balarakesh.handsoff.agent.ActionParser
import com.balarakesh.handsoff.agent.AgentPlan
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

interface VisionProvider {
    val name: String
    suspend fun planStep(systemPrompt: String, userPrompt: String, screenshotJpeg: ByteArray?): AgentPlan
    suspend fun generateText(
        systemPrompt: String,
        userPrompt: String,
        screenshotJpeg: ByteArray? = null,
        maxOutputTokens: Int = 1024,
    ): String
    suspend fun testConnection(): Result<String>
}

object VisionProviderFactory {
    private val sharedPool = ConnectionPool(5, 5, TimeUnit.MINUTES)

    private val fastClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(sharedPool)
            .connectTimeout(8, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .readTimeout(18, TimeUnit.SECONDS)
            .build()
    }

    private val slowOrThinkingClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(sharedPool)
            .connectTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .readTimeout(28, TimeUnit.SECONDS)
            .build()
    }

    private val probeClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(sharedPool)
            .connectTimeout(6, TimeUnit.SECONDS)
            .writeTimeout(6, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .build()
    }

    fun create(
        config: ProviderConfig,
        client: OkHttpClient = defaultHttpClient(),
        mediaResolution: String? = "MEDIA_RESOLUTION_LOW",
    ): VisionProvider {
        val baseUrl = ProviderConfig.validateBaseUrl(config.baseUrl)
        return when (config.providerType) {
            ProviderType.GEMINI -> GeminiVisionProvider(
                model = config.visionModel,
                apiKey = config.effectiveVisionKey(),
                baseUrl = baseUrl,
                client = client,
                mediaResolution = mediaResolution,
            )
            else -> OpenAICompatibleVisionProvider(
                vendorName = config.providerType.id,
                model = config.visionModel,
                apiKey = config.effectiveVisionKey(),
                baseUrl = baseUrl,
                client = client,
            )
        }
    }

    /** Primary model plus automatic fallbacks with latency tracking & circuit breaker. */
    fun createResilient(
        config: ProviderConfig,
        client: OkHttpClient = if (config.speedProfile == SpeedProfile.DATA_SAVER) slowOrThinkingHttpClient() else fastHttpClient(),
        latencyTracker: ModelLatencyTracker = ModelLatencyTracker(),
        onLatencySample: (Long) -> Unit = {},
        onFallback: (from: String, to: String, reason: String) -> Unit = { _, _, _ -> },
    ): ResilientVisionProvider {
        val mediaRes = if (config.speedProfile == SpeedProfile.AUTO) "MEDIA_RESOLUTION_MEDIUM" else "MEDIA_RESOLUTION_LOW"
        val chain = config.visionModelChain().map { model ->
            create(config.copy(visionModel = model), client, mediaResolution = mediaRes)
        }
        return ResilientVisionProvider(
            chain = chain.ifEmpty { listOf(create(config, client, mediaResolution = mediaRes)) },
            onFallback = onFallback,
            latencyTracker = latencyTracker,
            onLatencySample = onLatencySample,
        )
    }

    /** Stronger reasoning model used to recover after repeated failed steps, or null when not configured. */
    fun createThinking(
        config: ProviderConfig,
        client: OkHttpClient = slowOrThinkingHttpClient(),
    ): VisionProvider? {
        val model = config.thinkingModel.trim()
        if (model.isEmpty() || model == config.visionModel.trim()) return null
        return ResilientVisionProvider(
            listOf(
                create(config.copy(visionModel = model), client, mediaResolution = "MEDIA_RESOLUTION_MEDIUM"),
                create(config, client, mediaResolution = "MEDIA_RESOLUTION_MEDIUM"),
            ),
        )
    }

    /** Probes up to [maxCandidates] models from the configured chain and returns working ones sorted fastest first. */
    suspend fun benchmarkFastest(
        config: ProviderConfig,
        maxCandidates: Int = 3,
        client: OkHttpClient = probeClient,
    ): List<Pair<String, Long>> {
        val candidates = config.visionModelChain().take(maxCandidates.coerceAtLeast(1))
        val results = mutableListOf<Pair<String, Long>>()
        for (model in candidates) {
            val provider = create(config.copy(visionModel = model), client)
            val start = System.currentTimeMillis()
            if (provider.testConnection().isSuccess) {
                val elapsed = (System.currentTimeMillis() - start).coerceAtLeast(1L)
                results += model to elapsed
            }
        }
        return results.sortedBy { it.second }
    }

    fun fastHttpClient(): OkHttpClient = fastClient

    fun slowOrThinkingHttpClient(): OkHttpClient = slowOrThinkingClient

    fun defaultHttpClient(): OkHttpClient = fastClient
}

private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

/**
 * Direct Google Gemini REST adapter (`generateContent`).
 * Works with Google AI Studio Free Tier keys with zero SDK bloat.
 */
class GeminiVisionProvider(
    private val model: String,
    private val apiKey: String,
    private val baseUrl: String,
    private val client: OkHttpClient = VisionProviderFactory.defaultHttpClient(),
    private val mediaResolution: String? = "MEDIA_RESOLUTION_LOW",
) : VisionProvider {
    override val name: String = "gemini:$model"

    override suspend fun planStep(
        systemPrompt: String,
        userPrompt: String,
        screenshotJpeg: ByteArray?,
    ): AgentPlan = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) throw IOException("Missing Gemini API key")
        val cleanModel = model.removePrefix("models/")
        val url = "$baseUrl/models/$cleanModel:generateContent"

        val hasImage = screenshotJpeg != null && screenshotJpeg.isNotEmpty()
        val parts = JSONArray()
        if (hasImage) {
            parts.put(
                JSONObject().put(
                    "inline_data",
                    JSONObject()
                        .put("mime_type", "image/jpeg")
                        .put("data", encodeBase64(screenshotJpeg)),
                ),
            )
        }
        parts.put(JSONObject().put("text", userPrompt))

        val thinking = defaultThinking(cleanModel)
        val genConfig = JSONObject()
            .put("temperature", 0.15)
            .put("maxOutputTokens", outputBudget(768, thinking))
            .put("responseMimeType", "application/json")
        if (thinking != null) genConfig.put("thinkingConfig", thinking)
        if (hasImage && !mediaResolution.isNullOrBlank()) {
            genConfig.put("mediaResolution", mediaResolution)
        }

        val payload = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))))
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            .put("generationConfig", genConfig)

        val text = executeGenerate(url, payload)
        ActionParser.parsePlanJson(text)
    }

    override suspend fun generateText(
        systemPrompt: String,
        userPrompt: String,
        screenshotJpeg: ByteArray?,
        maxOutputTokens: Int,
    ): String = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) throw IOException("Missing Gemini API key")
        val cleanModel = model.removePrefix("models/")
        val url = "$baseUrl/models/$cleanModel:generateContent"

        val hasImage = screenshotJpeg != null && screenshotJpeg.isNotEmpty()
        val parts = JSONArray()
        if (hasImage) {
            parts.put(
                JSONObject().put(
                    "inline_data",
                    JSONObject()
                        .put("mime_type", "image/jpeg")
                        .put("data", encodeBase64(screenshotJpeg)),
                ),
            )
        }
        parts.put(JSONObject().put("text", userPrompt))

        val thinking = defaultThinking(cleanModel)
        val genConfig = JSONObject()
            .put("temperature", 0.25)
            .put("maxOutputTokens", outputBudget(maxOutputTokens, thinking))
        if (thinking != null) genConfig.put("thinkingConfig", thinking)
        if (hasImage && !mediaResolution.isNullOrBlank()) {
            genConfig.put("mediaResolution", mediaResolution)
        }

        val payload = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))))
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            .put("generationConfig", genConfig)

        executeGenerate(url, payload).trim()
    }

    override suspend fun testConnection(): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            if (apiKey.isBlank()) throw IOException("Gemini API key is empty")
            val cleanModel = model.removePrefix("models/")
            val thinking = defaultThinking(cleanModel)
            val genConfig = JSONObject().put("maxOutputTokens", outputBudget(64, thinking))
            if (thinking != null) genConfig.put("thinkingConfig", thinking)
            val payload = JSONObject()
                .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", "Reply with OK")))))
                .put("generationConfig", genConfig)
            val reply = executeGenerate("$baseUrl/models/$cleanModel:generateContent", payload).trim()
            "Connected ($cleanModel): ${reply.take(40)}"
        }
    }

    private fun executeGenerate(url: String, payload: JSONObject): String {
        val first = postOnce(url, payload)
        val genConfig = payload.optJSONObject("generationConfig")
        if (first.first == 400 && genConfig != null && (genConfig.has("thinkingConfig") || genConfig.has("mediaResolution"))) {
            // Retry once without optional tuning fields if a specific model rejects them.
            genConfig.remove("thinkingConfig")
            genConfig.remove("mediaResolution")
            val retry = postOnce(url, payload)
            if (retry.first !in 200..299) {
                throw IOException("Gemini HTTP ${retry.first}: ${sanitizeError(retry.second, apiKey)}")
            }
            return extractGeminiText(JSONObject(retry.second))
        }
        if (first.first !in 200..299) {
            throw IOException("Gemini HTTP ${first.first}: ${sanitizeError(first.second, apiKey)}")
        }
        return extractGeminiText(JSONObject(first.second))
    }

    private fun postOnce(url: String, payload: JSONObject): Pair<Int, String> {
        val req = Request.Builder()
            .url(url)
            .header("x-goog-api-key", apiKey)
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()
        client.newCall(req).execute().use { resp ->
            return resp.code to resp.body?.string().orEmpty()
        }
    }

    companion object {
        private const val THINKING_HEADROOM = 2048
        private const val MAX_OUTPUT_CAP = 32768
        private val VERSION_RE = Regex("gemini-(\\d+)(?:\\.(\\d+))?")

        /**
         * Lowest-latency thinking setting per Gemini generation so thinking models
         * (e.g. gemini-4-hydrogen, gemini-3.8-flash) answer fast without starving
         * maxOutputTokens.
         */
        fun defaultThinking(model: String): JSONObject? {
            val lower = model.lowercase()
            val m = VERSION_RE.find(lower)
            val major = m?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 2
            val minor = m?.groupValues?.getOrNull(2)?.toIntOrNull() ?: 0
            if (major >= 4) {
                if (listOf("live", "image", "tts", "embedding", "decision").any { it in lower }) return null
                return JSONObject().put("thinkingLevel", "low")
            }
            if ("flash" !in lower) return null
            if (major < 3) return JSONObject().put("thinkingBudget", 0)
            if (major == 3 && minor >= 8) return JSONObject().put("thinkingLevel", "low")
            return JSONObject().put("thinkingLevel", "minimal")
        }

        /** Adds token headroom when thinking is active so thought tokens never consume all output tokens. */
        fun outputBudget(visibleTokens: Int, thinking: JSONObject?): Int {
            if (thinking != null && (thinking.optInt("thinkingBudget", -1) == 0 || thinking.optString("thinkingLevel") == "minimal")) {
                return visibleTokens
            }
            return maxOf(visibleTokens, minOf(visibleTokens + THINKING_HEADROOM, MAX_OUTPUT_CAP))
        }

        fun extractGeminiText(root: JSONObject): String {
            val candidates = root.optJSONArray("candidates") ?: throw IOException("Gemini returned no candidates")
            val out = StringBuilder()
            for (i in 0 until candidates.length()) {
                val parts = candidates.optJSONObject(i)?.optJSONObject("content")?.optJSONArray("parts") ?: continue
                for (j in 0 until parts.length()) {
                    val part = parts.optJSONObject(j) ?: continue
                    if (part.optBoolean("thought", false)) continue
                    val t = part.optString("text", "")
                    if (t.isNotEmpty()) out.append(t)
                }
            }
            if (out.isEmpty()) throw IOException("Gemini returned empty text")
            return out.toString()
        }
    }
}

/**
 * OpenAI-compatible Vision adapter for OpenRouter (:free models), Groq,
 * Ollama, LM Studio, vLLM, or any self-hosted `/chat/completions` server.
 */
class OpenAICompatibleVisionProvider(
    private val vendorName: String,
    private val model: String,
    private val apiKey: String,
    private val baseUrl: String,
    private val client: OkHttpClient = VisionProviderFactory.defaultHttpClient(),
) : VisionProvider {
    override val name: String = "$vendorName:$model"

    override suspend fun planStep(
        systemPrompt: String,
        userPrompt: String,
        screenshotJpeg: ByteArray?,
    ): AgentPlan = withContext(Dispatchers.IO) {
        val content = JSONArray()
        if (screenshotJpeg != null && screenshotJpeg.isNotEmpty()) {
            content.put(
                JSONObject()
                    .put("type", "image_url")
                    .put("image_url", JSONObject().put("url", "data:image/jpeg;base64,${encodeBase64(screenshotJpeg)}")),
            )
        }
        content.put(JSONObject().put("type", "text").put("text", userPrompt))

        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", systemPrompt))
            .put(JSONObject().put("role", "user").put("content", content))

        val payload = JSONObject()
            .put("model", model)
            .put("messages", messages)
            .put("temperature", 0.15)
            .put("max_tokens", 768)

        val builder = Request.Builder()
            .url("$baseUrl/chat/completions")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
        if (apiKey.isNotBlank()) {
            builder.header("Authorization", "Bearer $apiKey")
        }
        if (vendorName == ProviderType.OPENROUTER.id) {
            // HandsOff: upstream HTTP-Referer header removed (X-Title already identifies the app).
            builder.header("X-Title", "HandsOff Android")
        }

        client.newCall(builder.build()).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("$vendorName HTTP ${resp.code}: ${sanitizeError(body, apiKey)}")
            }
            val text = extractChatText(JSONObject(body))
            ActionParser.parsePlanJson(text)
        }
    }

    override suspend fun generateText(
        systemPrompt: String,
        userPrompt: String,
        screenshotJpeg: ByteArray?,
        maxOutputTokens: Int,
    ): String = withContext(Dispatchers.IO) {
        val content = JSONArray()
        if (screenshotJpeg != null && screenshotJpeg.isNotEmpty()) {
            content.put(
                JSONObject()
                    .put("type", "image_url")
                    .put("image_url", JSONObject().put("url", "data:image/jpeg;base64,${encodeBase64(screenshotJpeg)}")),
            )
        }
        content.put(JSONObject().put("type", "text").put("text", userPrompt))

        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", systemPrompt))
            .put(JSONObject().put("role", "user").put("content", content))

        val payload = JSONObject()
            .put("model", model)
            .put("messages", messages)
            .put("temperature", 0.25)
            .put("max_tokens", maxOutputTokens)

        val builder = Request.Builder()
            .url("$baseUrl/chat/completions")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
        if (apiKey.isNotBlank()) {
            builder.header("Authorization", "Bearer $apiKey")
        }
        if (vendorName == ProviderType.OPENROUTER.id) {
            // HandsOff: upstream HTTP-Referer header removed (X-Title already identifies the app).
            builder.header("X-Title", "HandsOff Android")
        }

        client.newCall(builder.build()).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("$vendorName HTTP ${resp.code}: ${sanitizeError(body, apiKey)}")
            }
            extractChatText(JSONObject(body)).trim()
        }
    }

    override suspend fun testConnection(): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val payload = JSONObject()
                .put("model", model)
                .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "Reply with OK")))
                .put("max_tokens", 256)
            val builder = Request.Builder()
                .url("$baseUrl/chat/completions")
                .post(payload.toString().toRequestBody(JSON_MEDIA))
            if (apiKey.isNotBlank()) builder.header("Authorization", "Bearer $apiKey")
            client.newCall(builder.build()).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}: ${sanitizeError(body, apiKey)}")
                val reply = extractChatText(JSONObject(body)).trim()
                "Connected ($model): ${reply.take(40)}"
            }
        }
    }

    companion object {
        fun extractChatText(root: JSONObject): String {
            val choices = root.optJSONArray("choices") ?: throw IOException("Provider returned no choices")
            val msg = choices.optJSONObject(0)?.optJSONObject("message") ?: throw IOException("Missing message in reply")
            val content = msg.opt("content")
            val text = when (content) {
                is String -> content
                is JSONArray -> buildString {
                    for (i in 0 until content.length()) {
                        val item = content.optJSONObject(i) ?: continue
                        append(item.optString("text", ""))
                    }
                }
                else -> ""
            }
            if (text.isBlank()) throw IOException("Provider returned empty text")
            return text
        }
    }
}

internal fun encodeBase64(bytes: ByteArray): String =
    try {
        Base64.encodeToString(bytes, Base64.NO_WRAP)
    } catch (_: Throwable) {
        // Fallback for JVM unit tests where android.util.Base64 is stubbed.
        java.util.Base64.getEncoder().encodeToString(bytes)
    }

internal fun sanitizeError(body: String, secret: String): String {
    val scrubbed = if (secret.isNotBlank()) body.replace(secret, "[REDACTED]") else body
    return scrubbed.replace(Regex("\\s+"), " ").trim().take(200)
}
