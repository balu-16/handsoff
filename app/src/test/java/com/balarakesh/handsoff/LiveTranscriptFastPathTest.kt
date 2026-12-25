// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff

import com.balarakesh.handsoff.agent.AgentAction
import com.balarakesh.handsoff.agent.LiveTranscriptFastPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveTranscriptFastPathTest {

    @Test
    fun `buffers incremental Arabic chunks and matches OpenApp`() {
        var now = 1_000L
        val fastPath = LiveTranscriptFastPath { now }
        assertEquals("افتح", fastPath.appendChunk("افتح", isFinal = false))
        val full = fastPath.appendChunk("واتساب", isFinal = false)
        assertEquals("افتح واتساب", full)

        val action = fastPath.tryMatchCandidate(full, isFinal = false)
        assertTrue(action is AgentAction.OpenApp)
        assertEquals("واتساب", (action as AgentAction.OpenApp).query)
    }

    @Test
    fun `replaces cumulative transcript chunks without duplication`() {
        val fastPath = LiveTranscriptFastPath { 2_000L }
        assertEquals("open", fastPath.appendChunk("open", isFinal = false))
        assertEquals("open youtube", fastPath.appendChunk("open youtube", isFinal = true))
        val action = fastPath.tryMatchCandidate("open youtube", isFinal = true)
        assertTrue(action is AgentAction.OpenApp)
        assertEquals("youtube", (action as AgentAction.OpenApp).query)
    }

    @Test
    fun `rejects multi-step sentences and leaves them to Gemini`() {
        val fastPath = LiveTranscriptFastPath { 3_000L }
        assertNull(fastPath.tryMatchCandidate("افتح واتساب وابعت رسالة لأحمد", isFinal = true))
        assertNull(fastPath.tryMatchCandidate("open WhatsApp and send hello", isFinal = true))
    }

    @Test
    fun `defers SearchInApp and WebSearch until utterance is final`() {
        val fastPath = LiveTranscriptFastPath { 4_000L }
        assertNull(fastPath.tryMatchCandidate("search for Cairo weather", isFinal = false))
        val finalSearch = fastPath.tryMatchCandidate("search for Cairo weather", isFinal = true)
        assertTrue(finalSearch is AgentAction.WebSearch)

        assertNull(fastPath.tryMatchCandidate("ابحث في يوتيوب عن قرآن", isFinal = false))
        val finalYt = fastPath.tryMatchCandidate("ابحث في يوتيوب عن قرآن", isFinal = true)
        assertTrue(finalYt is AgentAction.SearchInApp)
    }

    @Test
    fun `enforces cooldown deduplication across Arabic and English aliases`() {
        var now = 10_000L
        val fastPath = LiveTranscriptFastPath { now }
        val first = fastPath.tryMatchCandidate("افتح واتساب", isFinal = false)
        assertNotNull(first)

        // Same canonical package within cooldown window -> skipped
        now += 800L
        assertNull(fastPath.tryMatchCandidate("open WhatsApp", isFinal = true))

        // After cooldown expires -> allowed again
        now += LiveTranscriptFastPath.COOLDOWN_MS
        assertNotNull(fastPath.tryMatchCandidate("open WhatsApp", isFinal = true))
    }

    @Test
    fun `canonicalKey unifies Arabic and English fast-path app commands`() {
        assertEquals(
            LiveTranscriptFastPath.canonicalKey(AgentAction.OpenApp("واتساب")),
            LiveTranscriptFastPath.canonicalKey(AgentAction.OpenApp("WhatsApp")),
        )
        assertEquals(
            LiveTranscriptFastPath.canonicalKey(AgentAction.OpenApp("يوتيوب")),
            LiveTranscriptFastPath.canonicalKey(AgentAction.OpenApp("YouTube")),
        )
    }

    @Test
    fun `defers scroll until final and distinguishes repeat count in canonicalKey`() {
        val fastPath = LiveTranscriptFastPath { 5_000L }
        assertNull(fastPath.tryMatchCandidate("اسكرول", isFinal = false))
        val scroll5 = fastPath.tryMatchCandidate("اسكرول 5 مرات", isFinal = true) as AgentAction.Swipe
        assertEquals(5, scroll5.count)

        val k1 = LiveTranscriptFastPath.canonicalKey(AgentAction.Swipe(500.0, 740.0, 500.0, 260.0, 220L, count = 1))
        val k5 = LiveTranscriptFastPath.canonicalKey(AgentAction.Swipe(500.0, 740.0, 500.0, 260.0, 220L, count = 5))
        assertTrue("Expected distinct keys for count=1 vs count=5", k1 != k5)
    }
}
