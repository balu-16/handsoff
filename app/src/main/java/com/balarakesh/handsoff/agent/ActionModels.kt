// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.agent

import org.json.JSONArray
import org.json.JSONObject

/**
 * Strongly-typed device actions emitted by either Smart Vision models
 * (structured JSON) or Gemini Live tool calls.
 */
sealed class AgentAction {
    abstract val typeName: String

    data class OpenApp(val query: String) : AgentAction() {
        override val typeName = "open_app"
    }

    data class ListApps(val filter: String = "") : AgentAction() {
        override val typeName = "list_installed_apps"
    }

    data class OpenSettings(val section: String = "settings") : AgentAction() {
        override val typeName = "open_settings"
    }

    data class WebSearch(val query: String) : AgentAction() {
        override val typeName = "web_search"
    }

    data class OpenUrl(val url: String) : AgentAction() {
        override val typeName = "open_url"
    }

    data class FindAndTap(val label: String, val longPress: Boolean = false) : AgentAction() {
        override val typeName = "find_and_tap"
    }

    data class TapAndType(
        val label: String,
        val text: String,
        val pressEnter: Boolean = true,
    ) : AgentAction() {
        override val typeName = "tap_and_type"
    }

    data class SearchInApp(
        val app: String,
        val query: String,
    ) : AgentAction() {
        override val typeName = "search_in_app"
    }

    data class ScrollToText(
        val label: String,
        val direction: String = "down",
        val maxSwipes: Int = 5,
        val tapWhenFound: Boolean = true,
    ) : AgentAction() {
        override val typeName = "scroll_to_text"
    }

    data class RunSteps(val steps: List<AgentAction>) : AgentAction() {
        override val typeName = "run_steps"
    }

    data class DeviceShortcut(
        val kind: String,
        val value: String = "",
        val label: String = "",
    ) : AgentAction() {
        override val typeName = "device_shortcut"
    }

    data class TapElement(val elementId: Int) : AgentAction() {
        override val typeName = "tap_element"
    }

    data class TapPoint(val normX: Double, val normY: Double, val longPress: Boolean = false) : AgentAction() {
        override val typeName = if (longPress) "long_press" else "tap"
    }

    data class Swipe(
        val fromX: Double,
        val fromY: Double,
        val toX: Double,
        val toY: Double,
        val durationMs: Long = 240L,
        val count: Int = 1,
    ) : AgentAction() {
        override val typeName = "swipe"
    }

    data class TypeText(val text: String, val pressEnter: Boolean = false) : AgentAction() {
        override val typeName = "type_text"
    }

    data class PressKey(val key: String) : AgentAction() {
        override val typeName = when (key.lowercase()) {
            "back" -> "press_back"
            "home" -> "press_home"
            "app_drawer", "spotlight" -> "open_app_drawer"
            else -> "press_key"
        }
    }

    data class Highlight(val normX: Double, val normY: Double, val label: String = "") : AgentAction() {
        override val typeName = "highlight"
    }

    data class ShowAnswer(val title: String, val text: String) : AgentAction() {
        override val typeName = "show_answer"
    }

    data class SaveMemory(
        val fact: String,
        val category: String = "general",
        val pinned: Boolean = false,
        val preferredAlias: String = "",
        val preferredPackage: String = "",
    ) : AgentAction() {
        override val typeName = "save_memory"
    }

    data class RecallMemory(val query: String = "") : AgentAction() {
        override val typeName = "recall_memory"
    }

    data class ForgetMemory(val query: String) : AgentAction() {
        override val typeName = "forget_memory"
    }

    data class ScheduleTask(
        val title: String,
        val prompt: String,
        val scheduleType: String = "daily",
        val timeOfDay: String = "08:00",
        val intervalMinutes: Int = 60,
        val daysOfWeek: String = "",
        val delayMinutes: Int = 0,
        val lockPolicy: String = "run_on_unlock",
        val requireWifi: Boolean = false,
        val minBatteryPct: Int = 15,
    ) : AgentAction() {
        override val typeName = "schedule_task"
    }

