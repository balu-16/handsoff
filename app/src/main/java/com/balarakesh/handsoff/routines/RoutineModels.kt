// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.routines

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class RoutineStepType(val id: String) {
    OPEN_APP("open_app"),
    OPEN_SETTINGS("open_settings"),
    WEB_SEARCH("web_search"),
    OPEN_URL("open_url"),
    DEVICE_SHORTCUT("device_shortcut"),
    PRESS_KEY("press_key"),
    WAIT("wait"),
    TAP_UI("tap_ui"),
    TYPE_UI("type_ui"),
    SCROLL_UI("scroll_ui"),
    ;

    companion object {
        fun fromId(raw: String?): RoutineStepType =
            entries.firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) } ?: OPEN_APP
    }
}

/**
 * Multi-attribute Accessibility selector recorded during "Record by Hand"
 * so replay succeeds across resource-ID changes and Jetpack Compose screens.
 */
data class UiSelector(
    val packageName: String = "",
    val resourceId: String = "",
    val text: String = "",
    val contentDesc: String = "",
    val className: String = "",
    val parentHint: String = "",
    val normX: Int = -1,
    val normY: Int = -1,
) {
    fun displayLabel(): String = when {
        text.isNotBlank() -> text.trim().take(28)
        contentDesc.isNotBlank() -> contentDesc.trim().take(28)
        resourceId.isNotBlank() -> resourceId.substringAfterLast('/').replace('_', ' ').take(28)
        else -> "button"
    }

    fun toJson(): JSONObject = JSONObject()
        .put("pkg", packageName)
        .put("id", resourceId)
        .put("text", text)
        .put("desc", contentDesc)
        .put("cls", className)
        .put("parent", parentHint)
        .put("nx", normX)
        .put("ny", normY)

    companion object {
        fun fromJson(obj: JSONObject?): UiSelector? {
            obj ?: return null
            return UiSelector(
                packageName = obj.optString("pkg", ""),
                resourceId = obj.optString("id", ""),
                text = obj.optString("text", ""),
                contentDesc = obj.optString("desc", ""),
                className = obj.optString("cls", ""),
                parentHint = obj.optString("parent", ""),
                normX = obj.optInt("nx", -1),
                normY = obj.optInt("ny", -1),
            )
        }
    }
}

data class RoutineStep(
    val type: RoutineStepType,
    val arg1: String = "",
    val arg2: String = "",
    val delayMs: Long = 250L,
    val selector: UiSelector? = null,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("type", type.id)
        .put("arg1", arg1)
        .put("arg2", arg2)
        .put("delay_ms", delayMs.coerceIn(0L, 5_000L))
        .apply {
            if (selector != null) put("selector", selector.toJson())
        }

    fun describe(isArabic: Boolean): String = when (type) {
        RoutineStepType.OPEN_APP -> if (isArabic) "فتح $arg1" else "Open $arg1"
        RoutineStepType.OPEN_SETTINGS -> if (isArabic) "إعدادات $arg1" else "Settings: $arg1"
        RoutineStepType.WEB_SEARCH -> if (isArabic) "بحث: $arg1" else "Search: $arg1"
        RoutineStepType.OPEN_URL -> if (isArabic) "رابط: $arg1" else "URL: $arg1"
        RoutineStepType.DEVICE_SHORTCUT -> if (arg2.isNotBlank()) "$arg1 ($arg2)" else arg1
        RoutineStepType.PRESS_KEY -> if (isArabic) "زر: $arg1" else "Key: $arg1"
        RoutineStepType.WAIT -> if (isArabic) "انتظار ${delayMs}ms" else "Wait ${delayMs}ms"
        RoutineStepType.TAP_UI -> {
            val lbl = selector?.displayLabel().orEmpty().ifBlank { arg1.ifBlank { "button" } }
            if (isArabic) "ضغط «$lbl»" else "Tap \"$lbl\""
        }
        RoutineStepType.TYPE_UI -> {
            val preview = arg1.take(24)
            if (isArabic) "كتابة «$preview»" else "Type \"$preview\""
        }
        RoutineStepType.SCROLL_UI -> {
            val dir = if (arg1.equals("up", true) || arg1.equals("backward", true)) {
                if (isArabic) "لأعلى" else "up"
            } else {
                if (isArabic) "لأسفل" else "down"
            }
            if (isArabic) "تمرير $dir" else "Scroll $dir"
        }
    }

    companion object {
        fun fromJson(obj: JSONObject): RoutineStep = RoutineStep(
            type = RoutineStepType.fromId(obj.optString("type", obj.optString("action", "open_app"))),
            arg1 = obj.optString(
                "arg1",
                obj.optString("query", obj.optString("section", obj.optString("kind", obj.optString("url", obj.optString("key", ""))))),
            ).trim(),
            arg2 = obj.optString("arg2", obj.optString("value", "")).trim(),
            delayMs = obj.optLong("delay_ms", obj.optLong("ms", 250L)).coerceIn(0L, 5_000L),
            selector = UiSelector.fromJson(obj.optJSONObject("selector")),
        )

        fun listToJson(steps: List<RoutineStep>): String = JSONArray().apply {
            steps.forEach { put(it.toJson()) }
        }.toString()

        fun listFromJson(raw: String?): List<RoutineStep> {
            if (raw.isNullOrBlank()) return emptyList()
            return runCatching {
                val arr = JSONArray(raw)
                buildList(arr.length()) {
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.let { add(fromJson(it)) }
                    }
                }
            }.getOrDefault(emptyList())
        }
    }
}

data class SavedRoutine(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val triggerPhrases: List<String> = emptyList(),
    val steps: List<RoutineStep> = emptyList(),
    val emoji: String = "⚡",
    val runCount: Int = 0,
    val lastRunAt: Long = 0L,
    val createdAt: Long = System.currentTimeMillis(),
)
