// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff

import com.balarakesh.handsoff.agent.AgentAction
import com.balarakesh.handsoff.agent.InstantCommands
import com.balarakesh.handsoff.routines.RoutineShareCodec
import com.balarakesh.handsoff.routines.RoutineStep
import com.balarakesh.handsoff.routines.RoutineStepType
import com.balarakesh.handsoff.routines.SavedRoutine
import com.balarakesh.handsoff.routines.UiSelector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RoutineShareAndZeroKeyTest {

    @Test
    fun shareCodecRoundTripsArabicAndInteractiveSelectorSteps() {
        val original = SavedRoutine(
            id = "old-id-123",
            name = "وضع الشغل السريع",
            emoji = "💼",
            triggerPhrases = listOf("work mode", "وضع الشغل"),
            runCount = 42,
            steps = listOf(
                RoutineStep(RoutineStepType.OPEN_SETTINGS, arg1 = "wifi", delayMs = 300L),
                RoutineStep(RoutineStepType.OPEN_APP, arg1 = "WhatsApp", delayMs = 200L),
                RoutineStep(
                    type = RoutineStepType.TAP_UI,
                    arg1 = "Search",
                    delayMs = 150L,
                    selector = UiSelector(
                        packageName = "com.whatsapp",
                        resourceId = "com.whatsapp:id/menuitem_search",
                        text = "",
                        contentDesc = "Search",
                        className = "android.widget.Button",
                        normX = 880,
                        normY = 95,
                    ),
                ),
            ),
        )

        val link = RoutineShareCodec.encodeLink(original)
        assertTrue(link.startsWith(RoutineShareCodec.LINK_PREFIX))

        val decoded = RoutineShareCodec.decode(link).getOrThrow()
        assertNotEquals(original.id, decoded.id)
        assertEquals(0, decoded.runCount)
        assertEquals(original.name, decoded.name)
        assertEquals(original.emoji, decoded.emoji)
        assertEquals(original.triggerPhrases, decoded.triggerPhrases)
        assertEquals(3, decoded.steps.size)
        assertEquals("com.whatsapp:id/menuitem_search", decoded.steps[2].selector?.resourceId)
        assertEquals(880, decoded.steps[2].selector?.normX)
    }

    @Test
    fun shareCodecDecodesLinkEmbeddedInShareMessageAndRejectsBadInput() {
        val routine = SavedRoutine(
            name = "Morning Brief",
            emoji = "☀️",
            steps = listOf(RoutineStep(RoutineStepType.WEB_SEARCH, arg1 = "Cairo weather")),
        )
        val msg = RoutineShareCodec.buildShareMessage(routine, isArabic = true)
        val decoded = RoutineShareCodec.decode(msg).getOrThrow()
        assertEquals("Morning Brief", decoded.name)
        assertEquals(1, decoded.steps.size)
        assertEquals("Cairo weather", decoded.steps[0].arg1)

        assertTrue(RoutineShareCodec.decode("").isFailure)
        assertTrue(RoutineShareCodec.decode("not a valid link").isFailure)
        assertTrue(RoutineShareCodec.decode("""{"name":"Empty","steps":[]}""").isFailure)
    }

    @Test
    fun shareCodecCapsExcessStepsSafely() {
        val steps = (1..20).map { RoutineStep(RoutineStepType.OPEN_APP, arg1 = "App$it") }
        val big = SavedRoutine(name = "Huge Routine", steps = steps)
        val json = RoutineShareCodec.encodeJson(big)
        val decoded = RoutineShareCodec.decode(json).getOrThrow()
        assertEquals(RoutineShareCodec.MAX_STEPS, decoded.steps.size)
    }

    @Test
    fun zeroKeyInstantCommandsResolveBilingualOffline() {
        val waEn = InstantCommands.match("open whatsapp")
        assertNotNull(waEn)
        assertTrue(waEn!!.first() is AgentAction.OpenApp)

        val waAr = InstantCommands.match("افتح واتساب")
        assertNotNull(waAr)
        assertTrue(waAr!!.first() is AgentAction.OpenApp)

        val wifi = InstantCommands.match("wifi")
        assertNotNull(wifi)
        assertTrue(wifi!!.first() is AgentAction.OpenSettings)
    }
}
