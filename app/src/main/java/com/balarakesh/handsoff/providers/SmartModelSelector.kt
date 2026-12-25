// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.providers

/** The jobs HandsOff assigns to models. */
enum class ModelRole { VISION, THINKING, LIVE }

/** Models picked automatically right after a key is pasted or OAuth sign-in completes. */
data class AutoSelection(
    val vision: String?,
    val thinking: String?,
    val live: String?,
    val fallbacks: List<String>,
) {
    val isEmpty: Boolean get() = vision == null && live == null
}

/**
 * Ranks a provider's live model catalog and picks a fast multimodal model for screen
 * control, a stronger reasoning model for recovery steps, and a Gemini Live model for
 * real-time voice. Heuristics are name based because provider catalogs do not expose
 * latency; they intentionally prefer free, fast, current-generation models.
 */
object SmartModelSelector {
    private const val EXCLUDED = Int.MIN_VALUE
    private const val MAX_FALLBACKS = 3

    private val NON_CHAT_TAGS = listOf(
        "embed", "tts", "audio", "live", "imagen", "image-generation", "image-preview", "image", "nano-banana",
        "veo", "lyria", "aqa", "guard", "whisper", "transcrib", "translate", "moderation", "robotics",
        "computer-use", "bisociative", "decision", "rerank", "diffusion", "deep-research", "antigravity-",
    )
    private val NON_AGENT_LIVE_TAGS = listOf(
        "embed", "tts", "imagen", "veo", "translate", "transcrib", "robotics", "streaming-preview", "duplex",
    )
    private val FAST_TAG_RE = Regex("(^|[-/_.:])(lite|mini|nano|small|scout|haiku|fast|instant|turbo)([-/_.:]|$)")
    private val SMALL_THINKING_RE = Regex("(^|[-/_.:])(mini|nano)([-/_.:]|$)")
    private val REASONING_TAGS = listOf("thinking", "reasoning", "-r1", "deepseek-r", "qwq")
    private val GEMINI_VERSION = Regex("(?:gemini|gemma)-(\\d+)(?:\\.(\\d+))?")
    private val PARAMS_B = Regex("(\\d+(?:\\.\\d+)?)b(?![a-z])")

    fun select(provider: ProviderType, catalog: ModelCatalog.CatalogResult): AutoSelection {
        val visionRanked = rank(catalog.visionModels, ModelRole.VISION, provider)
        val vision = visionRanked.firstOrNull()?.id
        val thinking = rank(catalog.visionModels, ModelRole.THINKING, provider)
            .firstOrNull { it.id != vision }?.id
        val live = if (provider == ProviderType.GEMINI) {
            rank(catalog.liveModels, ModelRole.LIVE, provider).firstOrNull()?.id
        } else {
            null
        }
        val fallbacks = visionRanked.drop(1).map { it.id }.take(MAX_FALLBACKS)
        return AutoSelection(vision, thinking, live, fallbacks)
    }

    fun rank(
        models: List<ModelCatalog.ModelItem>,
        role: ModelRole,
        provider: ProviderType,
    ): List<ModelCatalog.ModelItem> =
        models.map { it to score(it.id, it.free, role, provider) }
            .filter { it.second != EXCLUDED }
            .sortedWith(compareByDescending<Pair<ModelCatalog.ModelItem, Int>> { it.second }.thenByDescending { it.first.id })
            .map { it.first }

    internal fun score(id: String, free: Boolean, role: ModelRole, provider: ProviderType): Int {
        val l = id.lowercase()
        if (role == ModelRole.LIVE) {
            if (NON_AGENT_LIVE_TAGS.any { it in l }) return EXCLUDED
            var s = versionScore(l)
            if ("native-audio" in l) s += 20
            if ("extended-thinking" in l) s -= 8
            if ("flash" in l) s += 10
            if ("live" in l) s += 5
            if ("preview" in l) s -= 5
            if ("exp" in l) s -= 10
            return s
        }
        if (NON_CHAT_TAGS.any { it in l }) return EXCLUDED

        var s = versionScore(l)
        val isFlashLite = "flash-lite" in l || "flash-8b" in l
        val isFlash = "flash" in l && !isFlashLite
        val isPro = Regex("(^|[-/_.])pro([-/_.]|$)").containsMatchIn(l)
        val reasoning = REASONING_TAGS.any { it in l }
        val params = PARAMS_B.find(l)?.groupValues?.get(1)?.toDoubleOrNull()

        when (role) {
            ModelRole.VISION -> {
                if (isFlashLite) s += 60
                if (isFlash) s += 50
                if (!isFlashLite && FAST_TAG_RE.containsMatchIn(l)) s += 25
                if ("llama-4-scout" in l) s += 15
                if ("gemma-4" in l) s += 10
                if (isPro) s -= 20
                if (reasoning) s -= 25
                if (params != null) s += if (params in 4.0..40.0) 10 else if (params > 70 && !isFlash) -12 else 0
                if (l == "openrouter/free") s -= 20
            }
            ModelRole.THINKING -> {
                if (isPro) s += 40
                if (reasoning) s += 35
                if (isFlash) s += 25
                if (isFlashLite) s += 5
                if (SMALL_THINKING_RE.containsMatchIn(l)) s -= 10
                if (params != null) s += (minOf(params, 200.0) / 20.0).toInt()
                if (l == "openrouter/free") s -= 30
            }
            ModelRole.LIVE -> Unit
        }
        if ("preview" in l) s -= 6
        if (Regex("(^|[-/_.])exp").containsMatchIn(l)) s -= 12
        if (l.endsWith("-latest")) s += 4
        if (provider == ProviderType.OPENROUTER && free) s += 40
        return s
    }

    /** Newer Gemini/Gemma generations score higher (e.g. 3.5 -> 105, 2.5 -> 75). */
    private fun versionScore(lowerId: String): Int {
        val m = GEMINI_VERSION.find(lowerId) ?: return 0
        val major = m.groupValues[1].toIntOrNull() ?: return 0
        val minor = m.groupValues[2].toIntOrNull() ?: 0
        return (major * 10 + minor.coerceAtMost(9)) * 3
    }
}
