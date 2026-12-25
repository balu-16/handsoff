// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff

import com.balarakesh.handsoff.agent.AgentAction
import com.balarakesh.handsoff.providers.GeminiLiveTransport
import com.balarakesh.handsoff.providers.GeminiVisionProvider
import com.balarakesh.handsoff.providers.ModelCatalog
import com.balarakesh.handsoff.providers.OpenAICompatibleVisionProvider
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VisionProvidersTest {
    @Test
    fun geminiVisionProviderParsesActionsAndSendsHeaderKey() = runTest {
        val server = MockWebServer()
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "candidates": [
                    {
                      "content": {
                        "parts": [
                          {"text": "{\"thought\":\"Tap button 2\",\"actions\":[{\"action\":\"tap_element\",\"element_id\":2}]}"}
                        ]
                      }
                    }
                  ]
                }
                """.trimIndent(),
            ),
        )
        server.start()
        try {
            val baseUrl = server.url("/v1beta").toString().trimEnd('/')
            val provider = GeminiVisionProvider("gemini-2.5-flash", "test-secret-key", baseUrl)
            val plan = provider.planStep("sys", "user", byteArrayOf(1, 2, 3))
            assertEquals(listOf(AgentAction.TapElement(2)), plan.actions)

            val recorded = server.takeRequest()
            assertEquals("test-secret-key", recorded.getHeader("x-goog-api-key"))
            assertTrue(recorded.path!!.contains("/models/gemini-2.5-flash:generateContent"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun openAiCompatibleProviderWorksKeylessForOllama() = runTest {
        val server = MockWebServer()
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "choices": [
                    {
                      "message": {
                        "content": "{\"thought\":\"Done\",\"actions\":[{\"action\":\"done\",\"summary\":\"All set\"}]}"
                      }
                    }
                  ]
                }
                """.trimIndent(),
            ),
        )
        server.start()
        try {
            val baseUrl = server.url("/v1").toString().trimEnd('/')
            val provider = OpenAICompatibleVisionProvider("ollama", "qwen2.5vl:7b", "", baseUrl)
            val plan = provider.planStep("sys", "user", null)
            assertEquals(listOf(AgentAction.Done("All set")), plan.actions)

            val recorded = server.takeRequest()
            assertEquals(null, recorded.getHeader("Authorization"))
            assertEquals("/v1/chat/completions", recorded.path)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun geminiErrorRedactsApiKey() = runTest {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(403).setBody("Invalid key: super-secret-123"))
        server.start()
        try {
            val provider = GeminiVisionProvider("gemini-2.5-flash", "super-secret-123", server.url("/v1beta").toString().trimEnd('/'))
            val res = provider.testConnection()
            assertTrue(res.isFailure)
            val msg = res.exceptionOrNull()?.message.orEmpty()
            assertFalse(msg.contains("super-secret-123"))
            assertTrue(msg.contains("[REDACTED]"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun geminiLiveTransportBuildsWsUrlAndDispatchesToolCalls() {
        val wsUrl = GeminiLiveTransport.buildWsUrl("https://generativelanguage.googleapis.com/v1beta")
        assertEquals(
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent",
            wsUrl,
        )

        var readyCalled = false
        var calledTool = ""
        val transport = GeminiLiveTransport(
            model = "gemini-2.5-flash-native-audio-preview-12-2025",
            apiKey = "fake",
            callbacks = object : GeminiLiveTransport.Callbacks {
                override fun onReady() { readyCalled = true }
                override fun onAudioOut(pcm24k: ByteArray) = Unit
                override fun onTranscript(text: String) = Unit
                override fun onInterrupted() = Unit
                override fun onToolCall(callId: String, name: String, args: JSONObject) { calledTool = "$callId:$name" }
                override fun onError(message: String) = Unit
                override fun onClosed() = Unit
            },
        )
        transport.handleServerMessage("""{"setupComplete":{}}""")
        assertTrue(readyCalled)
        transport.handleServerMessage(
            """{"toolCall":{"functionCalls":[{"id":"c1","name":"press_home","args":{}}]}}""",
        )
        assertEquals("c1:press_home", calledTool)
        transport.close()
    }

    @Test
    fun geminiThinkingBudgetGivesHeadroomForThinkingModels() {
        val t4 = GeminiVisionProvider.defaultThinking("gemini-4-hydrogen")
        assertEquals("low", t4?.optString("thinkingLevel"))
        assertTrue(GeminiVisionProvider.outputBudget(64, t4) >= 2048)

        val t38 = GeminiVisionProvider.defaultThinking("gemini-3.8-flash")
        assertEquals("low", t38?.optString("thinkingLevel"))
        assertTrue(GeminiVisionProvider.outputBudget(64, t38) >= 2048)

        val t35 = GeminiVisionProvider.defaultThinking("gemini-3.5-flash-lite")
        assertEquals("minimal", t35?.optString("thinkingLevel"))
        assertEquals(64, GeminiVisionProvider.outputBudget(64, t35))
    }

    @Test
    fun modelCatalogSplitsGeminiVisionAndLiveAndPrioritizesOpenRouterFree() {
        val geminiJson = JSONObject(
            """
            {
              "models": [
                {"name": "models/gemini-4-hydrogen", "displayName": "Gemini 4 Hydrogen", "supportedGenerationMethods": ["generateContent"]},
                {"name": "models/gemini-live-1", "displayName": "Gemini Live 1", "supportedGenerationMethods": ["bidiGenerateContent"]},
                {"name": "models/text-embedding-004", "displayName": "Embed", "supportedGenerationMethods": ["embedContent"]}
              ]
            }
            """.trimIndent(),
        )
        val gRes = ModelCatalog.parseGeminiModels(geminiJson)
        assertEquals(listOf("gemini-4-hydrogen"), gRes.visionModels.map { it.id })
        assertEquals(listOf("gemini-live-1"), gRes.liveModels.map { it.id })

        val orJson = JSONObject(
            """
            {
              "data": [
                {"id": "anthropic/claude-haiku-5.5", "architecture": {"input_modalities": ["text", "image"]}, "pricing": {"prompt": "0.0001", "completion": "0.0002"}},
                {"id": "google/gemma-4-26b-a4b-it:free", "architecture": {"input_modalities": ["text", "image"]}, "pricing": {"prompt": "0", "completion": "0"}},
                {"id": "text-only/model:free", "architecture": {"input_modalities": ["text"]}, "pricing": {"prompt": "0", "completion": "0"}}
              ]
            }
            """.trimIndent(),
        )
        val orRes = ModelCatalog.parseOpenRouterModels(orJson)
        assertEquals(2, orRes.visionModels.size)
        assertEquals("google/gemma-4-26b-a4b-it:free", orRes.visionModels[0].id)
        assertTrue(orRes.visionModels[0].displayLabel.startsWith("[FREE]"))
    }
}
