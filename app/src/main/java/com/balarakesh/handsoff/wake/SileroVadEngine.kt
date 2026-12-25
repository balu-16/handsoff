// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.wake

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.sqrt

/**
 * Low-power offline Voice Activity Detection backed by Silero VAD v5 (`silero_vad.onnx`).
 * Processes 512-sample (32 ms) mono 16 kHz PCM frames with rolling 64-sample context
 * and LSTM recurrent state carried across frames.
 */
class SileroVadEngine(modelFile: File) : AutoCloseable {
    companion object {
        const val SAMPLE_RATE = 16_000
        const val CHUNK_SAMPLES = 512
        const val CONTEXT_SAMPLES = 64
        private const val INPUT_LEN = CONTEXT_SAMPLES + CHUNK_SAMPLES
        private const val STATE_SIZE = 2 * 1 * 128

        private val INPUT_SHAPE = longArrayOf(1L, INPUT_LEN.toLong())
        private val STATE_SHAPE = longArrayOf(2L, 1L, 128L)

        fun computeRmsEnergy(pcm: ShortArray): Float {
            if (pcm.isEmpty()) return 0f
            var sumSq = 0.0
            for (s in pcm) {
                val f = s / 32768.0
                sumSq += f * f
            }
            return sqrt(sumSq / pcm.size).toFloat()
        }
    }

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val session: OrtSession
    private val context64 = FloatArray(CONTEXT_SAMPLES)
    private val inputBuf = FloatArray(INPUT_LEN)
    private val stateBuf = FloatArray(STATE_SIZE)
    private val srTensor: OnnxTensor

    init {
        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(1)
            setInterOpNumThreads(1)
        }
        session = env.createSession(modelFile.absolutePath, opts)
        opts.close()
        srTensor = OnnxTensor.createTensor(env, SAMPLE_RATE.toLong())
    }

    fun resetState() {
        context64.fill(0f)
        stateBuf.fill(0f)
    }

    /** Returns speech probability in `0.0..1.0` for a 512-sample 16 kHz PCM frame. */
    fun speechProbability(pcm512: ShortArray): Float {
        require(pcm512.size == CHUNK_SAMPLES) { "Expected $CHUNK_SAMPLES samples, got ${pcm512.size}" }
        System.arraycopy(context64, 0, inputBuf, 0, CONTEXT_SAMPLES)
        for (i in 0 until CHUNK_SAMPLES) {
            inputBuf[CONTEXT_SAMPLES + i] = pcm512[i] / 32768f
        }
        // Keep trailing 64 samples as context for the next chunk.
        System.arraycopy(inputBuf, INPUT_LEN - CONTEXT_SAMPLES, context64, 0, CONTEXT_SAMPLES)

        return OnnxTensor.createTensor(env, FloatBuffer.wrap(inputBuf), INPUT_SHAPE).use { inputTensor ->
            OnnxTensor.createTensor(env, FloatBuffer.wrap(stateBuf), STATE_SHAPE).use { stateTensor ->
                val feeds = mapOf(
                    "input" to inputTensor,
                    "state" to stateTensor,
                    "sr" to srTensor,
                )
                session.run(feeds).use { result ->
                    val probTensor = result.get(0) as? OnnxTensor ?: return 0f
                    val probBuf = probTensor.floatBuffer
                    val prob = if (probBuf.remaining() > 0) probBuf.get(0) else 0f

                    val nextStateTensor = result.get(1) as? OnnxTensor
                    if (nextStateTensor != null) {
                        val nextBuf = nextStateTensor.floatBuffer
                        val copyCount = minOf(nextBuf.remaining(), STATE_SIZE)
                        for (i in 0 until copyCount) {
                            stateBuf[i] = nextBuf.get(i)
                        }
                    }
                    prob.coerceIn(0f, 1f)
                }
            }
        }
    }

    override fun close() {
        runCatching { srTensor.close() }
        runCatching { session.close() }
    }
}
