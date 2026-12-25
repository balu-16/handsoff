// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff

import com.balarakesh.handsoff.providers.ProviderConfig
import com.balarakesh.handsoff.providers.ProviderType
import com.balarakesh.handsoff.providers.SessionMode
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class ProviderConfigTest {
    @Test
    fun allowsHttpsAndLocalPrivateHttpEndpoints() {
        ProviderConfig.validateBaseUrl("https://generativelanguage.googleapis.com/v1beta")
        ProviderConfig.validateBaseUrl("http://127.0.0.1:11434/v1")
        ProviderConfig.validateBaseUrl("http://192.168.1.42:11434/v1")
        ProviderConfig.validateBaseUrl("http://10.0.0.5:1234/v1")
    }

    @Test
    fun rejectsCleartextRemoteHttpAndEmbeddedCredentials() {
        assertThrows(IllegalArgumentException::class.java) {
            ProviderConfig.validateBaseUrl("http://api.example.com/v1")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ProviderConfig.validateBaseUrl("https://user:pass@api.example.com/v1")
        }
    }

    @Test
    fun validatesOllamaWithoutApiKeyAndRequiresKeyForGemini() {
        val ollama = ProviderConfig(
            mode = SessionMode.SMART_VISION,
            providerType = ProviderType.OLLAMA,
            baseUrl = "http://192.168.1.50:11434/v1",
            visionModel = "qwen2.5vl:7b",
            apiKey = "",
        )
        assertNull(ollama.validateForMode(SessionMode.SMART_VISION))

        val geminiMissingKey = ProviderConfig(
            mode = SessionMode.GEMINI_LIVE,
            providerType = ProviderType.GEMINI,
            apiKey = "",
            geminiApiKey = "",
        )
        assertNotNull(geminiMissingKey.validateForMode(SessionMode.GEMINI_LIVE))
    }

    @Test
    fun defaultsToGeminiLiveAndSharesAiStudioKeyWithMasking() {
        val defaultCfg = ProviderConfig()
        org.junit.Assert.assertEquals(SessionMode.GEMINI_LIVE, defaultCfg.mode)
        org.junit.Assert.assertFalse(defaultCfg.useAnswerCard)
        org.junit.Assert.assertFalse(defaultCfg.stayInCurrentApp)

        val shared = ProviderConfig(
            providerType = ProviderType.OPENROUTER,
            apiKey = "sk-or-test-123456",
            geminiApiKey = "AIzaSyAbcdef1234567890",
        )
        org.junit.Assert.assertEquals("AIzaSyAbcdef1234567890", shared.effectiveGeminiLiveKey())
        org.junit.Assert.assertEquals("AIzaS••••7890", ProviderConfig.maskKey("AIzaSyAbcdef1234567890"))
        org.junit.Assert.assertEquals("••••", ProviderConfig.maskKey("short"))
        org.junit.Assert.assertEquals("", ProviderConfig.maskKey("  "))
    }
}
