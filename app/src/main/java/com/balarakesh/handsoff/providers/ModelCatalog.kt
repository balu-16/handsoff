// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.providers

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException

/**
 * Fetches live model catalogs directly from each provider's `/models` endpoint
 * so users always see currently active models (including `:free` OpenRouter vision
 * models and active Gemini Vision / Live models) without hardcoded stale IDs.
 */
object ModelCatalog {
    data class CatalogResult(
        val visionModels: List<ModelItem>,
        val liveModels: List<ModelItem> = emptyList(),
    )

    data class ModelItem(
        val id: String,
        val displayLabel: String = id,
        val free: Boolean = false,
    ) {
        override fun toString(): String = displayLabel
    }

    suspend fun fetch(
        config: ProviderConfig,
        client: OkHttpClient = VisionProviderFactory.defaultHttpClient(),
    ): Result<CatalogResult> = withContext(Dispatchers.IO) {
        runCatching {
            val baseUrl = ProviderConfig.validateBaseUrl(config.baseUrl)
            val key = config.effectiveVisionKey()
            when (config.providerType) {
                ProviderType.GEMINI -> fetchGemini(baseUrl, key, client)
                ProviderType.OPENROUTER -> fetchOpenRouter(baseUrl, key, client)
                else -> fetchOpenAiCompatible(baseUrl, key, client)
            }
        }
    }

    private fun fetchGemini(baseUrl: String, apiKey: String, client: OkHttpClient): CatalogResult {
        if (apiKey.isBlank()) throw IOException("Enter your Gemini API key first to fetch models")
        val req = Request.Builder()
            .url("$baseUrl/models?pageSize=200")
            .header("x-goog-api-key", apiKey)
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("Gemini models HTTP ${resp.code}: ${sanitizeError(body, apiKey)}")
            }
            return parseGeminiModels(JSONObject(body))
        }
    }

    private fun fetchOpenRouter(baseUrl: String, apiKey: String, client: OkHttpClient): CatalogResult {
        val builder = Request.Builder().url("$baseUrl/models").get()
        if (apiKey.isNotBlank()) builder.header("Authorization", "Bearer $apiKey")
        client.newCall(builder.build()).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("OpenRouter models HTTP ${resp.code}: ${sanitizeError(body, apiKey)}")
            }
            return parseOpenRouterModels(JSONObject(body))
        }
    }

    private fun fetchOpenAiCompatible(baseUrl: String, apiKey: String, client: OkHttpClient): CatalogResult {
        val builder = Request.Builder().url("$baseUrl/models").get()
        if (apiKey.isNotBlank()) builder.header("Authorization", "Bearer $apiKey")
        client.newCall(builder.build()).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("Models HTTP ${resp.code}: ${sanitizeError(body, apiKey)}")
            }
            return parseOpenAiCompatibleModels(JSONObject(body))
        }
    }

    internal fun parseGeminiModels(root: JSONObject): CatalogResult {
        val arr = root.optJSONArray("models") ?: return CatalogResult(emptyList(), emptyList())
        val vision = mutableListOf<ModelItem>()
        val live = mutableListOf<ModelItem>()
        val excludedTags = listOf(
            "embedding", "aqa", "imagen", "veo", "tts", "lyria", "bisociative",
            "nano-banana", "-image", "transcrib", "translate", "robotics", "deep-research", "antigravity-",
        )
        val excludedLiveTags = listOf("translate", "transcrib", "robotics", "streaming-preview", "duplex")

        for (i in 0 until arr.length()) {
            val m = arr.optJSONObject(i) ?: continue
            val rawName = m.optString("name", "").removePrefix("models/").trim()
            if (rawName.isBlank()) continue
            val lower = rawName.lowercase()
            if (excludedTags.any { it in lower }) continue

            val methodsArr = m.optJSONArray("supportedGenerationMethods")
            val methods = mutableSetOf<String>()
            if (methodsArr != null) {
                for (j in 0 until methodsArr.length()) {
                    methods += methodsArr.optString(j, "")
                }
            }

            val display = m.optString("displayName", "").trim()
            val label = if (display.isNotEmpty() && !display.equals(rawName, ignoreCase = true)) {
                "$rawName — $display"
            } else {
                rawName
            }

            val isLive = "bidiGenerateContent" in methods || ("live" in lower && "generateContent" !in methods)
            if (isLive && excludedLiveTags.none { it in lower }) {
                live += ModelItem(rawName, label)
            }
            if ("generateContent" in methods && !lower.contains("decision") && "live" !in lower) {
                vision += ModelItem(rawName, label)
            }
        }
        return CatalogResult(
            visionModels = SmartModelSelector.rank(vision, ModelRole.VISION, ProviderType.GEMINI),
            liveModels = SmartModelSelector.rank(live, ModelRole.LIVE, ProviderType.GEMINI),
        )
    }

    internal fun parseOpenRouterModels(root: JSONObject): CatalogResult {
        val arr = root.optJSONArray("data") ?: return CatalogResult(emptyList())
        val freeVision = mutableListOf<ModelItem>()
        val paidVision = mutableListOf<ModelItem>()

        for (i in 0 until arr.length()) {
            val m = arr.optJSONObject(i) ?: continue
            val id = m.optString("id", "").trim()
            if (id.isBlank()) continue
            val mods = m.optJSONObject("architecture")?.optJSONArray("input_modalities")
            var hasImage = id == "openrouter/free"
            if (mods != null) {
                for (j in 0 until mods.length()) {
                    if (mods.optString(j) == "image") {
                        hasImage = true
                        break
                    }
                }
            }
            if (!hasImage) continue
            val pricing = m.optJSONObject("pricing")
            val isFree = id.endsWith(":free") ||
                id == "openrouter/free" ||
                (pricing?.optString("prompt") == "0" && pricing.optString("completion") == "0")
            if (isFree) {
                freeVision += ModelItem(id, "[FREE] $id", free = true)
            } else {
                paidVision += ModelItem(id, id)
            }
        }
        return CatalogResult(
            visionModels = freeVision.sortedBy { it.id } + paidVision.sortedBy { it.id },
        )
    }

    internal fun parseOpenAiCompatibleModels(root: JSONObject): CatalogResult {
        val items = mutableListOf<ModelItem>()
        val data = root.optJSONArray("data")
        if (data != null) {
            for (i in 0 until data.length()) {
                val id = data.optJSONObject(i)?.optString("id", "")?.trim().orEmpty()
                if (id.isNotBlank()) items += ModelItem(id)
            }
        }
        val ollamaModels = root.optJSONArray("models")
        if (ollamaModels != null && items.isEmpty()) {
            for (i in 0 until ollamaModels.length()) {
                val name = ollamaModels.optJSONObject(i)?.optString("name", "")?.trim().orEmpty()
                if (name.isNotBlank()) items += ModelItem(name)
            }
        }
        return CatalogResult(visionModels = items.sortedBy { it.id })
    }
}
