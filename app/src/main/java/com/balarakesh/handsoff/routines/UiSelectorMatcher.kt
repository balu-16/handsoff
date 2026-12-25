// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.routines

import kotlin.math.hypot

/**
 * Pure-Kotlin 3-tier offline selector matcher inspired by Sugilite & AutoDroid.
 * Tier 1: Exact `resourceId` (tie-broken by className & label).
 * Tier 2: Weighted fuzzy match on text, contentDescription, ID suffix, className, parentHint.
 * Tier 3: Nearest interactive element within normalized 0..1000 Euclidean radius.
 */
object UiSelectorMatcher {
    private const val TIER2_MIN_SCORE = 55
    private const val TIER3_MAX_DISTANCE = 160.0

    data class UiNodeCandidate(
        val index: Int,
        val resourceId: String = "",
        val text: String = "",
        val contentDesc: String = "",
        val className: String = "",
        val parentHint: String = "",
        val normX: Int = -1,
        val normY: Int = -1,
        val clickable: Boolean = false,
        val editable: Boolean = false,
        val scrollable: Boolean = false,
    )

    enum class MatchTier {
        TIER1_EXACT_ID,
        TIER2_FUZZY_ATTR,
        TIER3_SPATIAL,
    }

    data class MatchCandidateResult(
        val candidate: UiNodeCandidate,
        val tier: MatchTier,
        val score: Int,
    )

    fun matchBest(
        selector: UiSelector,
        candidates: List<UiNodeCandidate>,
        requireEditable: Boolean = false,
        requireScrollable: Boolean = false,
    ): MatchCandidateResult? {
        if (candidates.isEmpty()) return null
        val filtered = candidates.filter { c ->
            when {
                requireEditable -> c.editable
                requireScrollable -> c.scrollable
                else -> true
            }
        }
        val pool = filtered.ifEmpty { candidates }

        // Tier 1: Exact resourceId match
        val targetId = selector.resourceId.trim()
        if (targetId.isNotEmpty()) {
            val idMatches = pool.filter { it.resourceId.equals(targetId, ignoreCase = true) }
            if (idMatches.isNotEmpty()) {
                val best = idMatches.maxByOrNull { c ->
                    var tie = 0
                    if (selector.className.isNotEmpty() && c.className.equals(selector.className, true)) tie += 20
                    if (selector.text.isNotEmpty() && c.text.equals(selector.text, true)) tie += 30
                    if (selector.contentDesc.isNotEmpty() && c.contentDesc.equals(selector.contentDesc, true)) tie += 25
                    if (c.clickable && !requireEditable && !requireScrollable) tie += 5
                    if (isClose(selector, c, 120.0)) tie += 10
                    tie
                }!!
                return MatchCandidateResult(best, MatchTier.TIER1_EXACT_ID, 100)
            }
        }

        // Tier 2: Weighted fuzzy multi-attribute match (survives ID renames & Compose UI)
        val bestFuzzy = pool
            .map { c -> c to computeFuzzyScore(selector, c, requireEditable, requireScrollable) }
            .maxByOrNull { it.second }
        if (bestFuzzy != null && bestFuzzy.second >= TIER2_MIN_SCORE) {
            return MatchCandidateResult(bestFuzzy.first, MatchTier.TIER2_FUZZY_ATTR, bestFuzzy.second)
        }

        // Tier 3: Spatial proximity fallback for interactive nodes
        if (selector.normX in 0..1000 && selector.normY in 0..1000) {
            val spatialPool = when {
                requireEditable -> pool.filter { it.editable }
                requireScrollable -> pool.filter { it.scrollable }
                else -> pool.filter { it.clickable }.ifEmpty { pool }
            }
            val nearest = spatialPool
                .filter { it.normX in 0..1000 && it.normY in 0..1000 }
                .map { c -> c to distance(selector, c) }
                .filter { it.second <= TIER3_MAX_DISTANCE }
                .minByOrNull { it.second }
            if (nearest != null) {
                val score = (40 - (nearest.second / 5.0).toInt()).coerceIn(10, 40)
                return MatchCandidateResult(nearest.first, MatchTier.TIER3_SPATIAL, score)
            }
        }

        return null
    }

    private fun computeFuzzyScore(
        selector: UiSelector,
        c: UiNodeCandidate,
        requireEditable: Boolean,
        requireScrollable: Boolean,
    ): Int {
        var score = 0
        val selText = normalize(selector.text)
        val candText = normalize(c.text)
        if (selText.isNotEmpty() && candText.isNotEmpty()) {
            when {
                selText == candText -> score += 55
                candText.contains(selText) || selText.contains(candText) -> score += 35
            }
        }

        val selDesc = normalize(selector.contentDesc)
        val candDesc = normalize(c.contentDesc)
        if (selDesc.isNotEmpty() && candDesc.isNotEmpty()) {
            when {
                selDesc == candDesc -> score += 50
                candDesc.contains(selDesc) || selDesc.contains(candDesc) -> score += 30
            }
        }

        val selSuffix = selector.resourceId.substringAfterLast('/').lowercase()
        val candSuffix = c.resourceId.substringAfterLast('/').lowercase()
        if (selSuffix.length >= 3 && candSuffix.length >= 3 &&
            (candSuffix == selSuffix || candSuffix.contains(selSuffix) || selSuffix.contains(candSuffix))
        ) {
            score += 30
        }

        if (selector.className.isNotEmpty() && c.className.equals(selector.className, true)) {
            score += 15
        }
        val selParent = normalize(selector.parentHint)
        val candParent = normalize(c.parentHint)
        if (selParent.length >= 2 && candParent.length >= 2 &&
            (candParent == selParent || candParent.contains(selParent) || selParent.contains(candParent))
        ) {
            score += 15
        }
        if (isClose(selector, c, 140.0)) {
            score += 10
        }
        if (!requireEditable && !requireScrollable && c.clickable) {
            score += 5
        }
        return score
    }

    private fun isClose(a: UiSelector, b: UiNodeCandidate, maxDist: Double): Boolean {
        if (a.normX !in 0..1000 || a.normY !in 0..1000 || b.normX !in 0..1000 || b.normY !in 0..1000) {
            return false
        }
        return distance(a, b) <= maxDist
    }

    private fun distance(a: UiSelector, b: UiNodeCandidate): Double =
        hypot((a.normX - b.normX).toDouble(), (a.normY - b.normY).toDouble())

    private fun normalize(raw: String): String =
        raw.trim().lowercase()
            .replace('أ', 'ا').replace('إ', 'ا').replace('آ', 'ا')
            .replace('ة', 'ه').replace('ى', 'ي')
            .replace(Regex("""\s+"""), " ")
}
