// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.agent

/**
 * Coordinates instant local execution from Gemini Live `inputTranscription` chunks.
 * Buffers incremental or cumulative user speech transcripts, executes only safe,
 * unambiguous single-step commands via [InstantCommands], and deduplicates repeated
 * triggers inside [COOLDOWN_MS].
 */
class LiveTranscriptFastPath(
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    companion object {
        const val COOLDOWN_MS = 3_500L
        const val DEBOUNCE_MS = 260L

        internal fun canonicalKey(action: AgentAction): String? = when (action) {
            is AgentAction.OpenApp -> {
                val fast = AppLauncher.resolveFastPackages(action.query)
                if (fast.isNotEmpty()) {
                    "open_pkg:${fast.first()}"
                } else {
                    val norm = AppLauncher.normalizeForDedup(action.query)
                    if (norm.isEmpty()) null else "open_app:$norm"
                }
            }
            is AgentAction.OpenSettings -> "open_settings:${AppLauncher.resolveSettingsAction(action.section)}"
            is AgentAction.DeviceShortcut -> {
                val kind = action.kind.trim().lowercase()
                if (kind in setOf("set_timer", "set_alarm", "media_control")) {
                    "shortcut:$kind:${action.value.trim().lowercase()}"
                } else {
                    null
                }
            }
            is AgentAction.PressKey -> {
                val key = action.key.trim().lowercase()
                if (key in setOf("back", "home", "app_drawer")) "key:$key" else null
            }
            is AgentAction.Swipe -> {
                val dir = when {
                    action.toY < action.fromY -> "down"
                    action.toY > action.fromY -> "up"
                    action.toX < action.fromX -> "left"
                    else -> "right"
                }
                "swipe:$dir:${action.count}"
            }
            is AgentAction.SearchInApp -> "search_app:${AppLauncher.normalizeForDedup(action.app)}:${AppLauncher.normalizeForDedup(action.query)}"
            is AgentAction.WebSearch -> "web_search:${AppLauncher.normalizeForDedup(action.query)}"
            else -> null
        }

        private fun isAllowed(action: AgentAction, isFinal: Boolean): Boolean = when (action) {
            is AgentAction.OpenApp,
            is AgentAction.OpenSettings,
            is AgentAction.PressKey,
            -> true
            is AgentAction.DeviceShortcut -> action.kind.trim().lowercase() in setOf("set_timer", "set_alarm", "media_control")
            // Defer swipes/scrolls and open-ended queries until final so "اسكرول..." never fires 1 before "5 مرات".
            is AgentAction.Swipe,
            is AgentAction.SearchInApp,
            is AgentAction.WebSearch,
            -> isFinal
            else -> false
        }
    }

    private val lock = Any()
    private var buffer: String = ""
    private val recentKeys = LinkedHashMap<String, Long>()

    fun appendChunk(chunk: String, isFinal: Boolean): String = synchronized(lock) {
        val cleaned = chunk.trim()
        if (cleaned.isNotEmpty()) {
            buffer = when {
                buffer.isEmpty() -> cleaned
                cleaned.startsWith(buffer, ignoreCase = true) -> cleaned
                buffer.endsWith(cleaned, ignoreCase = true) -> buffer
                else -> "$buffer $cleaned".trim()
            }
        }
        val current = buffer
        if (isFinal) {
            buffer = ""
        }
        current
    }

    fun tryMatchCandidate(utterance: String, isFinal: Boolean): AgentAction? {
        val text = utterance.trim()
        if (text.isEmpty()) return null
        val matched = InstantCommands.match(text) ?: return null
        if (matched.size != 1) return null
        val action = matched.first()
        if (!isAllowed(action, isFinal)) return null
        val key = canonicalKey(action) ?: return null
        val now = clockMs()
        synchronized(lock) {
            val iter = recentKeys.entries.iterator()
            while (iter.hasNext()) {
                if (now - iter.next().value > COOLDOWN_MS) iter.remove()
            }
            val last = recentKeys[key]
            if (last != null && now - last < COOLDOWN_MS) return null
            recentKeys[key] = now
            // Clear buffer after firing so trailing tokens don't re-trigger the same phrase.
            if (!isFinal && buffer.trim().equals(text, ignoreCase = true)) {
                buffer = ""
            }
        }
        return action
    }

    fun reset() = synchronized(lock) {
        buffer = ""
    }
}
