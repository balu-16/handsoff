// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff

import com.balarakesh.handsoff.agent.AgentAction
import com.balarakesh.handsoff.agent.AgentPlan
import com.balarakesh.handsoff.providers.GeminiVisionProvider
import com.balarakesh.handsoff.providers.ModelLatencyTracker
import com.balarakesh.handsoff.providers.ProviderConfig
import com.balarakesh.handsoff.providers.ProviderType
import com.balarakesh.handsoff.providers.ResilientVisionProvider
import com.balarakesh.handsoff.providers.SpeedProfile
import com.balarakesh.handsoff.providers.VisionProvider
import com.balarakesh.handsoff.providers.VisionProviderFactory
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.TimeUnit

class ModelLatencyAndSpeedProfileTest {
    @Test
    fun latencyTrackerAppliesCooldownAndPromotesFasterAlternative() {
        var now = 1_000L
        val tracker = ModelLatencyTracker(nowProvider = { now })

        // Cooldown puts failing primary behind healthy fallback until cooldown expires
        tracker.recordTransientFailure("m:primary", cooldownMs = 60_000L)
        assertTrue(tracker.isInCooldown("m:primary"))
        assertEquals(listOf("m:fallback", "m:primary"), tracker.rankCandidates(listOf("m:primary", "m:fallback")))

        now += 61_000L
        assertFalse(tracker.isInCooldown("m:primary"))
        assertEquals(listOf("m:primary", "m:fallback"), tracker.rankCandidates(listOf("m:primary", "m:fallback")))

        // Slow EWMA promotes faster measured fallback
        tracker.recordSuccess("m:primary", 7_500L)
        tracker.recordSuccess("m:fallback", 900L)
        assertEquals(listOf("m:fallback", "m:primary"), tracker.rankCandidates(listOf("m:primary", "m:fallback")))

        // All cooling down still returns all candidates in original order
        tracker.recordTransientFailure("m:primary", 10_000L)
        tracker.recordTransientFailure("m:fallback", 10_000L)
        assertEquals(listOf("m:primary", "m:fallback"), tracker.rankCandidates(listOf("m:primary", "m:fallback")))
    }

    @Test
    fun resilientProviderSkipsCooledPrimaryAcrossStepsButKeepsTestOrder() = runTest {
        var primaryCalls = 0
        val primary = object : VisionProvider {
            override val name = "gemini:busy"
            override suspend fun planStep(systemPrompt: String, userPrompt: String, screenshotJpeg: ByteArray?): AgentPlan {
                primaryCalls++
                throw IOException("Gemini HTTP 503: UNAVAILABLE")
            }
            override suspend fun generateText(systemPrompt: String, userPrompt: String, screenshotJpeg: ByteArray?, maxOutputTokens: Int): String {
                primaryCalls++
                throw IOException("Gemini HTTP 503: UNAVAILABLE")
            }
            override suspend fun testConnection() = Result.failure<String>(IOException("Gemini HTTP 503"))
        }
        val healthy = object : VisionProvider {
            override val name = "gemini:fast"
            override suspend fun planStep(systemPrompt: String, userPrompt: String, screenshotJpeg: ByteArray?) =
                AgentPlan(thought = "ok", actions = emptyList())
            override suspend fun generateText(systemPrompt: String, userPrompt: String, screenshotJpeg: ByteArray?, maxOutputTokens: Int) = "ok"
            override suspend fun testConnection() = Result.success("Connected (fast)")
        }

        val resilient = ResilientVisionProvider(listOf(primary, healthy))
        resilient.planStep("sys", "step1", null)
        resilient.planStep("sys", "step2", null)
        // Circuit breaker prevents calling busy primary again on step 2
        assertEquals(1, primaryCalls)
        // testConnection still checks primary first and reports fallback status honestly
        assertTrue(resilient.testConnection().getOrThrow().contains("fallback works"))
    }

    @Test
    fun geminiVisionSendsMediaResolutionOnlyWithImageAndStripsOn400() = runTest {
        val server = MockWebServer()
        val okBody = """{"candidates":[{"content":{"parts":[{"text":"{\"thought\":\"ok\",\"actions\":[{\"action\":\"press_home\"}]}"}]}}]}"""
        server.enqueue(MockResponse().setResponseCode(400).setBody("Unknown name mediaResolution"))
        server.enqueue(MockResponse().setResponseCode(200).setBody(okBody))
        server.enqueue(MockResponse().setResponseCode(200).setBody(okBody))
        server.start()
        try {
            val baseUrl = server.url("/v1beta").toString().trimEnd('/')
            val provider = GeminiVisionProvider("gemini-3.5-flash-lite", "k", baseUrl, mediaResolution = "MEDIA_RESOLUTION_LOW")

            // With image: sends mediaResolution, strips & retries on HTTP 400
            val p1 = provider.planStep("sys", "u1", byteArrayOf(1, 2, 3))
            assertEquals(listOf(AgentAction.PressKey("home")), p1.actions)
            val req1 = JSONObject(server.takeRequest().body.readUtf8())
            assertEquals("MEDIA_RESOLUTION_LOW", req1.getJSONObject("generationConfig").getString("mediaResolution"))
            val req2 = JSONObject(server.takeRequest().body.readUtf8())
            assertFalse(req2.getJSONObject("generationConfig").has("mediaResolution"))

            // Text-First (null screenshot): omits mediaResolution
            provider.planStep("sys", "u2", null)
            val req3 = JSONObject(server.takeRequest().body.readUtf8())
            assertFalse(req3.getJSONObject("generationConfig").has("mediaResolution"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun speedProfileRoundTripsAndDefaultsToAuto() {
        assertEquals(SpeedProfile.AUTO, ProviderConfig().speedProfile)
        assertEquals(SpeedProfile.TURBO, SpeedProfile.fromId("turbo"))
        assertEquals(SpeedProfile.DATA_SAVER, SpeedProfile.fromId("data_saver"))
        assertEquals(SpeedProfile.AUTO, SpeedProfile.fromId("unknown"))
    }

    @Test
    fun benchmarkFastestReturnsLowerLatencyModelFirst() = runTest {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = """{"candidates":[{"content":{"parts":[{"text":"OK"}]}}]}"""
                return if (request.path?.contains("slow-model") == true) {
                    MockResponse().setResponseCode(200).setBody(body).setBodyDelay(220, TimeUnit.MILLISECONDS)
                } else {
                    MockResponse().setResponseCode(200).setBody(body)
                }
            }
        }
        server.start()
        try {
            val cfg = ProviderConfig(
                providerType = ProviderType.GEMINI,
                baseUrl = server.url("/v1beta").toString().trimEnd('/'),
                visionModel = "slow-model",
                fallbackModels = listOf("fast-model"),
                apiKey = "test-key",
            )
            val ranked = VisionProviderFactory.benchmarkFastest(cfg, maxCandidates = 2)
            assertEquals(2, ranked.size)
            assertEquals("fast-model", ranked.first().first)
        } finally {
            server.shutdown()
        }
    }
}
