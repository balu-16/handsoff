// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff

import com.balarakesh.handsoff.accessibility.UiElement
import com.balarakesh.handsoff.accessibility.UiTreeExtractor
import com.balarakesh.handsoff.agent.ActionParser
import com.balarakesh.handsoff.agent.AgentAction
import com.balarakesh.handsoff.agent.AppLauncher
import com.balarakesh.handsoff.agent.AppSkillsRegistry
import com.balarakesh.handsoff.agent.InstantCommands
import com.balarakesh.handsoff.safety.OnDeviceSafetyGate
import com.balarakesh.handsoff.safety.OnDeviceSafetyGate.Decision
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppSkillsAndMacrosTest {
    @Test
    fun appSkillsRegistryReturnsTargetedHintsAndOemNotes() {
        assertTrue(AppSkillsRegistry.skillFor("com.whatsapp").orEmpty().contains("search_in_app"))
        assertTrue(AppSkillsRegistry.skillFor("com.google.android.youtube").orEmpty().contains("YouTube"))
        assertTrue(AppSkillsRegistry.skillFor("com.google.android.apps.maps").orEmpty().contains("Maps"))
        assertTrue(AppSkillsRegistry.skillFor("com.android.chrome").orEmpty().contains("web_search"))
        assertTrue(AppSkillsRegistry.skillFor("com.android.settings").orEmpty().contains("open_settings"))
        assertNull(AppSkillsRegistry.skillFor("com.example.unknown"))

        assertTrue(AppSkillsRegistry.oemHint("Xiaomi").contains("HyperOS"))
        assertTrue(AppSkillsRegistry.oemHint("samsung").contains("OneUI"))
        assertTrue(AppSkillsRegistry.oemHint("Google").contains("Pixel"))
        assertEquals("", AppSkillsRegistry.oemHint("UnknownOEM"))
    }

    @Test
    fun uiTreePrioritizeKeepsSearchAndEditableOverPassiveNoise() {
        val raw = mutableListOf<UiElement>()
        // 40 passive text labels
        for (i in 1..40) {
            raw += UiElement(i, "Text", "Item $i", 200, i * 20, 50, i * 20 - 10, 400, i * 20 + 10, false, false, false, false)
        }
        // Passive empty noise node
        raw += UiElement(99, "View", "", 10, 10, 0, 0, 20, 20, false, false, false, false)
        // Crucial search & focused editable nodes buried at the end
        raw += UiElement(100, "Input", "Search settings", 500, 120, 100, 100, 900, 140, clickable = true, editable = true, scrollable = false, focused = true)
        raw += UiElement(101, "Button", "Wi-Fi", 500, 220, 100, 200, 900, 240, clickable = true, editable = false, scrollable = false, focused = false)

        val prioritized = UiTreeExtractor.prioritize(raw, limit = 10)
        assertEquals(10, prioritized.size)
        assertTrue(prioritized.any { it.label == "Search settings" })
        assertTrue(prioritized.any { it.label == "Wi-Fi" })
        assertEquals((1..10).toList(), prioritized.map { it.id })
    }

    @Test
    fun uiTreeAssessConfidenceDistinguishesRichSettingsFromVisualApps() {
        val rich = (1..6).map { i ->
            UiElement(i, "Button", "Setting $i", 500, i * 100, 50, i * 100 - 20, 950, i * 100 + 20, clickable = true, editable = false, scrollable = false, focused = false)
        }
        assertEquals(UiTreeExtractor.TreeConfidence.HIGH, UiTreeExtractor.assessConfidence("com.android.settings", rich))
        assertEquals(UiTreeExtractor.TreeConfidence.LOW, UiTreeExtractor.assessConfidence("com.google.android.youtube", rich))
        assertEquals(UiTreeExtractor.TreeConfidence.LOW, UiTreeExtractor.assessConfidence("com.android.chrome", rich))
        assertEquals(UiTreeExtractor.TreeConfidence.LOW, UiTreeExtractor.assessConfidence("com.android.camera", rich))
        assertEquals(UiTreeExtractor.TreeConfidence.LOW, UiTreeExtractor.assessConfidence("com.android.settings", rich.take(3)))
    }

    @Test
    fun actionParserHandlesAllFiveCompoundToolsAndNestingGuard() {
        val tapType = ActionParser.parseToolCall(
            "tap_and_type",
            JSONObject().put("label", "Search").put("text", "Kotlin").put("press_enter", false),
        )
        assertEquals(AgentAction.TapAndType("Search", "Kotlin", pressEnter = false), tapType)

        val searchInApp = ActionParser.parseToolCall(
            "search_in_app",
            JSONObject().put("app", "YouTube").put("query", "HandsOff"),
        )
        assertEquals(AgentAction.SearchInApp("YouTube", "HandsOff"), searchInApp)

        val scrollTo = ActionParser.parseToolCall(
            "scroll_to_text",
            JSONObject().put("label", "Battery").put("direction", "up").put("max_swipes", 99).put("tap_when_found", false),
        )
        assertEquals(AgentAction.ScrollToText("Battery", "up", maxSwipes = 6, tapWhenFound = false), scrollTo)

        val stepsArr = JSONArray()
            .put(JSONObject().put("action", "open_app").put("query", "Settings"))
            .put(JSONObject().put("action", "run_steps").put("steps", JSONArray().put(JSONObject().put("action", "press_back"))))
            .put(JSONObject().put("action", "find_and_tap").put("label", "Wi-Fi"))
            .put(JSONObject().put("action", "press_back"))
            .put(JSONObject().put("action", "press_home"))
            .put(JSONObject().put("action", "press_home"))
        val batch = ActionParser.parseToolCall("run_steps", JSONObject().put("steps", stepsArr)) as AgentAction.RunSteps
        // Cap is 4 input items, nested run_steps dropped -> 3 valid actions
        assertEquals(3, batch.steps.size)
        assertTrue(batch.steps.none { it is AgentAction.RunSteps })

        val shortcut = ActionParser.parseToolCall(
            "device_shortcut",
            JSONObject().put("kind", "set_timer").put("value", "5m").put("label", "Tea"),
        )
        assertEquals(AgentAction.DeviceShortcut("set_timer", "5m", "Tea"), shortcut)

        val declNames = ActionParser.liveToolDeclarations().let { arr ->
            (0 until arr.length()).map { arr.getJSONObject(it).getString("name") }.toSet()
        }
        assertTrue(
            declNames.containsAll(
                setOf("tap_and_type", "search_in_app", "scroll_to_text", "run_steps", "device_shortcut"),
            ),
        )
    }

    @Test
    fun appLauncherResolvesDeepLinksTimersAlarmsPhonesAndSearchControl() {
        val ytEn = AppLauncher.buildAppSearchDeepLink("YouTube", "Kotlin tutorial")
        assertNotNull(ytEn)
        assertEquals("com.google.android.youtube", ytEn?.targetPackage)
        assertTrue(ytEn?.url.orEmpty().contains("results?search_query=Kotlin+tutorial"))

        val ytAr = AppLauncher.buildAppSearchDeepLink("يوتيوب", "قرآن")
        assertEquals("com.google.android.youtube", ytAr?.targetPackage)

        val maps = AppLauncher.buildAppSearchDeepLink("خرائط", "Cairo Tower")
        assertEquals("com.google.android.apps.maps", maps?.targetPackage)
        assertTrue(maps?.url.orEmpty().startsWith("geo:0,0?q="))

        assertEquals("com.android.vending", AppLauncher.buildAppSearchDeepLink("Play Store", "Firefox")?.targetPackage)
        assertTrue(AppLauncher.buildAppSearchDeepLink("Chrome", "weather")?.url.orEmpty().startsWith("https://www.google.com/search?q="))
        assertNull(AppLauncher.buildAppSearchDeepLink("WhatsApp", "Ahmad"))

        assertEquals(300, AppLauncher.parseTimerSeconds("5m"))
        assertEquals(300, AppLauncher.parseTimerSeconds("5 دقائق"))
        assertEquals(90, AppLauncher.parseTimerSeconds("90"))
        assertNull(AppLauncher.parseTimerSeconds("0"))

        assertEquals(7 to 30, AppLauncher.parseAlarmTime("7:30"))
        assertEquals(19 to 0, AppLauncher.parseAlarmTime("19"))
        assertNull(AppLauncher.parseAlarmTime("25:00"))

        assertEquals("+201001234567", AppLauncher.sanitizePhoneNumber("+20 100-123-4567"))
        assertNull(AppLauncher.sanitizePhoneNumber("abc"))

        val els = listOf(
            UiElement(1, "Button", "Settings", 500, 100, 400, 80, 600, 120, true, false, false, false),
            UiElement(2, "Button", "بحث", 800, 150, 750, 120, 850, 180, true, false, false, false),
            UiElement(3, "Button", "Search bottom", 500, 1800, 400, 1780, 600, 1820, true, false, false, false),
        )
        assertEquals(2, AppLauncher.findSearchControl(els)?.id)
    }

    @Test
    fun instantCommandsV2MatchesBilingualShortcutsAndPreservesMultiStepGuards() {
        assertEquals(listOf(AgentAction.OpenSettings("wifi")), InstantCommands.match("افتح الواي فاي"))
        assertEquals(listOf(AgentAction.OpenSettings("bluetooth")), InstantCommands.match("open bluetooth"))
        assertEquals(listOf(AgentAction.WebSearch("Cairo weather")), InstantCommands.match("search for Cairo weather"))
        assertEquals(listOf(AgentAction.WebSearch("سعر الدولار")), InstantCommands.match("ابحث عن سعر الدولار"))
        assertEquals(listOf(AgentAction.SearchInApp("YouTube", "Kotlin")), InstantCommands.match("search youtube for Kotlin"))
        assertEquals(listOf(AgentAction.SearchInApp("YouTube", "قرآن")), InstantCommands.match("ابحث في يوتيوب عن قرآن"))
        assertEquals(listOf(AgentAction.SearchInApp("Maps", "Nasr City")), InstantCommands.match("directions to Nasr City"))
        assertEquals(listOf(AgentAction.DeviceShortcut("set_timer", "300")), InstantCommands.match("set timer 5 minutes"))
        assertEquals(listOf(AgentAction.DeviceShortcut("set_timer", "180")), InstantCommands.match("اضبط مؤقت 3 دقائق"))
        assertEquals(listOf(AgentAction.DeviceShortcut("set_alarm", "07:30")), InstantCommands.match("set alarm 7:30"))
        assertEquals(listOf(AgentAction.DeviceShortcut("media_control", "play_pause")), InstantCommands.match("وقف الأغنية"))
        assertEquals(listOf(AgentAction.DeviceShortcut("media_control", "next")), InstantCommands.match("next song"))
        assertEquals(listOf(AgentAction.DeviceShortcut("media_control", "volume_up")), InstantCommands.match("علي الصوت"))

        // Multi-step phrases MUST still fall through to the AI agent
        assertNull(InstantCommands.match("افتح الإعدادات وغير اللغة"))
        assertNull(InstantCommands.match("open YouTube and search music"))
    }

    @Test
    fun safetyGateAllowsSafeShortcutsWhileBlockingSecurityPackages() {
        assertEquals(Decision.ALLOW, OnDeviceSafetyGate.evaluate("search_in_app", "com.whatsapp").decision)
        assertEquals(Decision.ALLOW, OnDeviceSafetyGate.evaluate("scroll_to_text", "com.android.settings").decision)
        assertEquals(Decision.ALLOW, OnDeviceSafetyGate.evaluate("device_shortcut", "com.android.deskclock").decision)
        assertEquals(
            Decision.DENY,
            OnDeviceSafetyGate.evaluate("search_in_app", "com.android.permissioncontroller").decision,
        )
    }
}
