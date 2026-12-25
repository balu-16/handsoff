// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.providers

import com.balarakesh.handsoff.agent.AgentPlan
import kotlinx.coroutines.CancellationException
import org.json.JSONException
import java.io.IOException
import java.net.SocketTimeoutException

/**
 * Tries the primary model first and transparently fails over to the next ranked model
 * when a free tier is temporarily saturated (HTTP 429/5xx), times out, or returns an
 * empty/unparseable reply. Non-transient errors (bad key, 400, 404) surface immediately.
 */
class ResilientVisionProvider(
    private val chain: List<VisionProvider>,
    private val latencyTracker: ModelLatencyTracker = ModelLatencyTracker(),
    private val onLatencySample: (Long) -> Unit = {},
    private val onFallback: (from: String, to: String, reason: String) -> Unit = { _, _, _ -> },
) : VisionProvider {
    init {
        require(chain.isNotEmpty()) { "At least one provider is required" }
    }

    override val name: String get() = chain.first().name

    val size: Int get() = chain.size

    @Volatile private var lastPromotedNotice: String = ""

    override suspend fun planStep(systemPrompt: String, userPrompt: String, screenshotJpeg: ByteArray?): AgentPlan {
        val byName = chain.associateBy { it.name }
        val orderedNames = latencyTracker.rankCandidates(chain.map { it.name })
        val ordered = orderedNames.mapNotNull { byName[it] }.ifEmpty { chain }

        val primaryName = chain.first().name
        val headName = ordered.first().name
        if (headName != primaryName && !latencyTracker.isInCooldown(primaryName) && lastPromotedNotice != headName) {
            lastPromotedNotice = headName
            onFallback(primaryName, headName, "slow primary")
        }

        var last: Exception? = null
        for ((index, provider) in ordered.withIndex()) {
            val start = System.currentTimeMillis()
            try {
                val plan = provider.planStep(systemPrompt, userPrompt, screenshotJpeg)
                val elapsed = (System.currentTimeMillis() - start).coerceAtLeast(1L)
                latencyTracker.recordSuccess(provider.name, elapsed)
                onLatencySample(elapsed)
                return plan
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                last = e
                if (!isTransient(e)) throw e
                latencyTracker.recordTransientFailure(provider.name)
                if (index == ordered.lastIndex) throw e
                onFallback(provider.name, ordered[index + 1].name, e.message.orEmpty().take(80))
            }
        }
        throw last ?: IOException("No provider available")
    }

    override suspend fun generateText(
        systemPrompt: String,
        userPrompt: String,
        screenshotJpeg: ByteArray?,
        maxOutputTokens: Int,
    ): String {
        val byName = chain.associateBy { it.name }
        val orderedNames = latencyTracker.rankCandidates(chain.map { it.name })
        val ordered = orderedNames.mapNotNull { byName[it] }.ifEmpty { chain }

        val primaryName = chain.first().name
        val headName = ordered.first().name
        if (headName != primaryName && !latencyTracker.isInCooldown(primaryName) && lastPromotedNotice != headName) {
            lastPromotedNotice = headName
            onFallback(primaryName, headName, "slow primary")
        }

        var last: Exception? = null
        for ((index, provider) in ordered.withIndex()) {
            val start = System.currentTimeMillis()
            try {
                val reply = provider.generateText(systemPrompt, userPrompt, screenshotJpeg, maxOutputTokens)
                val elapsed = (System.currentTimeMillis() - start).coerceAtLeast(1L)
                latencyTracker.recordSuccess(provider.name, elapsed)
                onLatencySample(elapsed)
                return reply
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                last = e
                if (!isTransient(e)) throw e
                latencyTracker.recordTransientFailure(provider.name)
                if (index == ordered.lastIndex) throw e
                onFallback(provider.name, ordered[index + 1].name, e.message.orEmpty().take(80))
            }
        }
        throw last ?: IOException("No provider available")
    }

    override suspend fun testConnection(): Result<String> {
        var firstError: Throwable? = null
        for ((index, provider) in chain.withIndex()) {
            val result = provider.testConnection()
            if (result.isSuccess) {
                return if (index == 0) {
                    result
                } else {
                    Result.success("${result.getOrThrow()} · primary busy, fallback works")
                }
            }
            val err = result.exceptionOrNull()
            if (firstError == null) firstError = err
            if (err == null || !isTransient(err)) break
        }
        return Result.failure(firstError ?: IOException("Connection failed"))
    }

    companion object {
        private val TRANSIENT_HTTP = Regex("HTTP (408|429|500|502|503|504|529)")

        fun isTransient(e: Throwable): Boolean {
            if (e is SocketTimeoutException || e is JSONException) return true
            val msg = e.message.orEmpty()
            return TRANSIENT_HTTP.containsMatchIn(msg) ||
                "empty text" in msg ||
                "no candidates" in msg ||
                "no choices" in msg ||
                "did not return a JSON" in msg ||
                "UNAVAILABLE" in msg ||
                "RESOURCE_EXHAUSTED" in msg
        }
    }
}