    data object ListScheduledTasks : AgentAction() {
        override val typeName = "list_scheduled_tasks"
    }

    data class CancelScheduledTask(val query: String) : AgentAction() {
        override val typeName = "cancel_scheduled_task"
    }

    data class RunRoutine(val query: String) : AgentAction() {
        override val typeName = "run_routine"
    }

    data class SaveRoutine(
        val name: String,
        val triggerPhrases: List<String> = emptyList(),
        val steps: List<com.balarakesh.handsoff.routines.RoutineStep> = emptyList(),
    ) : AgentAction() {
        override val typeName = "save_routine"
    }

    data object ListRoutines : AgentAction() {
        override val typeName = "list_routines"
    }

    data class DeleteRoutine(val query: String) : AgentAction() {
        override val typeName = "delete_routine"
    }

    data class ListNotifications(val appFilter: String = "") : AgentAction() {
        override val typeName = "list_notifications"
    }

    data class ReplyNotification(val target: String, val message: String) : AgentAction() {
        override val typeName = "reply_notification"
    }

    data class DismissNotification(val target: String) : AgentAction() {
        override val typeName = "dismiss_notification"
    }

    data class Wait(val ms: Long) : AgentAction() {
        override val typeName = "wait"
    }

    data class Say(val message: String) : AgentAction() {
        override val typeName = "say"
    }

    data class Done(val summary: String) : AgentAction() {
        override val typeName = "done"
    }
}

data class AgentPlan(
    val thought: String = "",
    val actions: List<AgentAction>,
)

/**
 * Parses model replies (raw JSON, Markdown-fenced JSON, or Gemini Live function calls)
 * into validated [AgentAction] objects.
 */
object ActionParser {
    private const val MAX_ACTIONS_PER_TURN = 6

    fun parsePlanJson(raw: String): AgentPlan {
        val cleaned = extractJsonObject(raw)
        val obj = JSONObject(cleaned)
        val thought = obj.optString("thought", "").trim()
        val list = mutableListOf<AgentAction>()

        val actionsArray = obj.optJSONArray("actions")
        if (actionsArray != null) {
            val count = minOf(actionsArray.length(), MAX_ACTIONS_PER_TURN)
            for (i in 0 until count) {
                val item = actionsArray.optJSONObject(i) ?: continue
                parseSingleObject(item)?.let(list::add)
            }
        } else if (obj.has("action") || obj.has("type")) {
            parseSingleObject(obj)?.let(list::add)
        }
        return AgentPlan(thought = thought, actions = list)
    }

    fun parseToolCall(name: String, args: JSONObject): AgentAction? {
        val obj = JSONObject(args.toString())
        obj.put("action", name)
        return parseSingleObject(obj)
    }

