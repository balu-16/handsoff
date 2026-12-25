// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff

import com.balarakesh.handsoff.capture.AudioStreamer
import com.balarakesh.handsoff.capture.ScreenCapturer
import com.balarakesh.handsoff.providers.GeminiLiveTransport
import com.balarakesh.handsoff.providers.NetworkQualityMonitor
import com.balarakesh.handsoff.providers.NetworkTier
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FramePipelineAndBackpressureTest {
    @Test
    fun screenCapturerScalesDefault900AndLowBandwidth512WithEvenDims() {
        val (dw, dh) = ScreenCapturer.scaledDimensions(1080, 2400)
        assertEquals(900, dh)
        assertEquals(0, dw % 2)
        assertEquals(0, dh % 2)

        val (lw, lh) = ScreenCapturer.scaledDimensions(1080, 2400, ScreenCapturer.LOW_BANDWIDTH_MAX_EDGE)
        assertEquals(512, lh)
        assertEquals(0, lw % 2)
        assertTrue(lw < dw)
    }

    @Test
    fun lumaSignatureDetectsStaticVsChangedFrames() {
        val width = 16
        val height = 16
        val pixelStride = 4
        val rowStride = width * pixelStride
        val dark = ByteArray(rowStride * height) { 20.toByte() }
        val darkCopy = dark.copyOf()
        val bright = ByteArray(rowStride * height) { 200.toByte() }

        val sigDark = ScreenCapturer.sampleLumaSignature(dark, width, height, rowStride, pixelStride)
        val sigDarkCopy = ScreenCapturer.sampleLumaSignature(darkCopy, width, height, rowStride, pixelStride)
        val sigBright = ScreenCapturer.sampleLumaSignature(bright, width, height, rowStride, pixelStride)

        assertEquals(0.0f, ScreenCapturer.lumaDiffRatio(sigDark, sigDarkCopy), 0.0001f)
        assertTrue(ScreenCapturer.lumaDiffRatio(sigDark, sigBright) > ScreenCapturer.CHANGE_DIFF_THRESHOLD)

        val h1 = ScreenCapturer.lumaSignatureHash(sigDark)
        val h2 = ScreenCapturer.lumaSignatureHash(sigDarkCopy)
        val h3 = ScreenCapturer.lumaSignatureHash(sigBright)
        assertNotEquals(0L, h1)
        assertEquals(h1, h2)
        assertNotEquals(h1, h3)
    }

    @Test
    fun networkQualityMonitorClassifiesAndTracksRttAndQueuePressure() {
        assertEquals(NetworkTier.FAST, NetworkQualityMonitor.classify(20_000, true, 0L, 400L))
        assertEquals(NetworkTier.MODERATE, NetworkQualityMonitor.classify(20_000, true, 24_000L, 400L))
        assertEquals(NetworkTier.MODERATE, NetworkQualityMonitor.classify(20_000, true, 0L, 1_800L))
        assertEquals(NetworkTier.MODERATE, NetworkQualityMonitor.classify(4_000, false, 0L, 500L))
        assertEquals(NetworkTier.SLOW, NetworkQualityMonitor.classify(20_000, true, 48_000L, 400L))
        assertEquals(NetworkTier.SLOW, NetworkQualityMonitor.classify(20_000, true, 0L, 3_600L))
        assertEquals(NetworkTier.SLOW, NetworkQualityMonitor.classify(1_000, true, 0L, 400L))

        val monitor = NetworkQualityMonitor()
        assertEquals(NetworkTier.FAST, monitor.currentTier())
        monitor.recordQueueBytes(60_000L)
        assertTrue(monitor.isSlowNetwork())
        monitor.recordQueueBytes(0L)
        assertEquals(NetworkTier.FAST, monitor.currentTier())
        monitor.recordRtt(4_000L)
        assertEquals(4_000L, monitor.rttEwmaMs())
        assertEquals(NetworkTier.SLOW, monitor.currentTier())
    }

    fun audioStreamerUses40msPcm16Chunks() {
        // 16,000 samples/sec * 2 bytes/sample * 0.04s = 1280 bytes
        assertEquals(1280, AudioStreamer.CHUNK_BYTES)
    }

    @Test
    fun geminiLiveSetupIncludesLatencyTuningAndOmitsOnMinimalFallback() {
        val tuned = GeminiLiveTransport.buildSetupPayload(
            model = "gemini-live-1",
            includeLatencyTuning = true,
        ).getJSONObject("setup")

        assertEquals(
            "MEDIA_RESOLUTION_LOW",
            tuned.getJSONObject("generationConfig").getString("mediaResolution"),
        )
        val compression = tuned.getJSONObject("contextWindowCompression")
        assertEquals(24000, compression.getInt("triggerTokens"))
        assertEquals(12000, compression.getJSONObject("slidingWindow").getInt("targetTokens"))

        val vad = tuned.getJSONObject("realtimeInputConfig").getJSONObject("automaticActivityDetection")
        assertEquals(1200, vad.getInt("silenceDurationMs"))
        assertEquals("END_SENSITIVITY_LOW", vad.getString("endOfSpeechSensitivity"))
        assertEquals("START_SENSITIVITY_LOW", vad.getString("startOfSpeechSensitivity"))

        val minimal = GeminiLiveTransport.buildSetupPayload(
            model = "gemini-live-1",
            includeLatencyTuning = false,
        ).getJSONObject("setup")

        assertFalse(minimal.getJSONObject("generationConfig").has("mediaResolution"))
        assertFalse(minimal.getJSONObject("contextWindowCompression").has("triggerTokens"))
        assertFalse(minimal.getJSONObject("realtimeInputConfig").has("automaticActivityDetection"))
    }

    @Test
    fun geminiLiveSetupOmitsSpeechConfigInTunedAndMinimalModes() {
        val tuned = GeminiLiveTransport.buildSetupPayload(
            model = "gemini-live-1",
            includeLatencyTuning = true,
        ).getJSONObject("setup").getJSONObject("generationConfig")
        assertFalse(tuned.has("speechConfig"))

        val minimal = GeminiLiveTransport.buildSetupPayload(
            model = "gemini-live-1",
            includeLatencyTuning = false,
        ).getJSONObject("setup").getJSONObject("generationConfig")
        assertFalse(minimal.has("speechConfig"))
    }

    @Test
    fun shouldSendFrameEnforcesBackpressureSlowNetAndDuplicateSkipping() {
        // First frame allowed
        assertTrue(
            GeminiLiveTransport.shouldSendFrame(
                nowMs = 2_000L,
                lastFrameAtMs = 0L,
                force = false,
                queueSizeBytes = 0L,
                networkTier = NetworkTier.FAST,
                visualHash = 111L,
                lastSentVisualHash = 0L,
                uiFingerprint = "a",
                lastSentUiFingerprint = "",
            ),
        )
        // Unchanged idle frame skipped
        assertFalse(
            GeminiLiveTransport.shouldSendFrame(
                nowMs = 5_000L,
                lastFrameAtMs = 2_000L,
                force = false,
                queueSizeBytes = 0L,
                networkTier = NetworkTier.FAST,
                visualHash = 111L,
                lastSentVisualHash = 111L,
                uiFingerprint = "a",
                lastSentUiFingerprint = "a",
            ),
        )
        // Changed idle frame allowed after 1000ms
        assertTrue(
            GeminiLiveTransport.shouldSendFrame(
                nowMs = 3_100L,
                lastFrameAtMs = 2_000L,
                force = false,
                queueSizeBytes = 0L,
                networkTier = NetworkTier.FAST,
                visualHash = 222L,
                lastSentVisualHash = 111L,
                uiFingerprint = "b",
                lastSentUiFingerprint = "a",
            ),
        )
        // Idle frame suppressed on slow network
        assertFalse(
            GeminiLiveTransport.shouldSendFrame(
                nowMs = 5_000L,
                lastFrameAtMs = 2_000L,
                force = false,
                queueSizeBytes = 0L,
                networkTier = NetworkTier.SLOW,
                visualHash = 222L,
                lastSentVisualHash = 111L,
                uiFingerprint = "b",
                lastSentUiFingerprint = "a",
            ),
        )
        // Forced post-action frame allowed on slow network after 180ms when queue is clear
        assertTrue(
            GeminiLiveTransport.shouldSendFrame(
                nowMs = 2_200L,
                lastFrameAtMs = 2_000L,
                force = true,
                queueSizeBytes = 12_000L,
                networkTier = NetworkTier.SLOW,
                visualHash = 111L,
                lastSentVisualHash = 111L,
                uiFingerprint = "a",
                lastSentUiFingerprint = "a",
            ),
        )
        // Both idle and forced frames dropped under WebSocket backpressure
        assertFalse(
            GeminiLiveTransport.shouldSendFrame(
                nowMs = 10_000L,
                lastFrameAtMs = 0L,
                force = true,
                queueSizeBytes = GeminiLiveTransport.MAX_WS_QUEUE_BYTES_FOR_VIDEO,
                networkTier = NetworkTier.FAST,
                visualHash = 333L,
                lastSentVisualHash = 111L,
                uiFingerprint = "c",
                lastSentUiFingerprint = "a",
            ),
        )
    }

    @Test
    fun safeSetupFallbackFlipsToMinimalOnPreReadyErrorOnce() {
        val errors = mutableListOf<String>()
        val transport = GeminiLiveTransport(
            model = "gemini-live-1",
            apiKey = "fake",
            callbacks = object : GeminiLiveTransport.Callbacks {
                override fun onReady() = Unit
                override fun onAudioOut(pcm24k: ByteArray) = Unit
                override fun onTranscript(text: String) = Unit
                override fun onInterrupted() = Unit
                override fun onToolCall(callId: String, name: String, args: JSONObject) = Unit
                override fun onError(message: String) { errors += message }
                override fun onClosed() = Unit
            },
        )
        assertFalse(transport.isUsingMinimalSetup())
        transport.handleServerMessage("""{"error":{"message":"Unknown name mediaResolution"}}""")
        assertTrue(transport.isUsingMinimalSetup())
        assertTrue(errors.isEmpty())

        // Second error after minimal fallback surfaces to caller
        transport.handleServerMessage("""{"error":{"message":"Invalid API key"}}""")
        assertEquals(1, errors.size)
        transport.close()
    }

    @Test
    fun geminiLiveParsesInputTranscriptionCamelAndSnakeCase() {
        val events = mutableListOf<Pair<String, Boolean>>()
        val transport = GeminiLiveTransport(
            model = "gemini-live-1",
            apiKey = "fake",
            callbacks = object : GeminiLiveTransport.Callbacks {
                override fun onReady() = Unit
                override fun onAudioOut(pcm24k: ByteArray) = Unit
                override fun onTranscript(text: String) = Unit
                override fun onUserTranscript(text: String, isFinal: Boolean) {
                    events += text to isFinal
                }
                override fun onInterrupted() = Unit
                override fun onToolCall(callId: String, name: String, args: JSONObject) = Unit
                override fun onError(message: String) = Unit
                override fun onClosed() = Unit
            },
        )
        transport.handleServerMessage("""{"serverContent":{"inputTranscription":{"text":"افتح "}}}""")
        transport.handleServerMessage("""{"server_content":{"input_transcription":{"text":"واتساب"},"turn_complete":true}}""")
        assertEquals(listOf("افتح " to false, "واتساب" to true), events)
        transport.close()
    }
}
