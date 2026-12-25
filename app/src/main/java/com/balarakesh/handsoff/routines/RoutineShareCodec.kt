// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.routines

import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.UUID

/**
 * Portable encoder/decoder for shareable `.handsoff` routines (`handsoff://routine?v=1&d=...`).
 * Pure Kotlin (uses `org.json` + `java.util.Base64`) so it is 100% unit-testable on the JVM.
 */
object RoutineShareCodec {
    const val SCHEMA = "handsoff_recipe_v1"
    const val LINK_PREFIX = "handsoff://routine?v=1&d="
    const val MAX_STEPS = 12
    private const val MAX_NAME_LEN = 64
    private const val MAX_TRIGGER_LEN = 60
    private const val MAX_TRIGGERS = 8
    private const val MAX_ARG_LEN = 320

    private val EMBEDDED_LINK_RE = Regex("handsoff://routine\\?[^\\s]+")

    fun encodeJson(routine: SavedRoutine): String {
        val triggersArr = JSONArray()
        routine.triggerPhrases.take(MAX_TRIGGERS).forEach { phrase ->
            val clean = phrase.trim().take(MAX_TRIGGER_LEN)
            if (clean.isNotEmpty()) triggersArr.put(clean)
        }
        val stepsArr = JSONArray()
        routine.steps.take(MAX_STEPS).forEach { step ->
            stepsArr.put(step.toJson())
        }
        return JSONObject()
            .put("schema", SCHEMA)
            .put("name", routine.name.trim().take(MAX_NAME_LEN))
            .put("emoji", routine.emoji.trim().take(8).ifEmpty { "⚡" })
            .put("triggers", triggersArr)
            .put("steps", stepsArr)
            .toString()
    }

    fun encodeLink(routine: SavedRoutine): String {
        val json = encodeJson(routine)
        val encoded = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(json.toByteArray(StandardCharsets.UTF_8))
        return "$LINK_PREFIX$encoded"
    }

    fun buildShareMessage(routine: SavedRoutine, isArabic: Boolean): String {
        val link = encodeLink(routine)
        val count = routine.steps.size.coerceAtMost(MAX_STEPS)
        return if (isArabic) {
            "جرّب روتين «${routine.name}» على HandsOff ($count خطوات — أوفلاين بدون API Key):\n$link"
        } else {
            "Try the \"${routine.name}\" routine on HandsOff ($count steps — 0 tokens, offline):\n$link"
        }
    }

    fun decode(rawInput: String): Result<SavedRoutine> = runCatching {
        val trimmed = rawInput.trim()
        require(trimmed.isNotEmpty()) { "Empty recipe input" }

        val jsonText = when {
            trimmed.startsWith("{") -> trimmed
            else -> {
                val embedded = EMBEDDED_LINK_RE.find(trimmed)?.value ?: trimmed
                val dataParam = when {
                    embedded.contains("d=") -> embedded.substringAfter("d=").substringBefore('&')
                    else -> embedded
                }.trim()
                require(dataParam.isNotEmpty()) { "Missing recipe payload" }
                val decodedBytes = Base64.getUrlDecoder().decode(dataParam)
                String(decodedBytes, StandardCharsets.UTF_8)
            }
        }

        val obj = JSONObject(jsonText)
        val name = obj.optString("name", "").trim().take(MAX_NAME_LEN)
        require(name.isNotEmpty()) { "Recipe name is missing" }

        val emoji = obj.optString("emoji", "⚡").trim().take(8).ifEmpty { "⚡" }
        val triggersArr = obj.optJSONArray("triggers") ?: JSONArray()
        val triggers = buildList {
            for (i in 0 until minOf(triggersArr.length(), MAX_TRIGGERS)) {
                val t = triggersArr.optString(i, "").trim().take(MAX_TRIGGER_LEN)
                if (t.isNotEmpty()) add(t)
            }
        }

        val stepsArr = obj.optJSONArray("steps") ?: error("Recipe has no steps")
        val steps = buildList {
            val count = minOf(stepsArr.length(), MAX_STEPS)
            for (i in 0 until count) {
                val item = stepsArr.optJSONObject(i) ?: continue
                val parsed = RoutineStep.fromJson(item)
                add(
                    parsed.copy(
                        arg1 = parsed.arg1.take(MAX_ARG_LEN),
                        arg2 = parsed.arg2.take(MAX_ARG_LEN),
                    ),
                )
            }
        }
        require(steps.isNotEmpty()) { "Recipe must contain at least 1 valid step" }

        SavedRoutine(
            id = UUID.randomUUID().toString(),
            name = name,
            emoji = emoji,
            triggerPhrases = triggers,
            steps = steps,
            runCount = 0,
            lastRunAt = 0L,
        )
    }
}
