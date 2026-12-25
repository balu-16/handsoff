// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff

import com.balarakesh.handsoff.overlay.VoiceLevels
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sin

class VoiceLevelsTest {
    @Test
    fun silenceReturnsZeroBandsAndToneActivatesSpectrum() {
        val silence = ByteArray(3200)
        val sOut = VoiceLevels.analyze(silence, 16_000)
        assertEquals(VoiceLevels.BANDS, sOut.size)
        assertTrue(sOut.all { it == 0f })

        // Generate 900 Hz sine wave (center of band 2)
        val samples = 1600
        val pcm = ByteArray(samples * 2)
        for (i in 0 until samples) {
            val v = (sin(2.0 * Math.PI * 900.0 * i / 16_000.0) * 18_000.0).toInt().toShort()
            pcm[i * 2] = (v.toInt() and 0xff).toByte()
            pcm[i * 2 + 1] = ((v.toInt() shr 8) and 0xff).toByte()
        }
        val tOut = VoiceLevels.analyze(pcm, 16_000)
        assertTrue(tOut[2] > 0.2f)
        assertTrue(tOut.all { it in 0f..1f })
    }
}
