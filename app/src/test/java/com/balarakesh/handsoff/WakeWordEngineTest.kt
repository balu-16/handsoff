// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff

import com.balarakesh.handsoff.wake.SileroVadEngine
import com.balarakesh.handsoff.wake.VoiceprintMatcher
import com.balarakesh.handsoff.wake.WakeModelManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class WakeWordEngineTest {

    private fun makeVec(seed: Int, dim: Int = 96): FloatArray {
        val rng = java.util.Random(seed.toLong() * 1_000_003L + 17L)
        val raw = FloatArray(dim) { rng.nextGaussian().toFloat() }
        return VoiceprintMatcher.l2Normalize(raw)
    }

    private fun blend(a: FloatArray, b: FloatArray, alpha: Float): FloatArray =
        VoiceprintMatcher.l2Normalize(FloatArray(a.size) { i -> a[i] * (1f - alpha) + b[i] * alpha })

    private fun makeTemplate(phraseSeed: Int, speakerVec: FloatArray, frameCount: Int = 8, speakerWeight: Float = 0.45f): VoiceprintMatcher.EnrolledTemplate {
        val frames = List(frameCount) { idx ->
            blend(makeVec(phraseSeed * 100 + idx), speakerVec, speakerWeight)
        }
        return VoiceprintMatcher.EnrolledTemplate(
            frames = frames,
            speakerCentroid = speakerVec,
            durationMs = frameCount * 80,
        )
    }

    @Test
    fun `l2Normalize and cosineSimilarity satisfy unit invariants`() {
        val v = makeVec(3)
        assertEquals(1.0f, VoiceprintMatcher.cosineSimilarity(v, v), 0.001f)
        val neg = FloatArray(v.size) { -v[it] }
        assertEquals(-1.0f, VoiceprintMatcher.cosineSimilarity(v, neg), 0.001f)
        val orthoA = floatArrayOf(1f, 0f, 0f)
        val orthoB = floatArrayOf(0f, 1f, 0f)
        assertEquals(0.0f, VoiceprintMatcher.cosineSimilarity(orthoA, orthoB), 0.001f)
    }

    @Test
    fun `trimSilence strips silence while keeping padded speech core`() {
        val pcm = ShortArray(16_000) { idx ->
            if (idx in 4_000 until 10_000) {
                (kotlin.math.sin(idx * 0.15) * 12_000).toInt().toShort()
            } else {
                0
            }
        }
        val trimmed = VoiceprintMatcher.trimSilence(pcm, sampleRate = 16_000, rmsThreshold = 0.02f, padMs = 100)
        assertTrue("Expected trimmed speech shorter than original, got ${trimmed.size}", trimmed.size in 7_000..11_000)
        assertTrue(SileroVadEngine.computeRmsEnergy(trimmed) > 0.05f)
    }

    @Test
    fun `trimSilence preserves quiet speech and rejects pure silence`() {
        // amplitude = 400 -> sine RMS ≈ 0.0086 (below fixed 0.015f threshold, typical of quiet HyperOS mics)
        val quietPcm = ShortArray(16_000) { idx ->
            if (idx in 4_000 until 12_000) {
                (kotlin.math.sin(idx * 0.15) * 400).toInt().toShort()
            } else {
                0
            }
        }
        val trimmedQuiet = VoiceprintMatcher.trimSilence(quietPcm, sampleRate = 16_000, rmsThreshold = 0.015f, padMs = 100)
        assertTrue("Expected quiet speech preserved, got ${trimmedQuiet.size}", trimmedQuiet.size in 8_000..14_000)

        val pureSilence = ShortArray(16_000) { 0 }
        assertEquals(0, VoiceprintMatcher.trimSilence(pureSilence, sampleRate = 16_000).size)
    }

    @Test
    fun `bandedCosineDtw handles identical, stretched, and unrelated sequences`() {
        val spk = makeVec(11)
        val base = makeTemplate(phraseSeed = 5, speakerVec = spk, frameCount = 8).frames
        val stretched = base + listOf(base.last())
        val unrelated = makeTemplate(phraseSeed = 99, speakerVec = makeVec(77), frameCount = 8).frames

        val dSame = VoiceprintMatcher.bandedCosineDtw(base, base)
        val dStretch = VoiceprintMatcher.bandedCosineDtw(base, stretched)
        val dDiff = VoiceprintMatcher.bandedCosineDtw(base, unrelated)

        assertTrue("Expected ~0 for identical, got $dSame", abs(dSame) < 0.001f)
        assertTrue("Expected low DTW for slightly stretched phrase, got $dStretch", dStretch < 0.15f)
        assertTrue("Expected high DTW for unrelated phrase, got $dDiff", dDiff > 0.35f)
    }

    @Test
    fun `calibrate accepts consistent 3-sample enrollment and rejects mismatch`() {
        val spk = makeVec(7)
        val samples = listOf(
            makeTemplate(phraseSeed = 1, speakerVec = spk, frameCount = 8),
            makeTemplate(phraseSeed = 1, speakerVec = blend(spk, makeVec(8), 0.08f), frameCount = 9),
            makeTemplate(phraseSeed = 1, speakerVec = blend(spk, makeVec(9), 0.06f), frameCount = 8),
        )
        val ok = VoiceprintMatcher.calibrate("يا إيربايلوت", samples)
        assertTrue("Expected calibration success, got ${ok.exceptionOrNull()}", ok.isSuccess)
        val profile = ok.getOrThrow()
        assertEquals("يا إيربايلوت", profile.phraseName)
        assertTrue(profile.dtwThreshold in 0.08f..0.28f)
        assertTrue(profile.phonemeDtwThreshold in 0.11f..0.34f)
        assertTrue(profile.speakerThreshold in 0.58f..0.85f)
        assertTrue(profile.consistencyScore > 80f)

        val badSamples = listOf(
            makeTemplate(phraseSeed = 1, speakerVec = spk),
            makeTemplate(phraseSeed = 44, speakerVec = makeVec(55)),
            makeTemplate(phraseSeed = 99, speakerVec = makeVec(88)),
        )
        assertTrue(VoiceprintMatcher.calibrate("test", badSamples).isFailure)
    }

    @Test
    fun `evaluate enforces phrase match and Voice Match Lock against other speakers`() {
        val owner = makeVec(21)
        val impostor = makeVec(91)
        val profile = VoiceprintMatcher.calibrate(
            "Hey HandsOff",
            listOf(
                makeTemplate(phraseSeed = 3, speakerVec = owner, frameCount = 8),
                makeTemplate(phraseSeed = 3, speakerVec = blend(owner, makeVec(22), 0.06f), frameCount = 9),
                makeTemplate(phraseSeed = 3, speakerVec = blend(owner, makeVec(23), 0.05f), frameCount = 8),
            ),
        ).getOrThrow()

        // Same owner, same phrase -> accepted
        val ownerHit = VoiceprintMatcher.evaluate(
            makeTemplate(phraseSeed = 3, speakerVec = blend(owner, makeVec(24), 0.07f), frameCount = 9),
            profile,
            VoiceprintMatcher.WakeSensitivity.BALANCED,
            voiceMatchOnly = true,
        )
        assertTrue("Expected owner match accepted: $ownerHit", ownerHit.accepted)

        // Same owner, different phrase -> rejected
        val wrongPhrase = VoiceprintMatcher.evaluate(
            makeTemplate(phraseSeed = 77, speakerVec = owner, frameCount = 8),
            profile,
            VoiceprintMatcher.WakeSensitivity.BALANCED,
            voiceMatchOnly = true,
        )
        assertFalse("Expected different phrase rejected: $wrongPhrase", wrongPhrase.accepted)

        // Different speaker, same phrase -> rejected when Voice Match Lock is ON
        val otherSpeaker = VoiceprintMatcher.evaluate(
            makeTemplate(phraseSeed = 3, speakerVec = impostor, frameCount = 8),
            profile,
            VoiceprintMatcher.WakeSensitivity.BALANCED,
            voiceMatchOnly = true,
        )
        assertFalse("Expected impostor rejected with Voice Match ON: $otherSpeaker", otherSpeaker.accepted)

        // Short noise burst -> rejected by duration guard
        val burst = VoiceprintMatcher.evaluate(
            makeTemplate(phraseSeed = 3, speakerVec = owner, frameCount = 1),
            profile,
        )
        assertFalse("Expected short burst rejected", burst.accepted)
    }

    @Test
    fun `speaker-removed phoneme DTW rejects different phrase even with dominant speaker weight`() {
        val owner = makeVec(31)
        val profile = VoiceprintMatcher.calibrate(
            "يا إيربايلوت",
            listOf(
                makeTemplate(phraseSeed = 10, speakerVec = owner, frameCount = 8, speakerWeight = 0.72f),
                makeTemplate(phraseSeed = 10, speakerVec = blend(owner, makeVec(32), 0.05f), frameCount = 8, speakerWeight = 0.72f),
                makeTemplate(phraseSeed = 10, speakerVec = blend(owner, makeVec(33), 0.04f), frameCount = 9, speakerWeight = 0.72f),
            ),
        ).getOrThrow()

        // Same speaker speaking completely different words with heavy speaker timbre bleed (0.72)
        val everydayTalk = makeTemplate(phraseSeed = 88, speakerVec = owner, frameCount = 8, speakerWeight = 0.72f)
        val res = VoiceprintMatcher.evaluate(
            everydayTalk,
            profile,
            VoiceprintMatcher.WakeSensitivity.BALANCED,
            voiceMatchOnly = true,
        )
        assertFalse("Expected different phrase by same speaker rejected: $res", res.accepted)
    }

    @Test
    fun `negative template calibration rejects everyday speech similar to negative sample`() {
        val owner = makeVec(41)
        val everydayPhrase = makeTemplate(phraseSeed = 50, speakerVec = owner, frameCount = 8, speakerWeight = 0.45f)
        val profile = VoiceprintMatcher.calibrate(
            phraseName = "Hey HandsOff",
            samples = listOf(
                makeTemplate(phraseSeed = 12, speakerVec = owner, frameCount = 8, speakerWeight = 0.45f),
                makeTemplate(phraseSeed = 12, speakerVec = blend(owner, makeVec(42), 0.05f), frameCount = 8, speakerWeight = 0.45f),
                makeTemplate(phraseSeed = 12, speakerVec = blend(owner, makeVec(43), 0.05f), frameCount = 8, speakerWeight = 0.45f),
            ),
            existingNegatives = listOf(everydayPhrase),
        ).getOrThrow()

        val similarEveryday = makeTemplate(phraseSeed = 50, speakerVec = blend(owner, makeVec(44), 0.04f), frameCount = 8, speakerWeight = 0.45f)
        val negRes = VoiceprintMatcher.evaluate(similarEveryday, profile, VoiceprintMatcher.WakeSensitivity.SENSITIVE)
        assertFalse("Expected everyday phrase rejected by negative calibration: $negRes", negRes.accepted)
    }

    @Test
    fun `WakeModelManager specs enforce trusted HTTPS GitHub URLs and 64-hex SHA-256`() {
        val hex64 = Regex("^[a-fA-F0-9]{64}$")
        assertEquals(3, WakeModelManager.MODEL_SPECS.size)
        WakeModelManager.MODEL_SPECS.forEach { spec ->
            assertTrue("Untrusted URL: ${spec.url}", WakeModelManager.isTrustedModelUrl(spec.url))
            assertTrue("Invalid SHA-256: ${spec.sha256}", hex64.matches(spec.sha256))
            assertTrue("Invalid size: ${spec.sizeBytes}", spec.sizeBytes > 500_000L)
        }
        assertFalse(WakeModelManager.isTrustedModelUrl("http://github.com/evil/model.onnx"))
        assertFalse(WakeModelManager.isTrustedModelUrl("https://evil.example.com/model.onnx"))
    }
}
