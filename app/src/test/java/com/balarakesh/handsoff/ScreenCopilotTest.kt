// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff

import com.balarakesh.handsoff.copilot.CopilotAction
import com.balarakesh.handsoff.copilot.CopilotEntityExtractor
import com.balarakesh.handsoff.copilot.CopilotPromptBuilder
import com.balarakesh.handsoff.copilot.CopilotScreenReader
import com.balarakesh.handsoff.copilot.CopilotTurn
import com.balarakesh.handsoff.copilot.EntityType
import com.balarakesh.handsoff.copilot.ReplyTone
import com.balarakesh.handsoff.copilot.ScreenSnapshot
import com.balarakesh.handsoff.providers.ProviderConfig
import com.balarakesh.handsoff.wake.WakeProfileStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenCopilotTest {

    @Test
    fun `defaults preserve voice assist and use simpler Hey HandsOff wake phrase`() {
        assertFalse(ProviderConfig().assistLaunchesSpotlight)
        assertEquals("Hey HandsOff", WakeProfileStore.DEFAULT_PHRASE)
    }

    @Test
    fun `shouldAttachScreenshot prefers Text-First for text-rich screens`() {
        val richChat = "Alice: Let's meet tomorrow at 10:30 AM at the office.\n".repeat(6)
        assertFalse(CopilotScreenReader.shouldAttachScreenshot(richChat))
        assertFalse(CopilotScreenReader.shouldAttachScreenshot(richChat, "summarize these messages"))

        // Explicit visual query forces Vision
        assertTrue(CopilotScreenReader.shouldAttachScreenshot(richChat, "describe the photo color"))
        assertTrue(CopilotScreenReader.shouldAttachScreenshot(richChat, "اوصف الصورة دي"))

        // Sparse screen falls back to Vision
        assertTrue(CopilotScreenReader.shouldAttachScreenshot("Gallery"))

        // WebView / email apps (Gmail) always attach Vision even when chrome text > 180 chars
        assertTrue(CopilotScreenReader.shouldAttachScreenshot(richChat, "", "com.google.android.gm"))
    }

    @Test
    fun `cleanDisplayText strips markdown symbols while keeping clean bullets`() {
        val raw = "### Summary\n- **Meeting**: tomorrow at `14:30`\n* Bring slides"
        val cleaned = CopilotPromptBuilder.cleanDisplayText(raw)
        assertFalse(cleaned.contains("###"))
        assertFalse(cleaned.contains("**"))
        assertFalse(cleaned.contains("`"))
        assertTrue(cleaned.contains("• Meeting: tomorrow at 14:30"))
        assertTrue(cleaned.contains("• Bring slides"))
    }

    @Test
    fun `parseExtractedFields parses Gmail label-value lines and flags URLs`() {
        val raw = """
            Sender :: Google <no-reply@google.com>
            Subject :: Security alert
            Date :: 2026-12-25 14:30
            Link :: https://myaccount.google.com/notifications
            Phone :: +20 100 123 4567
        """.trimIndent()
        val fields = CopilotPromptBuilder.parseExtractedFields(raw)
        assertEquals(5, fields.size)
        assertEquals("Sender", fields[0].label)
        assertEquals("Google <no-reply@google.com>", fields[0].value)
        assertFalse(fields[0].isUrl)
        assertTrue(fields.first { it.label == "Link" }.isUrl)
    }

    @Test
    fun `prompt builder handles all actions, reply tones, auto-translate, and history`() {
        val enSnap = ScreenSnapshot(
            packageName = "com.whatsapp",
            appLabel = "WhatsApp",
            readableText = "Hey Peter, are we still meeting at 4 PM today?",
            hasEditableField = true,
        )
        val arSnap = ScreenSnapshot(
            packageName = "com.whatsapp",
            appLabel = "WhatsApp",
            readableText = "أهلاً يا أحمد، الاجتماع بكرة الساعة 10 الصبح إن شاء الله",
            hasEditableField = true,
        )

        val sumSys = CopilotPromptBuilder.buildSystemPrompt(CopilotAction.SUMMARIZE, ReplyTone.FRIENDLY)
        assertTrue(sumSys.contains("spoken-friendly summary"))
        assertTrue(CopilotPromptBuilder.buildUserPrompt(CopilotAction.SUMMARIZE, enSnap).contains("WhatsApp"))

        // Auto-detect translation direction
        assertTrue(CopilotPromptBuilder.buildUserPrompt(CopilotAction.TRANSLATE, enSnap).contains("Arabic"))
        assertTrue(CopilotPromptBuilder.buildUserPrompt(CopilotAction.TRANSLATE, arSnap).contains("English"))

        // Reply tones enforce ready-to-send text only
        val proSys = CopilotPromptBuilder.buildSystemPrompt(CopilotAction.DRAFT_REPLY, ReplyTone.PROFESSIONAL)
        assertTrue(proSys.contains("professional"))
        assertTrue(proSys.contains("ONLY the reply text"))

        val shortUser = CopilotPromptBuilder.buildUserPrompt(CopilotAction.DRAFT_REPLY, enSnap, tone = ReplyTone.SHORT)
        assertTrue(shortUser.contains("short reply"))

        val extractUser = CopilotPromptBuilder.buildUserPrompt(CopilotAction.EXTRACT_DATA, enSnap)
        assertTrue(extractUser.contains("phone numbers"))

        val customUser = CopilotPromptBuilder.buildUserPrompt(
            action = CopilotAction.CUSTOM,
            snapshot = enSnap,
            customQuery = "What time is the meeting?",
            history = listOf(CopilotTurn("Who sent this?", "Someone asking about a meeting.")),
        )
        assertTrue(customUser.contains("Previous follow-up turns"))
        assertTrue(customUser.contains("What time is the meeting?"))
    }

    @Test
    fun `entity extractor extracts and deduplicates phones, emails, urls, and times`() {
        val text = """
            Call +20 100 123 4567 or +20 100 123 4567.
            Email peter@example.com or visit https://github.com/0PeterAdel/airpilot.
            Meeting on 2026-12-25 at 14:30.
        """.trimIndent()

        val entities = CopilotEntityExtractor.extract(text)
        assertEquals(1, entities.count { it.type == EntityType.PHONE })
        assertEquals(1, entities.count { it.type == EntityType.EMAIL })
        assertEquals(1, entities.count { it.type == EntityType.URL })
        assertTrue(entities.any { it.type == EntityType.DATE_TIME && it.value == "2026-12-25" })
        assertTrue(entities.any { it.type == EntityType.DATE_TIME && it.value == "14:30" })
        assertEquals("https://github.com/0PeterAdel/airpilot", entities.first { it.type == EntityType.URL }.value)
    }
}
