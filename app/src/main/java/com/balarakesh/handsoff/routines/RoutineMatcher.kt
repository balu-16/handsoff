// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.routines

import java.util.Locale

/**
 * Pure-Kotlin bilingual (English + Arabic) matcher for 0-token Saved Routines
 * and scheduled `routine:<name>` prompt markers.
 */
object RoutineMatcher {
    private const val SCHEDULED_PREFIX = "routine:"

    private val LEADING_VERBS = listOf(
        "run routine ", "start routine ", "activate routine ", "execute routine ",
        "run ", "start ", "activate ", "launch ", "execute ",
        "شغل روتين ", "شغّل روتين ", "نفذ روتين ", "نفّذ روتين ", "فعل روتين ", "فعّل روتين ",
        "شغل ", "شغّل ", "نفذ ", "نفّذ ", "فعل ", "فعّل ", "افتح ",
    )

    fun extractScheduledRoutineQuery(prompt: String?): String? {
        val trimmed = prompt?.trim() ?: return null
        if (!trimmed.lowercase(Locale.ROOT).startsWith(SCHEDULED_PREFIX)) return null
        return trimmed.substring(SCHEDULED_PREFIX.length).trim().takeIf { it.isNotEmpty() }
    }

    fun normalize(raw: String): String {
        var s = raw.trim().lowercase(Locale.ROOT)
            .replace(Regex("""[.,!؟?«»"']"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
        // Normalize common Arabic character variants
        s = s.replace('أ', 'ا').replace('إ', 'ا').replace('آ', 'ا')
            .replace('ة', 'ه').replace('ى', 'ي')
        for (prefix in LEADING_VERBS) {
            val normPrefix = prefix.replace('أ', 'ا').replace('إ', 'ا').replace('آ', 'ا')
                .replace('ة', 'ه').replace('ى', 'ي')
            if (s.startsWith(normPrefix)) {
                s = s.removePrefix(normPrefix).trim()
                break
            }
        }
        return s
    }

    fun findMatch(query: String, routines: List<SavedRoutine>): SavedRoutine? {
        if (routines.isEmpty()) return null
        val q = normalize(query)
        if (q.isEmpty()) return null

        // 1. Exact ID or exact normalized name match
        routines.firstOrNull { it.id.equals(query.trim(), ignoreCase = true) }?.let { return it }
        routines.firstOrNull { normalize(it.name) == q }?.let { return it }

        // 2. Exact trigger phrase match
        routines.firstOrNull { r -> r.triggerPhrases.any { normalize(it) == q } }?.let { return it }

        // 3. Substring match on name or trigger phrases
        routines.firstOrNull { r ->
            val n = normalize(r.name)
            (n.isNotEmpty() && (q.contains(n) || n.contains(q))) ||
                r.triggerPhrases.any {
                    val t = normalize(it)
                    t.isNotEmpty() && (q.contains(t) || t.contains(q))
                }
        }?.let { return it }

        return null
    }
}
