// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff

import com.balarakesh.handsoff.accessibility.CoordinateMapper
import org.junit.Assert.assertEquals
import org.junit.Test

class CoordinateMapperTest {
    @Test
    fun mapsNormalizedGridCornersAndCenterAccurately() {
        val (cx, cy) = CoordinateMapper.norm1000ToScreen(500.0, 500.0, 1080, 2400)
        assertEquals(539.5f, cx, 1.0f)
        assertEquals(1199.5f, cy, 1.0f)

        val (tlx, tly) = CoordinateMapper.norm1000ToScreen(-50.0, 0.0, 1080, 2400)
        assertEquals(0f, tlx, 0.01f)
        assertEquals(0f, tly, 0.01f)

        val (brx, bry) = CoordinateMapper.norm1000ToScreen(1500.0, 1000.0, 1080, 2400)
        assertEquals(1079f, brx, 0.01f)
        assertEquals(2399f, bry, 0.01f)
    }

    @Test
    fun roundTripsScreenCoordinatesToNorm1000() {
        val (nx, ny) = CoordinateMapper.screenToNorm1000(540, 1200, 1080, 2400)
        assertEquals(500, nx)
        assertEquals(500, ny)
    }
}
