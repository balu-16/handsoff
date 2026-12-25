// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.providers

import java.util.concurrent.ConcurrentHashMap

/**
 * Thread-safe per-model latency tracker (EWMA) and transient-failure circuit breaker.
 * Keeps sluggish or saturated free-tier models from stalling subsequent agent steps.
 */
class ModelLatencyTracker(
    private val nowProvider: () -> Long = System::currentTimeMillis,
) {
    private data class Stats(
        val ewmaMs: Long = -1L,
        val cooldownUntilMs: Long = 0L,
    )

    private val stats = ConcurrentHashMap<String, Stats>()

    fun recordSuccess(modelName: String, elapsedMs: Long) {
        val sample = elapsedMs.coerceAtLeast(1L)
        stats.compute(modelName) { _, prev ->
            val oldEwma = prev?.ewmaMs ?: -1L
            val nextEwma = if (oldEwma < 0L) sample else (oldEwma * 7L + sample * 3L) / 10L
            Stats(ewmaMs = nextEwma, cooldownUntilMs = 0L)
        }
    }

    fun recordTransientFailure(modelName: String, cooldownMs: Long = DEFAULT_COOLDOWN_MS) {
        val until = nowProvider() + cooldownMs.coerceAtLeast(1L)
        stats.compute(modelName) { _, prev ->
            Stats(ewmaMs = prev?.ewmaMs ?: -1L, cooldownUntilMs = until)
        }
    }

    fun isInCooldown(modelName: String): Boolean {
        val until = stats[modelName]?.cooldownUntilMs ?: return false
        return nowProvider() < until
    }

    fun ewmaMs(modelName: String): Long = stats[modelName]?.ewmaMs ?: -1L

    /**
     * Orders candidate models so healthy models run before cooled-down ones,
     * and promotes a faster available fallback if the primary EWMA exceeds [slowThresholdMs].
     */
    fun rankCandidates(
        names: List<String>,
        slowThresholdMs: Long = DEFAULT_SLOW_THRESHOLD_MS,
    ): List<String> {
        if (names.size <= 1) return names
        val available = mutableListOf<String>()
        val cooling = mutableListOf<String>()
        for (name in names) {
            if (isInCooldown(name)) cooling += name else available += name
        }
        if (available.size >= 2) {
            val headEwma = ewmaMs(available.first())
            if (headEwma >= slowThresholdMs) {
                val fasterIdx = available.drop(1).indices
                    .map { it + 1 }
                    .minByOrNull { idx ->
                        val e = ewmaMs(available[idx])
                        if (e < 0L) slowThresholdMs - 1L else e
                    }
                if (fasterIdx != null) {
                    val candidateEwma = ewmaMs(available[fasterIdx])
                    if (candidateEwma < 0L || candidateEwma < headEwma) {
                        val promoted = available.removeAt(fasterIdx)
                        available.add(0, promoted)
                    }
                }
            }
        }
        return available + cooling
    }

    companion object {
        const val DEFAULT_COOLDOWN_MS = 60_000L
        const val DEFAULT_SLOW_THRESHOLD_MS = 6_000L
    }
}
