// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.routines

import android.content.Context
import com.balarakesh.handsoff.providers.ProviderConfig
import com.balarakesh.handsoff.providers.ProviderStore
import com.balarakesh.handsoff.providers.ProviderType
import com.balarakesh.handsoff.providers.SessionMode
import com.balarakesh.handsoff.providers.VisionProviderFactory
import org.json.JSONObject
import java.util.UUID

/**
 * Conversational AI Routine Builder: turns a plain-language request
 * into an editable, testable, 0-token replayable [SavedRoutine] JSON plan.
 */
object RoutinePlanGenerator {

    fun buildPlanPrompt(userRequest: String, isArabic: Boolean): Pair<String, String> {
        val langHint = if (isArabic) "Arabic" else "English"
        val sys = buildString {
            appendLine("You are HandsOff's Routine Plan Builder.")
            appendLine("Convert the user's plain-language automation request into ONE strict JSON object.")
            appendLine("Never include markdown fences, comments, or explanations outside JSON.")
            appendLine("Schema:")
            appendLine("""{"name":"short name","emoji":"⚡","trigger_phrases":["phrase"],"steps":[{"type":"...","arg1":"...","arg2":"","delay_ms":400,"selector":{"text":"..."}}]}""")
            appendLine("Supported step types ONLY:")
            appendLine("- open_app: arg1=app name (e.g. WhatsApp, YouTube, Clock, Maps)")
            appendLine("- open_settings: arg1=wifi|bluetooth|battery|display|sound|alarms|settings")
            appendLine("- web_search: arg1=query")
            appendLine("- open_url: arg1=https://...")
            appendLine("- device_shortcut: arg1=media_control|set_timer|set_alarm, arg2=play_pause|mute|volume_up|volume_down|seconds|HH:MM")
            appendLine("- tap_ui: arg1=visible button text, selector.text=exact button text")
            appendLine("- type_ui: arg1=text to type, selector.text=field hint/label")
            appendLine("- scroll_ui: arg1=down|up")
            appendLine("- press_key: arg1=home|back")
            appendLine("- wait: delay_ms=milliseconds (200..2500)")
            appendLine("Never include passwords, OTPs, banking, or destructive deletion steps.")
            appendLine("Keep the plan concise (2 to 7 steps). Write name & trigger_phrases in $langHint.")
        }
        val user = "Create an executable Android routine plan for:\n${userRequest.trim()}"
        return sys to user
    }

    fun parseGeneratedRoutine(raw: String, fallbackName: String = "AI Routine"): Result<SavedRoutine> = runCatching {
        val cleaned = raw.trim()
            .removePrefix("```json")
            .removePrefix("```JSON")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        require(start >= 0 && end > start) { "AI did not return a valid routine JSON plan" }
        val obj = JSONObject(cleaned.substring(start, end + 1))

        val name = obj.optString("name", fallbackName).trim().ifEmpty { fallbackName }.take(40)
        val emoji = obj.optString("emoji", "⚡").trim().ifEmpty { "⚡" }.take(4)

        val triggers = mutableListOf<String>()
        obj.optJSONArray("trigger_phrases")?.let { arr ->
            for (i in 0 until arr.length()) {
                arr.optString(i).trim().takeIf { it.isNotEmpty() }?.let { triggers += it }
            }
        }

        val stepsArr = obj.optJSONArray("steps") ?: error("Generated plan has no steps")
        val steps = mutableListOf<RoutineStep>()
        for (i in 0 until stepsArr.length()) {
            val sObj = stepsArr.optJSONObject(i) ?: continue
            val parsed = RoutineStep.fromJson(sObj)
            val normalized = if (parsed.selector == null &&
                (parsed.type == RoutineStepType.TAP_UI || parsed.type == RoutineStepType.TYPE_UI) &&
                parsed.arg1.isNotBlank()
            ) {
                parsed.copy(
                    selector = UiSelector(
                        text = if (parsed.type == RoutineStepType.TAP_UI) parsed.arg1 else "",
                        contentDesc = if (parsed.type == RoutineStepType.TAP_UI) parsed.arg1 else "",
                    ),
                )
            } else {
                parsed
            }
            steps += normalized
        }
        require(steps.isNotEmpty()) { "Generated plan had 0 valid steps" }

        SavedRoutine(
            id = UUID.randomUUID().toString(),
            name = name,
            emoji = emoji,
            triggerPhrases = triggers.distinct().take(3),
            steps = steps.take(10),
        )
    }

    suspend fun generate(
        context: Context,
        userRequest: String,
        isArabic: Boolean,
    ): Result<SavedRoutine> = runCatching {
        val cfg = ProviderStore(context).load()
        val usableCfg = resolveConfig(cfg)
            ?: error("No AI provider key configured")
        val (sys, user) = buildPlanPrompt(userRequest, isArabic)
        val reply = VisionProviderFactory.createResilient(usableCfg).generateText(
            systemPrompt = sys,
            userPrompt = user,
            screenshotJpeg = null,
            maxOutputTokens = 1024,
        )
        parseGeneratedRoutine(reply, fallbackName = if (isArabic) "روتين ذكي" else "AI Routine").getOrThrow()
    }

    fun hasUsableProvider(context: Context): Boolean =
        resolveConfig(ProviderStore(context).load()) != null

    private fun resolveConfig(cfg: ProviderConfig): ProviderConfig? {
        if (cfg.validateForMode(SessionMode.SMART_VISION) == null) return cfg
        if (cfg.effectiveGeminiLiveKey().isNotBlank()) {
            return cfg.copy(
                providerType = ProviderType.GEMINI,
                baseUrl = ProviderType.GEMINI.defaultBaseUrl,
                visionModel = ProviderType.GEMINI.defaultVisionModel,
                apiKey = cfg.effectiveGeminiLiveKey(),
            )
        }
        return null
    }
}
