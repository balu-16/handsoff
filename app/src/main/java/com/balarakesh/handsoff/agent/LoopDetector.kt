// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.agent

import com.balarakesh.handsoff.accessibility.UiElement

/**
 * Lightweight on-device loop & stalled-screen detector.
 * Computes a deterministic screen fingerprint before/after actions and alerts the model
 * when a scroll or tap stops making progress so it changes strategy immediately.
 */
class LoopDetector {
    data class Observation(
        val screenChanged: Boolean,
        val unchangedStreak: Int,
        val repeatedActionStreak: Int,
        val warning: String? = null,
    )

    private var lastFingerprint: String? = null
    private var lastActionSignature: String? = null
    private var unchangedStreak = 0
    private var repeatedActionStreak = 0

    fun reset() {
        lastFingerprint = null
        lastActionSignature = null
        unchangedStreak = 0
        repeatedActionStreak = 0
    }

    fun observe(
        actionSignature: String,
        activeApp: String,
        elements: List<UiElement>,
    ): Observation {
        val fp = fingerprint(activeApp, elements)
        val changed = lastFingerprint == null || fp != lastFingerprint
        lastFingerprint = fp

        if (changed) {
            unchangedStreak = 0
        } else {
            unchangedStreak++
        }

        val normalizedAction = actionSignature.trim().lowercase()
        if (normalizedAction == lastActionSignature && normalizedAction.isNotEmpty()) {
            repeatedActionStreak++
        } else {
            lastActionSignature = normalizedAction
            repeatedActionStreak = 1
        }

        val warning = when {
            unchangedStreak >= 2 ->
                "Screen did not change for $unchangedStreak consecutive actions. STOP repeating this gesture — use open_app, find_and_tap, in-app Search, or press_back instead."
            repeatedActionStreak >= 3 ->
                "Repeated '$normalizedAction' $repeatedActionStreak times in a row. Switch strategy (e.g., open_app, in-app Search, or ask the user)."
            else -> null
        }

        return Observation(
            screenChanged = changed,
            unchangedStreak = unchangedStreak,
            repeatedActionStreak = repeatedActionStreak,
            warning = warning,
        )
    }

    companion object {
        fun fingerprint(activeApp: String, elements: List<UiElement>): String {
            val top = elements.take(18).joinToString("|") { el ->
                "${el.role}:${el.label.take(24)}:${el.centerX / 20},${el.centerY / 20}"
            }
            return "$activeApp#$top"
        }
    }
}
