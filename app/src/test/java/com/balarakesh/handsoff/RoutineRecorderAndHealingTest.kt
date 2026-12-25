// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff

import com.balarakesh.handsoff.routines.RoutinePlanGenerator
import com.balarakesh.handsoff.routines.RoutineStep
import com.balarakesh.handsoff.routines.RoutineStepType
import com.balarakesh.handsoff.routines.StepRecorderBuffer
import com.balarakesh.handsoff.routines.UiSelector
import com.balarakesh.handsoff.routines.UiSelectorMatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RoutineRecorderAndHealingTest {

    @Test
    fun `RoutineStep JSON round-trips selector and stays backward compatible with legacy steps`() {
        val legacyJson = """[{"type":"open_app","arg1":"WhatsApp","arg2":"","delay_ms":300}]"""
        val legacy = RoutineStep.listFromJson(legacyJson)
        assertEquals(1, legacy.size)
        assertEquals(RoutineStepType.OPEN_APP, legacy[0].type)
        assertNull(legacy[0].selector)

        val sel = UiSelector(
            packageName = "com.example.shop",
            resourceId = "com.example.shop:id/btn_order",
            text = "Order Now",
            contentDesc = "Order button",
            className = "android.widget.Button",
            parentHint = "CheckoutBar",
            normX = 500,
            normY = 860,
        )
        val recorded = listOf(
            RoutineStep(RoutineStepType.TAP_UI, arg1 = sel.displayLabel(), arg2 = sel.packageName, selector = sel),
            RoutineStep(RoutineStepType.TYPE_UI, arg1 = "latte", arg2 = sel.packageName, selector = sel.copy(text = "")),
            RoutineStep(RoutineStepType.SCROLL_UI, arg1 = "down", arg2 = sel.packageName),
        )
        val decoded = RoutineStep.listFromJson(RoutineStep.listToJson(recorded))
        assertEquals(3, decoded.size)
        assertEquals(RoutineStepType.TAP_UI, decoded[0].type)
        assertEquals("com.example.shop:id/btn_order", decoded[0].selector?.resourceId)
        assertEquals(500, decoded[0].selector?.normX)
        assertEquals("latte", decoded[1].arg1)
        assertEquals(RoutineStepType.SCROLL_UI, decoded[2].type)
    }

    @Test
    fun `UiSelectorMatcher falls cleanly from Tier 1 exact ID to Tier 2 fuzzy to Tier 3 spatial`() {
        val selector = UiSelector(
            packageName = "com.example.app",
            resourceId = "com.example.app:id/btn_search",
            text = "Search",
            contentDesc = "Search items",
            className = "android.widget.Button",
            parentHint = "TopBar",
            normX = 850,
            normY = 120,
        )

        // Tier 1: Exact ID match wins
        val exact = UiSelectorMatcher.UiNodeCandidate(
            index = 1,
            resourceId = "com.example.app:id/btn_search",
            text = "Find",
            className = "android.widget.Button",
            clickable = true,
        )
        val other = UiSelectorMatcher.UiNodeCandidate(index = 0, text = "Home", normX = 120, normY = 920, clickable = true)
        val r1 = UiSelectorMatcher.matchBest(selector, listOf(other, exact))
        assertNotNull(r1)
        assertEquals(UiSelectorMatcher.MatchTier.TIER1_EXACT_ID, r1!!.tier)
        assertEquals(1, r1.candidate.index)

        // Tier 2: App update renamed ID, fuzzy text + desc + parent matches cleanly
        val renamed = UiSelectorMatcher.UiNodeCandidate(
            index = 2,
            resourceId = "com.example.app:id/search_icon_v2",
            text = "Search",
            contentDesc = "Search items",
            className = "android.widget.Button",
            parentHint = "TopBar",
            normX = 820,
            normY = 130,
            clickable = true,
        )
        val r2 = UiSelectorMatcher.matchBest(selector, listOf(other, renamed))
        assertNotNull(r2)
        assertEquals(UiSelectorMatcher.MatchTier.TIER2_FUZZY_ATTR, r2!!.tier)
        assertEquals(2, r2.candidate.index)

        // Tier 3: ID and label both changed (e.g. icon-only Compose button), nearest clickable matches
        val movedIconOnly = UiSelectorMatcher.UiNodeCandidate(
            index = 3,
            resourceId = "",
            text = "",
            contentDesc = "",
            normX = 870,
            normY = 140,
            clickable = true,
        )
        val r3 = UiSelectorMatcher.matchBest(selector, listOf(other, movedIconOnly))
        assertNotNull(r3)
        assertEquals(UiSelectorMatcher.MatchTier.TIER3_SPATIAL, r3!!.tier)
        assertEquals(3, r3.candidate.index)
    }

    @Test
    fun `StepRecorderBuffer coalesces text keystrokes, rapid scrolls, and double taps`() {
        val buf = StepRecorderBuffer()
        val tapSel = UiSelector(packageName = "com.whatsapp", text = "Search", normX = 800, normY = 100)
        val editSel = UiSelector(packageName = "com.whatsapp", resourceId = "com.whatsapp:id/search_src", normX = 500, normY = 100)

        assertNotNull(buf.recordAppSwitch("com.whatsapp", "WhatsApp"))
        assertNull(buf.recordAppSwitch("com.whatsapp", "WhatsApp")) // duplicate ignored

        assertNotNull(buf.recordTap(tapSel, timestampMs = 1000L))
        assertNull(buf.recordTap(tapSel, timestampMs = 1120L)) // double-fire deduped

        // Typing "coffee" character-by-character collapses into 1 TYPE_UI step
        buf.recordTextInput(editSel, "c", timestampMs = 2000L)
        buf.recordTextInput(editSel, "cof", timestampMs = 2200L)
        buf.recordTextInput(editSel, "coffee", timestampMs = 2500L)

        // Rapid downward scrolls collapse into 1 SCROLL_UI step
        assertNotNull(buf.recordScroll(null, "down", timestampMs = 3000L))
        assertNull(buf.recordScroll(null, "down", timestampMs = 3400L))

        val steps = buf.steps()
        assertEquals(4, steps.size)
        assertEquals(RoutineStepType.OPEN_APP, steps[0].type)
        assertEquals(RoutineStepType.TAP_UI, steps[1].type)
        assertEquals(RoutineStepType.TYPE_UI, steps[2].type)
        assertEquals("coffee", steps[2].arg1)
        assertEquals(RoutineStepType.SCROLL_UI, steps[3].type)
        assertEquals("down", steps[3].arg1)

        // Undo removes last step cleanly
        val undone = buf.undoLast()
        assertEquals(RoutineStepType.SCROLL_UI, undone?.type)
        assertTrue(buf.steps().size == 3)
    }

    @Test
    fun `RoutinePlanGenerator parses fenced JSON and synthesizes selectors for tap_ui`() {
        val raw = """
            ```json
            {
              "name": "Chat Ahmed",
              "emoji": "💬",
              "trigger_phrases": ["chat ahmed"],
              "steps": [
                {"type": "open_app", "arg1": "WhatsApp", "delay_ms": 500},
                {"type": "tap_ui", "arg1": "Search", "delay_ms": 300}
              ]
            }
            ```
        """.trimIndent()
        val parsed = RoutinePlanGenerator.parseGeneratedRoutine(raw)
        assertTrue("Expected valid plan, got ${parsed.exceptionOrNull()}", parsed.isSuccess)
        val routine = parsed.getOrThrow()
        assertEquals("Chat Ahmed", routine.name)
        assertEquals("💬", routine.emoji)
        assertEquals(2, routine.steps.size)
        assertEquals("Search", routine.steps[1].selector?.text)

        val empty = RoutinePlanGenerator.parseGeneratedRoutine("""{"name":"Empty","steps":[]}""")
        assertTrue(empty.isFailure)
    }
}