    fun parseSingleObject(obj: JSONObject): AgentAction? {
        val kind = (obj.optString("action").ifBlank { obj.optString("type") }).trim().lowercase()
        return when (kind) {
            "open_app", "launch_app" -> {
                val q = obj.optString("query", obj.optString("name", obj.optString("app", ""))).trim()
                if (q.isNotEmpty()) AgentAction.OpenApp(q) else null
            }
            "list_installed_apps", "list_apps" -> {
                AgentAction.ListApps(obj.optString("filter", obj.optString("query", "")).trim())
            }
            "open_settings" -> {
                val section = obj.optString("section", "settings").trim().ifEmpty { "settings" }
                AgentAction.OpenSettings(section)
            }
            "web_search", "search_web" -> {
                val q = obj.optString("query", obj.optString("text", "")).trim()
                if (q.isNotEmpty()) AgentAction.WebSearch(q) else null
            }
            "open_url", "open_link" -> {
                val u = obj.optString("url", "").trim()
                if (u.isNotEmpty()) AgentAction.OpenUrl(u) else null
            }
            "find_and_tap", "tap_text" -> {
                val label = obj.optString("label", obj.optString("text", "")).trim()
                if (label.isNotEmpty()) {
                    AgentAction.FindAndTap(label, longPress = obj.optBoolean("long_press", false))
                } else null
            }
            "tap_and_type" -> {
                val label = obj.optString("label", obj.optString("field", "")).trim()
                val text = obj.optString("text", "")
                if (label.isNotEmpty() && text.isNotEmpty()) {
                    AgentAction.TapAndType(label, text, pressEnter = obj.optBoolean("press_enter", true))
                } else null
            }
            "search_in_app", "in_app_search" -> {
                val app = obj.optString("app", obj.optString("app_name", "")).trim()
                val query = obj.optString("query", obj.optString("text", "")).trim()
                if (query.isNotEmpty()) AgentAction.SearchInApp(app, query) else null
            }
            "scroll_to_text", "find_by_scrolling" -> {
                val label = obj.optString("label", obj.optString("text", "")).trim()
                val dir = obj.optString("direction", "down").trim().lowercase()
                    .takeIf { it in setOf("down", "up", "left", "right") } ?: "down"
                val maxSwipes = obj.optInt("max_swipes", 5).coerceIn(1, 6)
                val tapWhenFound = obj.optBoolean("tap_when_found", true)
                if (label.isNotEmpty()) AgentAction.ScrollToText(label, dir, maxSwipes, tapWhenFound) else null
            }
            "run_steps", "batch_steps" -> {
                val arr = obj.optJSONArray("steps") ?: return null
                val parsed = mutableListOf<AgentAction>()
                val limit = minOf(arr.length(), 4)
                for (i in 0 until limit) {
                    val item = arr.optJSONObject(i) ?: continue
                    val step = parseSingleObject(item) ?: continue
                    if (step !is AgentAction.RunSteps) parsed += step
                }
                if (parsed.isNotEmpty()) AgentAction.RunSteps(parsed) else null
            }
            "device_shortcut", "shortcut" -> {
                val kind = obj.optString("kind", "").trim().lowercase()
                val value = obj.optString("value", "").trim()
                val label = obj.optString("label", "").trim()
                if (kind.isNotEmpty()) AgentAction.DeviceShortcut(kind, value, label) else null
            }
            "tap_element", "click_element" -> {
                val id = obj.optInt("element_id", obj.optInt("id", -1))
                if (id > 0) AgentAction.TapElement(id) else null
            }
            "tap", "click" -> {
                val x = obj.optDouble("x", Double.NaN)
                val y = obj.optDouble("y", Double.NaN)
                if (x.isFinite() && y.isFinite()) {
                    AgentAction.TapPoint(x, y, longPress = obj.optBoolean("long_press", false))
                } else null
            }
            "long_press" -> {
                val x = obj.optDouble("x", Double.NaN)
                val y = obj.optDouble("y", Double.NaN)
                if (x.isFinite() && y.isFinite()) AgentAction.TapPoint(x, y, longPress = true) else null
            }
            "swipe", "drag" -> {
                val fx = obj.optDouble("from_x", obj.optDouble("x1", Double.NaN))
                val fy = obj.optDouble("from_y", obj.optDouble("y1", Double.NaN))
                val tx = obj.optDouble("to_x", obj.optDouble("x2", Double.NaN))
                val ty = obj.optDouble("to_y", obj.optDouble("y2", Double.NaN))
                val dur = obj.optLong("duration_ms", 240L).coerceIn(80L, 1200L)
                val count = obj.optInt("count", obj.optInt("times", obj.optInt("repeats", 1))).coerceIn(1, 10)
                if (fx.isFinite() && fy.isFinite() && tx.isFinite() && ty.isFinite()) {
                    AgentAction.Swipe(fx, fy, tx, ty, dur, count = count)
                } else null
            }
            "scroll" -> {
                val dir = obj.optString("direction", "down").trim().lowercase()
                val count = obj.optInt("count", obj.optInt("times", obj.optInt("repeats", 1))).coerceIn(1, 10)
                when (dir) {
                    "down" -> AgentAction.Swipe(500.0, 740.0, 500.0, 260.0, 220L, count = count)
                    "up" -> AgentAction.Swipe(500.0, 260.0, 500.0, 740.0, 220L, count = count)
                    "left" -> AgentAction.Swipe(800.0, 500.0, 200.0, 500.0, 200L, count = count)
                    "right" -> AgentAction.Swipe(200.0, 500.0, 800.0, 500.0, 200L, count = count)
                    else -> null
                }
            }
            "type_text", "type" -> {
                val text = obj.optString("text", "")
                if (text.isNotEmpty()) {
                    AgentAction.TypeText(text, pressEnter = obj.optBoolean("press_enter", false))
                } else null
            }
            "press_back", "back" -> AgentAction.PressKey("back")
            "press_home", "home" -> AgentAction.PressKey("home")
            "open_app_drawer", "app_drawer", "spotlight" -> AgentAction.PressKey("app_drawer")
            "press_key", "key" -> {
                val key = obj.optString("key", "").trim()
                if (key.isNotEmpty()) AgentAction.PressKey(key) else null
            }
            "highlight", "draw" -> {
                val x = obj.optDouble("x", Double.NaN)
                val y = obj.optDouble("y", Double.NaN)
                if (x.isFinite() && y.isFinite()) {
                    AgentAction.Highlight(x, y, obj.optString("label", "").trim())
                } else null
            }
            "show_answer", "answer_card" -> {
                val text = obj.optString("text", obj.optString("message", "")).trim()
                val title = obj.optString("title", "").trim()
                if (text.isNotEmpty()) AgentAction.ShowAnswer(title, text) else null
            }
            "save_memory", "remember", "save_fact" -> {
                val fact = obj.optString("fact", obj.optString("text", obj.optString("memory", ""))).trim()
                val category = obj.optString("category", "general").trim().ifEmpty { "general" }
                val pinned = obj.optBoolean("pinned", false)
                val prefAlias = obj.optString("preferred_alias", "").trim()
                val prefPkg = obj.optString("preferred_package", "").trim()
                if (fact.isNotEmpty() || (prefAlias.isNotEmpty() && prefPkg.isNotEmpty())) {
                    AgentAction.SaveMemory(fact, category, pinned, prefAlias, prefPkg)
                } else null
            }
            "recall_memory", "search_memory" -> {
                AgentAction.RecallMemory(obj.optString("query", "").trim())
            }
            "forget_memory", "delete_memory" -> {
                val q = obj.optString("query", obj.optString("fact", obj.optString("text", ""))).trim()
                if (q.isNotEmpty()) AgentAction.ForgetMemory(q) else null
            }
            "schedule_task", "create_schedule", "add_schedule" -> {
                val prompt = obj.optString("prompt", obj.optString("task", obj.optString("instruction", ""))).trim()
                val title = obj.optString("title", obj.optString("name", prompt.take(36))).trim().ifEmpty { "Scheduled task" }
                if (prompt.isEmpty()) {
                    null
                } else {
                    AgentAction.ScheduleTask(
                        title = title,
                        prompt = prompt,
                        scheduleType = obj.optString("schedule_type", obj.optString("repeat", "daily")).trim().lowercase(),
                        timeOfDay = obj.optString("time_of_day", obj.optString("time", "08:00")).trim(),
                        intervalMinutes = obj.optInt("interval_minutes", 60).coerceIn(15, 1440),
                        daysOfWeek = obj.optString("days_of_week", obj.optString("days", "")).trim(),
                        delayMinutes = obj.optInt("delay_minutes", 0).coerceAtLeast(0),
                        lockPolicy = obj.optString("lock_policy", "run_on_unlock").trim().lowercase(),
                        requireWifi = obj.optBoolean("require_wifi", false),
                        minBatteryPct = obj.optInt("min_battery_pct", 15).coerceIn(0, 100),
                    )
                }
            }
            "list_scheduled_tasks", "list_schedules" -> AgentAction.ListScheduledTasks
            "cancel_scheduled_task", "delete_scheduled_task", "remove_schedule" -> {
                val q = obj.optString("query", obj.optString("title", obj.optString("id", ""))).trim()
                if (q.isNotEmpty()) AgentAction.CancelScheduledTask(q) else null
            }
            "run_routine", "start_routine", "activate_routine" -> {
                val q = obj.optString("query", obj.optString("name", "")).trim()
                if (q.isNotEmpty()) AgentAction.RunRoutine(q) else null
            }
            "save_routine", "create_routine" -> {
                val name = obj.optString("name", obj.optString("title", "")).trim()
                val triggersArr = obj.optJSONArray("triggers")
                val triggers = if (triggersArr != null) {
                    List(triggersArr.length()) { idx -> triggersArr.optString(idx).trim() }.filter { it.isNotEmpty() }
                } else {
                    emptyList()
                }
                val stepsArr = obj.optJSONArray("steps")
                val steps = if (stepsArr != null) {
                    buildList {
                        for (i in 0 until minOf(stepsArr.length(), 8)) {
                            stepsArr.optJSONObject(i)?.let {
                                add(com.balarakesh.handsoff.routines.RoutineStep.fromJson(it))
                            }
                        }
                    }
                } else {
                    emptyList()
                }
                if (name.isNotEmpty() && steps.isNotEmpty()) AgentAction.SaveRoutine(name, triggers, steps) else null
            }
            "list_routines" -> AgentAction.ListRoutines
            "delete_routine", "remove_routine" -> {
                val q = obj.optString("query", obj.optString("name", obj.optString("id", ""))).trim()
                if (q.isNotEmpty()) AgentAction.DeleteRoutine(q) else null
            }
            "list_notifications", "read_notifications" -> {
                val filter = obj.optString("app_filter", obj.optString("filter", obj.optString("app", ""))).trim()
                AgentAction.ListNotifications(filter)
            }
            "reply_notification", "reply_to_notification" -> {
                val target = obj.optString("notification_id", obj.optString("target", obj.optString("sender", ""))).trim()
                val msg = obj.optString("message", obj.optString("text", "")).trim()
                if (target.isNotEmpty() && msg.isNotEmpty()) AgentAction.ReplyNotification(target, msg) else null
            }
            "dismiss_notification", "clear_notification" -> {
                val target = obj.optString("notification_id", obj.optString("target", obj.optString("sender", ""))).trim()
                if (target.isNotEmpty()) AgentAction.DismissNotification(target) else null
            }
            "wait", "sleep" -> AgentAction.Wait(obj.optLong("ms", 500L).coerceIn(100L, 5000L))
            "say", "speak" -> {
                val msg = obj.optString("message", obj.optString("text", "")).trim()
                if (msg.isNotEmpty()) AgentAction.Say(msg) else null
            }
            "done", "finish" -> AgentAction.Done(obj.optString("summary", "Done").trim().ifEmpty { "Done" })
            else -> null
        }
    }

