// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff

import com.balarakesh.handsoff.overlay.PointerView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PointerViewTest {
    @Test
    fun `computeDockPosition parks fallback dock in top-center HUD band`() {
        val (x, y) = PointerView.computeDockPosition(screenWidth = 1080, screenHeight = 2400, density = 3f)
        assertTrue("Expected fallback dock x near horizontal center, got $x", x > 1080f * 0.2f && x < 1080f * 0.55f)
        assertTrue("Expected fallback dock y in top HUD band, got $y", y > 0f && y < 2400f * 0.2f)
    }

    @Test
    fun `computeDockPosition stays safe on compact screens`() {
        val (x, y) = PointerView.computeDockPosition(screenWidth = 100, screenHeight = 120, density = 2f)
        assertTrue("Expected x >= 48f, got $x", x >= 48f)
        assertTrue("Expected y >= 48f, got $y", y >= 48f)
    }

    @Test
    fun `computeDockedViewOrigin centers glider visual pivot on pill slot`() {
        for (density in listOf(2f, 3f)) {
            val slotCx = 420f
            val slotCy = 150f
            val (originX, originY) = PointerView.computeDockedViewOrigin(slotCx, slotCy, density)
            assertEquals(slotCx, originX + PointerView.GLIDER_CENTER_X_DP * density, 0.01f)
            assertEquals(slotCy, originY + PointerView.GLIDER_CENTER_Y_DP * density, 0.01f)
        }
    }

    @Test
    fun `DOCK_SCALE fits glider cleanly inside circular dock socket`() {
        assertTrue(
            "Expected DOCK_SCALE in (0.5, 0.8), got ${PointerView.DOCK_SCALE}",
            PointerView.DOCK_SCALE > 0.5f && PointerView.DOCK_SCALE < 0.8f,
        )
    }

    @Test
    fun `IDLE_PARK_DELAY_MS waits patiently so consecutive actions glide without yo-yoing`() {
        assertTrue(
            "Expected IDLE_PARK_DELAY_MS >= 2500ms, got ${PointerView.IDLE_PARK_DELAY_MS}",
            PointerView.IDLE_PARK_DELAY_MS >= 2500L,
        )
    }
}
