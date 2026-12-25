// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff

import com.balarakesh.handsoff.agent.PromptBuilder
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptBuilderTest {

    @Test
    fun `both system prompts enforce Action-First rule ahead of playbook`() {
        val smart = PromptBuilder.SMART_VISION_SYSTEM_PROMPT
        val live = PromptBuilder.GEMINI_LIVE_SYSTEM_PROMPT

        for (prompt in listOf(smart, live)) {
            assertTrue(prompt.contains("ACTION-FIRST & ULTRA-CONCISE"))
            assertTrue(prompt.contains("2–6 words max"))
            assertTrue(prompt.contains("NEVER narrate"))
            assertTrue(prompt.contains("ZERO-HALLUCINATION & VISUAL GROUNDING"))
            assertTrue(prompt.contains("Offer-to-Act Rule"))
            assertTrue(prompt.contains("NEVER"))
            assertTrue(prompt.indexOf("ACTION-FIRST") < prompt.indexOf("Android Navigation Playbook"))
            assertTrue(prompt.contains("open_app"))
        }
    }

    @Test
    fun `both system prompts preserve high-risk confirmation and prompt-injection safety rules`() {
        for (prompt in listOf(PromptBuilder.SMART_VISION_SYSTEM_PROMPT, PromptBuilder.GEMINI_LIVE_SYSTEM_PROMPT)) {
            val lower = prompt.lowercase()
            assertTrue(lower.contains("send"))
            assertTrue(lower.contains("delete"))
            assertTrue(lower.contains("pay"))
            assertTrue(lower.contains("untrusted data"))
        }
    }

    @Test
    fun `buildTurnPrompt includes optional hints and truncates history cleanly`() {
        val history = (1..12).map { "step-$it" }
        val built = PromptBuilder.buildTurnPrompt(
            task = "Open Wi-Fi settings",
            step = 2,
            maxSteps = 10,
            activeApp = "com.android.settings",
            uiTable = "#1 Wi-Fi",
            history = history,
            memoryBlock = "[MEMORY]\nprefers fast mode",
            loopWarning = "Screen unchanged twice",
            appSkill = "Tap Search icon first",
            lowBandwidthHint = true,
        )

        assertTrue(built.contains("[MEMORY]"))
        assertTrue(built.contains("App skill hint: Tap Search icon first"))
        assertTrue(built.contains("Low-bandwidth fast path"))
        assertTrue(built.contains("WARNING: Screen unchanged twice"))
        assertFalse(built.contains("- step-1\n"))
        assertTrue(built.contains("- step-12"))
    }

    @Test
    fun `both system prompts include HandsOff creator identity repo links and memory tools`() {
        for (prompt in listOf(PromptBuilder.SMART_VISION_SYSTEM_PROMPT, PromptBuilder.GEMINI_LIVE_SYSTEM_PROMPT)) {
            assertTrue(prompt.contains(PromptBuilder.CREATOR_NAME))
            assertTrue(prompt.contains(PromptBuilder.GITHUB_PROFILE_URL))
            assertTrue(prompt.contains(PromptBuilder.REPO_URL))
            assertTrue(prompt.contains(PromptBuilder.WEBSITE_URL))
            assertTrue(prompt.contains("save_memory"))
            assertTrue(prompt.contains("recall_memory"))
            assertTrue(prompt.contains("forget_memory"))
            assertTrue(prompt.contains("zero-prompt"))
            assertTrue(prompt.contains("personal rebrand based on **AirPilot**"))
            assertTrue(prompt.contains("genuine pride"))
        }
    }

    @Test
    fun `buildRuntimeContextBlock renders live device and provider metadata`() {
        val block = PromptBuilder.buildRuntimeContextBlock(
            PromptBuilder.RuntimeContext(
                appVersion = "1.3.0",
                androidRelease = "15",
                sdkInt = 35,
                deviceModel = "Xiaomi 14",
                captureMode = "Zero-Prompt Accessibility Capture",
                providerName = "Google Gemini",
                modelName = "gemini-live-1",
                speedProfile = "Auto (Recommended)",
                memoryEnabled = true,
            ),
        )
        assertTrue(block.contains("HandsOff v1.3.0"))
        assertTrue(block.contains("Android 15 (API 35)"))
        assertTrue(block.contains("Xiaomi 14"))
        assertTrue(block.contains("Zero-Prompt Accessibility Capture"))
        assertTrue(block.contains("Google Gemini · gemini-live-1"))
        assertTrue(block.contains("ENABLED"))
    }
}
