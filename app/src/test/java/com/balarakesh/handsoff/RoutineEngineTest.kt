// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff

import com.balarakesh.handsoff.agent.ActionParser
import com.balarakesh.handsoff.agent.AgentAction
import com.balarakesh.handsoff.routines.InMemoryRoutineStorage
import com.balarakesh.handsoff.routines.RoutineMatcher
import com.balarakesh.handsoff.routines.RoutineStep
import com.balarakesh.handsoff.routines.RoutineStepType
import com.balarakesh.handsoff.routines.SavedRoutine
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RoutineEngineTest {

    @Test
    fun `RoutineStep JSON round-trip preserves type, args, and delay`() {
        val original = listOf(
            RoutineStep(RoutineStepType.OPEN_SETTINGS, "wifi", "", 300L),
            RoutineStep(RoutineStepType.OPEN_APP, "WhatsApp", "", 150L),
            RoutineStep(RoutineStepType.DEVICE_SHORTCUT, "media_control", "mute", 200L),
        )
        val encoded = RoutineStep.listToJson(original)
        val decoded = RoutineStep.listFromJson(encoded)
        assertEquals(original, decoded)
    }

    @Test
    fun `RoutineMatcher matches English and Arabic names, triggers, and scheduled prefix`() {
        val work = SavedRoutine(
            name = "Work Mode",
            triggerPhrases = listOf("وضع الشغل", "start working"),
            steps = listOf(RoutineStep(RoutineStepType.OPEN_APP, "WhatsApp")),
        )
        val sleep = SavedRoutine(
            name = "وضع النوم",
            triggerPhrases = listOf("sleep mode", "goodnight"),
            steps = listOf(RoutineStep(RoutineStepType.DEVICE_SHORTCUT, "media_control", "mute")),
        )
        val list = listOf(work, sleep)

        assertEquals(work, RoutineMatcher.findMatch("run Work Mode", list))
        assertEquals(work, RoutineMatcher.findMatch("شغل وضع الشغل", list))
        assertEquals(sleep, RoutineMatcher.findMatch("activate sleep mode", list))
        assertEquals(sleep, RoutineMatcher.findMatch("وضع النوم", list))
        assertNull(RoutineMatcher.findMatch("completely unrelated phrase", list))

        assertEquals("Sleep Mode", RoutineMatcher.extractScheduledRoutineQuery("routine:Sleep Mode"))
        assertEquals("وضع الشغل", RoutineMatcher.extractScheduledRoutineQuery("ROUTINE: وضع الشغل"))
        assertNull(RoutineMatcher.extractScheduledRoutineQuery("Search weather today"))
    }

    @Test
    fun `InMemoryRoutineStorage tracks run counts and deletes cleanly`() {
        val store = InMemoryRoutineStorage()
        val r = SavedRoutine(name = "Morning", steps = listOf(RoutineStep(RoutineStepType.OPEN_APP, "YouTube")))
        store.upsert(r)
        store.recordRun(r.id, 1000L)
        store.recordRun(r.id, 2000L)
        val updated = store.get(r.id)
        assertNotNull(updated)
        assertEquals(2, updated!!.runCount)
        assertEquals(2000L, updated.lastRunAt)
        assertTrue(store.delete(r.id))
        assertNull(store.get(r.id))
    }

    @Test
    fun `ActionParser parses run_routine, save_routine, list_routines, and delete_routine`() {
        val run = ActionParser.parseToolCall("run_routine", JSONObject().put("query", "Work Mode")) as? AgentAction.RunRoutine
        assertNotNull(run)
        assertEquals("Work Mode", run!!.query)

        val save = ActionParser.parseToolCall(
            "save_routine",
            JSONObject()
                .put("name", "Study")
                .put("triggers", JSONArray().put("وضع المذاكرة"))
                .put("steps", JSONArray().put(JSONObject().put("type", "open_app").put("arg1", "YouTube"))),
        ) as? AgentAction.SaveRoutine
        assertNotNull(save)
        assertEquals("Study", save!!.name)
        assertEquals(1, save.steps.size)

        assertTrue(ActionParser.parseToolCall("list_routines", JSONObject()) is AgentAction.ListRoutines)

        val del = ActionParser.parseToolCall("delete_routine", JSONObject().put("query", "Study")) as? AgentAction.DeleteRoutine
        assertNotNull(del)
        assertEquals("Study", del!!.query)
    }
}
