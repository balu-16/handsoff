// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.wake

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.FloatBuffer

/**
 * Extracts temporal sequences of L2-normalized 96-D Google speech embeddings plus
 * a speaker centroid vector from arbitrary 16 kHz utterances (any language/phrase)
 * using openWakeWord's `melspectrogram.onnx` and `embedding_model.onnx`.
 */
class SpeechEmbeddingEngine(
    melModelFile: File,
    embeddingModelFile: File,
) : AutoCloseable {
    companion object {
        const val SAMPLE_RATE = 16_000
        private const val MIN_AUDIO_SAMPLES = 16_000 // 1.0s ensures >= 76 mel frames
        private const val MIN_UTTERANCE_SAMPLES = 4_800 // 0.30s minimum speech duration
        private const val MEL_BINS = 32
        private const val WINDOW_FRAMES = 76
        private const val WINDOW_STRIDE = 8 // ~80 ms hop
        private const val EMBEDDING_DIM = 96
    }

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val melSession: OrtSession
    private val embSession: OrtSession

    init {
        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(2)
            setInterOpNumThreads(1)
        }
        melSession = env.createSession(melModelFile.absolutePath, opts)
        embSession = env.createSession(embeddingModelFile.absolutePath, opts)
        opts.close()
    }

    fun extract(pcm16k: ShortArray): VoiceprintMatcher.EnrolledTemplate? {
        val trimmed = VoiceprintMatcher.trimSilence(pcm16k, sampleRate = SAMPLE_RATE)
        if (trimmed.size < MIN_UTTERANCE_SAMPLES) return null

        val durationMs = ((trimmed.size * 1000L) / SAMPLE_RATE).toInt().coerceAtLeast(1)

        // openWakeWord melspectrogram.onnx expects int16-scale float values.
        val paddedLen = maxOf(trimmed.size, MIN_AUDIO_SAMPLES)
        val audioFloat = FloatArray(paddedLen)
        val padLeft = (paddedLen - trimmed.size) / 2
        for (i in trimmed.indices) {
            audioFloat[padLeft + i] = trimmed[i].toFloat()
        }

        val melFlat = OnnxTensor.createTensor(
            env,
            FloatBuffer.wrap(audioFloat),
            longArrayOf(1L, paddedLen.toLong()),
        ).use { melInput ->
            melSession.run(mapOf("input" to melInput)).use { melRes ->
                val outTensor = melRes.get(0) as? OnnxTensor ?: return null
                val fb = outTensor.floatBuffer
                val count = fb.remaining()
                if (count < WINDOW_FRAMES * MEL_BINS) return null
                FloatArray(count) { idx ->
                    // Mandatory openWakeWord normalization before embedding_model.onnx
                    (fb.get(idx) / 10.0f) + 2.0f
                }
            }
        }

        val totalTimeFrames = melFlat.size / MEL_BINS
        if (totalTimeFrames < WINDOW_FRAMES) return null

        val windowStarts = ArrayList<Int>()
        var start = 0
        while (start + WINDOW_FRAMES <= totalTimeFrames) {
            windowStarts.add(start)
            start += WINDOW_STRIDE
        }
        if (windowStarts.isEmpty()) windowStarts.add(0)
        // Always include the tail frame for crisp ending-phoneme alignment.
        val lastStart = totalTimeFrames - WINDOW_FRAMES
        if (windowStarts.last() != lastStart) {
            windowStarts.add(lastStart)
        }

        val batchCount = windowStarts.size
        val windowSize = WINDOW_FRAMES * MEL_BINS
        val batchInput = FloatArray(batchCount * windowSize)
        for (b in 0 until batchCount) {
            val srcOffset = windowStarts[b] * MEL_BINS
            val dstOffset = b * windowSize
            System.arraycopy(melFlat, srcOffset, batchInput, dstOffset, windowSize)
        }

        val frames = OnnxTensor.createTensor(
            env,
            FloatBuffer.wrap(batchInput),
            longArrayOf(batchCount.toLong(), WINDOW_FRAMES.toLong(), MEL_BINS.toLong(), 1L),
        ).use { embInput ->
            embSession.run(mapOf("input_1" to embInput)).use { embRes ->
                val outTensor = embRes.get(0) as? OnnxTensor ?: return null
                val fb = outTensor.floatBuffer
                if (fb.remaining() < batchCount * EMBEDDING_DIM) return null
                ArrayList<FloatArray>(batchCount).apply {
                    for (b in 0 until batchCount) {
                        val raw = FloatArray(EMBEDDING_DIM) { d -> fb.get(b * EMBEDDING_DIM + d) }
                        add(VoiceprintMatcher.l2Normalize(raw))
                    }
                }
            }
        }

        if (frames.isEmpty()) return null
        val centroid = FloatArray(EMBEDDING_DIM)
        for (vec in frames) {
            for (d in 0 until EMBEDDING_DIM) {
                centroid[d] += vec[d]
            }
        }
        val speakerCentroid = VoiceprintMatcher.l2Normalize(centroid)
        return VoiceprintMatcher.EnrolledTemplate(
            frames = frames,
            speakerCentroid = speakerCentroid,
            durationMs = durationMs,
        )
    }

    override fun close() {
        runCatching { melSession.close() }
        runCatching { embSession.close() }
    }
}
