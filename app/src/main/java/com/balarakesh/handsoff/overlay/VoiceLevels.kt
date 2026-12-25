// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.overlay

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sqrt

/**
 * Lightweight 5-band speech spectrum estimator for the floating Dynamic-Island HUD pill.
 * Uses Goertzel power bins over 16 kHz / 24 kHz PCM16LE chunks with zero external deps.
 */
object VoiceLevels {
    const val BANDS = 5
    private val CENTER_HZ = doubleArrayOf(180.0, 420.0, 900.0, 1850.0, 3400.0)
    private val SILENCE = FloatArray(BANDS)

    private val _bands = MutableStateFlow(SILENCE)
    val bands: StateFlow<FloatArray> = _bands.asStateFlow()

    fun reset() {
        _bands.value = SILENCE
    }

    /** Updates live bands from little-endian 16-bit mono PCM bytes. */
    fun pushPcm16(pcm: ByteArray, sampleRate: Int) {
        _bands.value = analyze(pcm, sampleRate)
    }

    /** Sets a gentle synthetic activity envelope (used when Android TTS or Smart Vision is speaking/acting). */
    fun pulse(intensity: Float, phase: Float) {
        val out = FloatArray(BANDS)
        val clamped = intensity.coerceIn(0f, 1f)
        for (i in 0 until BANDS) {
            val wave = 0.55f + 0.45f * kotlin.math.sin((phase + i * 0.9f).toDouble()).toFloat()
            out[i] = (clamped * wave).coerceIn(0f, 1f)
        }
        _bands.value = out
    }

    internal fun analyze(pcm: ByteArray, sampleRate: Int): FloatArray {
        val samples = pcm.size / 2
        if (samples < 32 || sampleRate <= 0) return SILENCE
        val step = maxOf(1, samples / 320)
        val n = samples / step
        val effRate = sampleRate.toDouble() / step
        val out = FloatArray(BANDS)

        var rmsSum = 0.0
        for (i in 0 until n) {
            val idx = i * step * 2
            val lo = pcm[idx].toInt() and 0xff
            val hi = pcm[idx + 1].toInt()
            val s = ((hi shl 8) or lo).toShort() / 32768.0
            rmsSum += s * s
        }
        val rms = sqrt(rmsSum / n)
        if (rms < 0.008) return SILENCE

        for (b in 0 until BANDS) {
            val freq = CENTER_HZ[b].coerceAtMost(effRate * 0.44)
            val k = (0.5 + n * freq / effRate).toInt().coerceAtLeast(1)
            val w = 2.0 * Math.PI * k / n
            val coeff = 2.0 * cos(w)
            var q0 = 0.0
            var q1 = 0.0
            var q2 = 0.0
            for (i in 0 until n) {
                val idx = i * step * 2
                val lo = pcm[idx].toInt() and 0xff
                val hi = pcm[idx + 1].toInt()
                val s = ((hi shl 8) or lo).toShort() / 32768.0
                q0 = coeff * q1 - q2 + s
                q2 = q1
                q1 = q0
            }
            val mag = sqrt(abs(q1 * q1 + q2 * q2 - q1 * q2 * coeff)) / (n * 0.5)
            out[b] = ((mag * 4.5 + rms * 2.2) / 1.4).toFloat().coerceIn(0.06f, 1f)
        }
        return out
    }
}
