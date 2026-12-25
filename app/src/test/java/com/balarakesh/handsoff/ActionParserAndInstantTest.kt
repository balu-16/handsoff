// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff

import com.balarakesh.handsoff.agent.ActionParser
import com.balarakesh.handsoff.agent.AgentAction
import com.balarakesh.handsoff.agent.InstantCommands
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ActionParserAndInstantTest {
    @Test
    fun parsesStructuredJsonAndMarkdownFencedPlans() {
        val raw = """
            ```json
            {
              "thought": "Tap search and type query",
              "actions": [
                {"action": "tap_element", "element_id": 4},
                {"action": "type_text", "text": "Wi-Fi", "press_enter": true}
              ]
            }
            ```
        """.trimIndent()
        val plan = ActionParser.parsePlanJson(raw)
        assertEquals(2, plan.actions.size)
        assertEquals(AgentAction.TapElement(4), plan.actions[0])
        assertEquals(AgentAction.TypeText("Wi-Fi", pressEnter = true), plan.actions[1])
    }

    @Test
    fun parsesGeminiLiveToolCall() {
        val action = ActionParser.parseToolCall(
            "tap",
            JSONObject().put("x", 500).put("y", 250).put("long_press", true),
        )
        assertEquals(AgentAction.TapPoint(500.0, 250.0, longPress = true), action)
    }

    @Test
    fun matchesArabicAndEnglishInstantCommands() {
        assertNotNull(InstantCommands.match("انزل لتحت"))
        assertNotNull(InstantCommands.match("scroll down"))
        assertEquals(listOf(AgentAction.PressKey("back")), InstantCommands.match("ارجع"))
        assertEquals(listOf(AgentAction.PressKey("home")), InstantCommands.match("الصفحة الرئيسية"))
        assertEquals(listOf(AgentAction.PressKey("app_drawer")), InstantCommands.match("افتح التطبيقات"))
        assertEquals(listOf(AgentAction.OpenApp("WhatsApp")), InstantCommands.match("open WhatsApp"))
        assertEquals(listOf(AgentAction.OpenApp("واتساب")), InstantCommands.match("افتح واتساب"))
        assertNull(InstantCommands.match("افتح الإعدادات وغير اللغة"))
        assertNull(InstantCommands.match("open YouTube and search music"))
    }

    @Test
    fun parsesShortcutToolsAndIncludesThemInLiveDeclarations() {
        assertEquals(
            AgentAction.OpenApp("واتساب"),
            ActionParser.parseToolCall("open_app", JSONObject().put("query", "واتساب")),
        )
        assertEquals(
            AgentAction.OpenSettings("wifi"),
            ActionParser.parseToolCall("open_settings", JSONObject().put("section", "wifi")),
        )
        assertEquals(
            AgentAction.WebSearch("Cairo weather"),
            ActionParser.parseToolCall("web_search", JSONObject().put("query", "Cairo weather")),
        )
        assertEquals(
            AgentAction.FindAndTap("Search", longPress = false),
            ActionParser.parseToolCall("find_and_tap", JSONObject().put("label", "Search")),
        )
        assertEquals(
            AgentAction.ShowAnswer("Result", "63"),
            ActionParser.parseToolCall("show_answer", JSONObject().put("title", "Result").put("text", "63")),
        )

        val tools = ActionParser.liveToolDeclarations()
        val names = (0 until tools.length()).map { tools.getJSONObject(it).getString("name") }.toSet()
        assertTrue(
            names.containsAll(
                setOf(
                    "open_app", "list_installed_apps", "open_settings", "web_search",
                    "open_url", "find_and_tap", "show_answer", "tap_element", "tap",
                    "swipe", "type_text", "press_back", "press_home",
                ),
            ),
        )
        val scrollTool = (0 until tools.length())
            .map { tools.getJSONObject(it) }
            .first { it.getString("name") == "scroll" }
        assertTrue(scrollTool.getJSONObject("parameters").getJSONObject("properties").has("count"))
    }

    @Test
    fun parsesMultiScrollToolCallAndClampsCount() {
        val five = ActionParser.parseToolCall(
            "scroll",
            JSONObject().put("direction", "down").put("count", 5),
        )
        assertEquals(AgentAction.Swipe(500.0, 740.0, 500.0, 260.0, 220L, count = 5), five)

        val clampedHigh = ActionParser.parseToolCall(
            "scroll",
            JSONObject().put("direction", "up").put("times", 25),
        ) as AgentAction.Swipe
        assertEquals(10, clampedHigh.count)

        val clampedLow = ActionParser.parseToolCall(
            "scroll",
            JSONObject().put("direction", "down").put("count", 0),
        ) as AgentAction.Swipe
        assertEquals(1, clampedLow.count)
    }

    @Test
    fun matchesArabicAndEnglishMultiScrollCommands() {
        val ar5 = InstantCommands.match("اسكرول 5 مرات")?.single() as AgentAction.Swipe
        assertEquals(5, ar5.count)
        assertTrue("Expected downward swipe", ar5.toY < ar5.fromY)

        val arWord = InstantCommands.match("اسكرول خمس مرات")?.single() as AgentAction.Swipe
        assertEquals(5, arWord.count)
        assertTrue("Expected downward swipe", arWord.toY < arWord.fromY)

        val arTwice = InstantCommands.match("انزل مرتين")?.single() as AgentAction.Swipe
        assertEquals(2, arTwice.count)
        assertTrue("Expected downward swipe", arTwice.toY < arTwice.fromY)

        val arUpIndic = InstantCommands.match("اطلع لفوق ٣ مرات")?.single() as AgentAction.Swipe
        assertEquals(3, arUpIndic.count)
        assertTrue("Expected upward swipe", arUpIndic.toY > arUpIndic.fromY)

        val en5 = InstantCommands.match("scroll down 5 times")?.single() as AgentAction.Swipe
        assertEquals(5, en5.count)
        assertTrue("Expected downward swipe", en5.toY < en5.fromY)

        val enUpTwice = InstantCommands.match("scroll up twice")?.single() as AgentAction.Swipe
        assertEquals(2, enUpTwice.count)
        assertTrue("Expected upward swipe", enUpTwice.toY > enUpTwice.fromY)

        val singleWord = InstantCommands.match("اسكرول")?.single() as AgentAction.Swipe
        assertEquals(1, singleWord.count)
        assertTrue("Expected downward swipe", singleWord.toY < singleWord.fromY)
    }
}