    internal fun extractJsonObject(raw: String): String {
        val trimmed = raw.trim()
        val unfenced = if (trimmed.startsWith("```")) {
            trimmed.removePrefix("```json").removePrefix("```JSON").removePrefix("```")
                .removeSuffix("```").trim()
        } else {
            trimmed
        }
        val start = unfenced.indexOf('{')
        val end = unfenced.lastIndexOf('}')
        if (start >= 0 && end > start) {
            return unfenced.substring(start, end + 1)
        }
        throw IllegalArgumentException("Model did not return a JSON object")
    }

    fun liveToolDeclarations(): JSONArray = JSONArray().apply {
        put(tool("open_app", "Launch an installed Android app directly by English or Arabic name (e.g. 'WhatsApp', 'واتساب', 'YouTube', 'يوتيوب', 'Settings'). ALWAYS prefer this over swiping home screens.", mapOf("query" to prop("string", "App name in English or Arabic")), listOf("query")))
        put(tool("list_installed_apps", "List installed launcher apps (optionally filtered by keyword) when unsure of an app's exact name.", mapOf("filter" to prop("string", "Optional keyword filter")), emptyList()))
        put(tool("open_settings", "Jump directly to an Android Settings page (wifi, bluetooth, battery, display, sound, alarms, apps, location, notifications, storage, language, network, airplane, or settings).", mapOf("section" to prop("string", "Settings section name in English or Arabic")), listOf("section")))
        put(tool("web_search", "Open a Google web search directly in the browser for a query.", mapOf("query" to prop("string", "Search query")), listOf("query")))
        put(tool("open_url", "Open an https:// or http:// web URL directly in the browser.", mapOf("url" to prop("string", "Web URL starting with https:// or http://")), listOf("url")))
        put(tool("find_and_tap", "Find a visible UI element by its text/label (Arabic or English) in the live Accessibility tree and tap its exact center.", mapOf("label" to prop("string", "Visible button/control label"), "long_press" to prop("boolean", "True for long press")), listOf("label")))
        put(tool("tap_and_type", "Find an input field by label, tap it, type text, and optionally press Enter — collapses 2–3 round-trips into one.", mapOf("label" to prop("string", "Input field label or 'search'"), "text" to prop("string", "Text to enter"), "press_enter" to prop("boolean", "Submit/Enter after typing (default true)")), listOf("label", "text")))
        put(tool("search_in_app", "Search inside an app in ONE step (uses instant deep-links for YouTube, Maps, Play Store, Web; opens app + Search bar + types for others). Leave app empty for the current app.", mapOf("app" to prop("string", "Optional app name in English or Arabic"), "query" to prop("string", "Search query")), listOf("query")))
        put(tool("scroll_to_text", "Scroll locally up to max_swipes times until a visible label appears in the UI tree, then optionally tap it — zero extra API round-trips.", mapOf("label" to prop("string", "Target visible label"), "direction" to prop("string", "down, up, left, or right"), "max_swipes" to prop("integer", "Max swipes 1..6 (default 5)"), "tap_when_found" to prop("boolean", "Tap element once found (default true)")), listOf("label")))
        put(tool("run_steps", "Execute 2–4 confident micro-actions sequentially in one call (aborts immediately on safety prompt or failure).", mapOf("steps" to JSONObject().put("type", "ARRAY").put("description", "Ordered micro-actions (max 4)").put("items", JSONObject().put("type", "OBJECT").put("properties", JSONObject().put("action", prop("string", "Action name")).put("label", prop("string", "Control label")).put("element_id", prop("integer", "Element #id")).put("x", prop("number", "0..1000 X")).put("y", prop("number", "0..1000 Y")).put("text", prop("string", "Text")).put("press_enter", prop("boolean", "Submit after typing")).put("direction", prop("string", "Scroll direction")).put("count", prop("integer", "Optional repeat count (1..10) for scroll")).put("query", prop("string", "App or search query"))).put("required", JSONArray().put("action")))), listOf("steps")))
        put(tool("device_shortcut", "Run an instant Android shortcut: set_timer (value=seconds or '5m'), set_alarm (value='HH:MM'), open_dialer (prefills number only, never auto-calls), or media_control (value=play_pause|next|previous|volume_up|volume_down|mute).", mapOf("kind" to prop("string", "set_timer, set_alarm, open_dialer, or media_control"), "value" to prop("string", "Duration, HH:MM, phone number, or media command"), "label" to prop("string", "Optional timer/alarm label")), listOf("kind")))
        put(tool("tap_element", "Tap an interactive UI element by its #id from the latest UI tree (most accurate).", mapOf("element_id" to prop("integer", "Element #id")), listOf("element_id")))
        put(tool("tap", "Tap a coordinate on a 0..1000 normalized screen grid (0,0 top-left; 1000,1000 bottom-right).", mapOf("x" to prop("number", "0..1000 X"), "y" to prop("number", "0..1000 Y"), "long_press" to prop("boolean", "True for long press")), listOf("x", "y")))
        put(tool("swipe", "Swipe or drag across the screen on a 0..1000 grid.", mapOf("from_x" to prop("number", "Start X"), "from_y" to prop("number", "Start Y"), "to_x" to prop("number", "End X"), "to_y" to prop("number", "End Y"), "count" to prop("integer", "Optional consecutive swipe count (1..10, default 1)")), listOf("from_x", "from_y", "to_x", "to_y")))
        put(tool("scroll", "Scroll the screen in a direction. Pass count (1..10) directly when the user asks to scroll multiple times (e.g. 'scroll 5 times' / 'اسكرول 5 مرات').", mapOf("direction" to prop("string", "down, up, left, or right"), "count" to prop("integer", "Number of consecutive scrolls (1..10, default 1)")), listOf("direction")))
        put(tool("type_text", "Type text into the currently focused input field.", mapOf("text" to prop("string", "Text to insert"), "press_enter" to prop("boolean", "Submit/Enter after typing")), listOf("text")))
        put(tool("press_back", "Press Android system Back.", emptyMap(), emptyList()))
        put(tool("press_home", "Return to Android Home screen.", emptyMap(), emptyList()))
        put(tool("open_app_drawer", "Open the phone's app drawer.", emptyMap(), emptyList()))
        put(tool("highlight", "Draw a temporary visual highlight circle on screen without tapping.", mapOf("x" to prop("number", "0..1000 X"), "y" to prop("number", "0..1000 Y"), "label" to prop("string", "Optional short label")), listOf("x", "y")))
        put(tool("show_answer", "Display a clear answer on screen (in the floating Answer Card if enabled, or status banner) for quick questions, translations, or summaries.", mapOf("title" to prop("string", "Short title"), "text" to prop("string", "Answer body")), listOf("text")))
        put(tool("save_memory", "Proactively save a durable user preference, habit, correction, profile detail, or preferred app choice to private on-device SQLite memory (like ChatGPT Memory). Never save passwords, OTPs, keys, or banking info.", mapOf("fact" to prop("string", "Concise durable fact or preference to remember"), "category" to prop("string", "One of: preference, profile, app, routine, contact, general"), "pinned" to prop("boolean", "Pin important preferences to always include in context"), "preferred_alias" to prop("string", "Optional ambiguous app name like 'whatsapp'"), "preferred_package" to prop("string", "Optional preferred Android package like 'com.whatsapp.w4b'")), emptyList()))
        put(tool("recall_memory", "Search private on-device memory for past facts, preferred apps, playbooks, and recent tasks. Leave query empty to list top memories.", mapOf("query" to prop("string", "Optional keyword or topic to search")), emptyList()))
        put(tool("forget_memory", "Remove matching facts or preferred app mappings from private on-device memory when the user asks you to forget something.", mapOf("query" to prop("string", "Topic, fact, or app alias to forget")), listOf("query")))
        put(tool("schedule_task", "Schedule an autonomous recurring or one-time task on the phone (e.g., hourly checks, daily morning briefings, weekly jobs, or delayed reminders) with smart lock-screen handling.", mapOf("title" to prop("string", "Short task title"), "prompt" to prop("string", "Exact instruction HandsOff will run when triggered"), "schedule_type" to prop("string", "once, interval, daily, or weekly"), "time_of_day" to prop("string", "HH:MM (24h) for daily/weekly schedules"), "interval_minutes" to prop("integer", "Minutes between runs for interval (15..1440, e.g. 60 for hourly)"), "days_of_week" to prop("string", "English/Arabic days for weekly (e.g. 'mon,wed,fri' or 'الأحد,الخميس')"), "delay_minutes" to prop("integer", "Delay in minutes from now for one-time tasks"), "lock_policy" to prop("string", "run_on_unlock (default), notify_only, or skip_if_locked"), "require_wifi" to prop("boolean", "Only run when on Wi-Fi"), "min_battery_pct" to prop("integer", "Skip below this battery % unless charging (default 15)")), listOf("title", "prompt")))
        put(tool("list_scheduled_tasks", "List all scheduled tasks with their schedule, lock policy, and latest run status.", emptyMap(), emptyList()))
        put(tool("cancel_scheduled_task", "Cancel and delete scheduled tasks matching a title, keyword, or ID.", mapOf("query" to prop("string", "Task title, keyword, or ID")), listOf("query")))
        put(tool("run_routine", "Execute a saved offline multi-step routine locally with 0 extra tokens (e.g. 'Work Mode', 'Sleep Mode', 'وضع النوم').", mapOf("query" to prop("string", "Routine name or trigger phrase")), listOf("query")))
        put(tool("save_routine", "Save a reusable offline multi-step routine (open_app, open_settings, web_search, open_url, device_shortcut, press_key, wait).", mapOf("name" to prop("string", "Routine name"), "triggers" to JSONObject().put("type", "ARRAY").put("description", "Optional trigger phrases").put("items", prop("string", "Phrase")), "steps" to JSONObject().put("type", "ARRAY").put("description", "Ordered steps (1..8)").put("items", JSONObject().put("type", "OBJECT").put("properties", JSONObject().put("type", prop("string", "open_app|open_settings|web_search|open_url|device_shortcut|press_key|wait")).put("arg1", prop("string", "Primary arg")).put("arg2", prop("string", "Optional arg")).put("delay_ms", prop("integer", "Delay ms"))).put("required", JSONArray().put("type")))), listOf("name", "steps")))
        put(tool("list_routines", "List all saved offline routines.", emptyMap(), emptyList()))
        put(tool("delete_routine", "Delete a saved routine matching a name or ID.", mapOf("query" to prop("string", "Routine name or ID")), listOf("query")))
        put(tool("list_notifications", "Read active incoming notifications (WhatsApp, Telegram, SMS, Gmail, etc.) from RAM without opening the app. Banking and OTP codes are filtered automatically.", mapOf("app_filter" to prop("string", "Optional app or sender filter")), emptyList()))
        put(tool("reply_notification", "Reply directly to an active notification via Android RemoteInput without opening the app or unlocking the screen. Always triggers a user confirmation if enabled.", mapOf("notification_id" to prop("string", "Notification ID or sender name from list_notifications"), "message" to prop("string", "Exact reply text")), listOf("notification_id", "message")))
        put(tool("dismiss_notification", "Dismiss an active notification by ID or sender name.", mapOf("notification_id" to prop("string", "Notification ID or sender name")), listOf("notification_id")))
        put(tool("say", "Show a brief status banner message on screen.", mapOf("message" to prop("string", "Short message")), listOf("message")))
    }

    private fun prop(type: String, description: String) = JSONObject()
        .put("type", type)
        .put("description", description)

    private fun tool(
        name: String,
        description: String,
        properties: Map<String, JSONObject>,
        required: List<String>,
    ): JSONObject {
        val params = JSONObject().put("type", "OBJECT")
        if (properties.isNotEmpty()) {
            val propsObj = JSONObject()
            properties.forEach { (k, v) -> propsObj.put(k, v) }
            params.put("properties", propsObj)
        }
        if (required.isNotEmpty()) {
            params.put("required", JSONArray(required))
        }
        return JSONObject()
            .put("name", name)
            .put("description", description)
            .put("parameters", params)
    }
}
