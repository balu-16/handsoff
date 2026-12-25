// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.wake

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.math.PI
import kotlin.math.sin

/**
 * Synthesizes a clean 130 ms ascending dual-tone wake chime (D5 -> A5) with smooth
 * Hann fade envelopes — zero bundled audio assets and instant playback confirmation.
 */
object WakeChimePlayer {
    private const val SAMPLE_RATE = 24_000
    private val chimePcm: ShortArray by lazy { synthesizeChime() }

    private fun synthesizeChime(): ShortArray {
        val tone1Samples = (SAMPLE_RATE * 0.058).toInt()
        val gapSamples = (SAMPLE_RATE * 0.012).toInt()
        val tone2Samples = (SAMPLE_RATE * 0.068).toInt()
        val out = ShortArray(tone1Samples + gapSamples + tone2Samples)

        writeTone(out, 0, tone1Samples, freqHz = 587.33, peak = 0.28)
        writeTone(out, tone1Samples + gapSamples, tone2Samples, freqHz = 880.0, peak = 0.32)
        return out
    }

    private fun writeTone(buf: ShortArray, offset: Int, count: Int, freqHz: Double, peak: Double) {
        for (i in 0 until count) {
            val env = 0.5 * (1.0 - kotlin.math.cos(2.0 * PI * i / (count - 1).coerceAtLeast(1)))
            val wave = sin(2.0 * PI * freqHz * i / SAMPLE_RATE)
            buf[offset + i] = (wave * env * peak * 32767.0).toInt().toShort()
        }
    }

    fun play() {
        runCatching {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            val fmt = AudioFormat.Builder()
                .setSampleRate(SAMPLE_RATE)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build()
            val track = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(fmt)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(chimePcm.size * 2)
                .build()
            track.write(chimePcm, 0, chimePcm.size)
            track.play()
            Thread.sleep(165L)
            track.stop()
            track.release()
        }
    }
}
