// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff

import com.balarakesh.handsoff.agent.AgentPlan
import com.balarakesh.handsoff.providers.ModelCatalog
import com.balarakesh.handsoff.providers.OpenRouterOAuth
import com.balarakesh.handsoff.providers.Pkce
import com.balarakesh.handsoff.providers.ProviderType
import com.balarakesh.handsoff.providers.ResilientVisionProvider
import com.balarakesh.handsoff.providers.SmartModelSelector
import com.balarakesh.handsoff.providers.VisionProvider
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64

class OpenRouterOAuthAndModelsTest {
    @Test
    fun pkceProducesValidS256Challenge() {
        val pair = Pkce.generate()
        assertTrue(pair.verifier.length >= 43)
        assertNotEquals(pair.verifier, pair.challenge)
        val expected = Base64.getUrlEncoder().withoutPadding().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(pair.verifier.toByteArray(Charsets.US_ASCII)),
        )
        assertEquals(expected, pair.challenge)
    }

    @Test
    fun parsesOAuthCallbackAndIgnoresWrongNonce() {
        val ok = OpenRouterOAuth.parseCallback("GET /handsoff/oauth/n123?code=abc_xyz HTTP/1.1", "n123")
        assertEquals(OpenRouterOAuth.CallbackResult.Code("abc_xyz"), ok)

        val err = OpenRouterOAuth.parseCallback("GET /handsoff/oauth/n123?error=access_denied HTTP/1.1", "n123")
        assertEquals(OpenRouterOAuth.CallbackResult.Error("access_denied"), err)

        val wrong = OpenRouterOAuth.parseCallback("GET /handsoff/oauth/other?code=abc HTTP/1.1", "n123")
        assertEquals(OpenRouterOAuth.CallbackResult.Ignore, wrong)

        val favicon = OpenRouterOAuth.parseCallback("GET /favicon.ico HTTP/1.1", "n123")
        assertEquals(OpenRouterOAuth.CallbackResult.Ignore, favicon)
    }

    @Test
    fun exchangesAuthorizationCodeAgainstOpenRouterEndpoint() = runTest {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"key":"sk-or-test-123456"}"""))
        server.start()
        try {
            val client = OpenRouterOAuth(authBase = server.url("").toString().trimEnd('/'))
            val key = client.exchange("code_abc", "verifier_xyz")
            assertEquals("sk-or-test-123456", key)
            val req = server.takeRequest()
            assertEquals("/api/v1/auth/keys", req.path)
            val body = req.body.readUtf8()
            assertTrue(body.contains("code_abc"))
            assertTrue(body.contains("verifier_xyz"))
            assertTrue(body.contains("S256"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun smartModelSelectorPicksFastVisionThinkingAndLive() {
        val catalog = ModelCatalog.CatalogResult(
            visionModels = listOf(
                ModelCatalog.ModelItem("gemini-3.5-pro"),
                ModelCatalog.ModelItem("gemini-3.5-flash"),
                ModelCatalog.ModelItem("gemini-3.5-flash-lite"),
                ModelCatalog.ModelItem("gemini-embedding-001"),
            ),
            liveModels = listOf(
                ModelCatalog.ModelItem("gemini-2.5-flash-native-audio-preview-12-2025"),
                ModelCatalog.ModelItem("gemini-live-1"),
            ),
        )
        val picked = SmartModelSelector.select(ProviderType.GEMINI, catalog)
        assertEquals("gemini-3.5-flash-lite", picked.vision)
        assertEquals("gemini-3.5-pro", picked.thinking)
        assertEquals("gemini-2.5-flash-native-audio-preview-12-2025", picked.live)
        assertTrue(picked.fallbacks.contains("gemini-3.5-flash"))
        assertFalse(picked.fallbacks.contains("gemini-embedding-001"))
    }

    @Test
    fun smartModelSelectorPrefersConversationalLiveOverTranslateAndExcludesNanoBanana() {
        val catalog = ModelCatalog.CatalogResult(
            visionModels = listOf(
                ModelCatalog.ModelItem("nano-banana-pro-preview"),
                ModelCatalog.ModelItem("gemini-3.1-flash-image"),
                ModelCatalog.ModelItem("gemini-3.5-transcribe"),
                ModelCatalog.ModelItem("gemini-robotics-er-2-preview"),
                ModelCatalog.ModelItem("gemini-3.5-flash-lite"),
                ModelCatalog.ModelItem("gemini-3.8-flash"),
            ),
            liveModels = listOf(
                ModelCatalog.ModelItem("gemini-4-live-translate"),
                ModelCatalog.ModelItem("gemini-3.5-transcribe-live"),
                ModelCatalog.ModelItem("gemini-4-live"),
                ModelCatalog.ModelItem("gemini-2.5-flash-native-audio-latest"),
            ),
        )
        val picked = SmartModelSelector.select(ProviderType.GEMINI, catalog)
        assertEquals("gemini-3.5-flash-lite", picked.vision)
        assertEquals("gemini-4-live", picked.live)
        assertFalse(picked.fallbacks.any { "nano-banana" in it || "image" in it || "transcrib" in it })
    }

    @Test
    fun smartModelSelectorPrefersFreeOpenRouterVisionModels() {
        val catalog = ModelCatalog.CatalogResult(
            visionModels = listOf(
                ModelCatalog.ModelItem("openai/gpt-4o", free = false),
                ModelCatalog.ModelItem("google/gemma-4-26b-a4b-it:free", free = true),
                ModelCatalog.ModelItem("openrouter/free", free = true),
            ),
        )
        val picked = SmartModelSelector.select(ProviderType.OPENROUTER, catalog)
        assertEquals("google/gemma-4-26b-a4b-it:free", picked.vision)
    }

    @Test
    fun resilientProviderFallsBackOn503AndSurfaces401() = runTest {
        val busy = object : VisionProvider {
            override val name = "gemini:busy"
            override suspend fun planStep(systemPrompt: String, userPrompt: String, screenshotJpeg: ByteArray?) =
                throw IOException("Gemini HTTP 503: UNAVAILABLE")
            override suspend fun generateText(systemPrompt: String, userPrompt: String, screenshotJpeg: ByteArray?, maxOutputTokens: Int): String =
                throw IOException("Gemini HTTP 503: UNAVAILABLE")
            override suspend fun testConnection() = Result.failure<String>(IOException("Gemini HTTP 503"))
        }
        val healthy = object : VisionProvider {
            override val name = "gemini:healthy"
            override suspend fun planStep(systemPrompt: String, userPrompt: String, screenshotJpeg: ByteArray?) =
                AgentPlan(thought = "ok", actions = emptyList())
            override suspend fun generateText(systemPrompt: String, userPrompt: String, screenshotJpeg: ByteArray?, maxOutputTokens: Int) = "ok"
            override suspend fun testConnection() = Result.success("Connected (healthy)")
        }
        val switched = mutableListOf<String>()
        val resilient = ResilientVisionProvider(listOf(busy, healthy)) { from, to, _ ->
            switched += "$from->$to"
        }
        val plan = resilient.planStep("sys", "user", null)
        assertEquals("ok", plan.thought)
        assertEquals(listOf("gemini:busy->gemini:healthy"), switched)
        assertTrue(resilient.testConnection().getOrThrow().contains("fallback works"))

        val badKey = object : VisionProvider {
            override val name = "gemini:bad"
            override suspend fun planStep(systemPrompt: String, userPrompt: String, screenshotJpeg: ByteArray?) =
                throw IOException("Gemini HTTP 401: INVALID_API_KEY")
            override suspend fun generateText(systemPrompt: String, userPrompt: String, screenshotJpeg: ByteArray?, maxOutputTokens: Int): String =
                throw IOException("Gemini HTTP 401: INVALID_API_KEY")
            override suspend fun testConnection() = Result.failure<String>(IOException("Gemini HTTP 401"))
        }
        val failFast = ResilientVisionProvider(listOf(badKey, healthy))
        assertTrue(failFast.testConnection().isFailure)
    }
}
