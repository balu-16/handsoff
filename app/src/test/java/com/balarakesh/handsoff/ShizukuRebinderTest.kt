// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff

import com.balarakesh.handsoff.accessibility.ShizukuRebinder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShizukuRebinderTest {

    private val pkg = "com.balarakesh.handsoff"
    private val cls = "com.balarakesh.handsoff.service.ControlAccessibilityService"
    private val full = "$pkg/$cls"
    private val short = "$pkg/.service.ControlAccessibilityService"

    @Test
    fun `buildRebindServiceLists removes full entry and appends cleanly`() {
        val (withoutSelf, withSelf) = ShizukuRebinder.buildRebindServiceLists(full, pkg, cls)
        assertEquals("", withoutSelf)
        assertEquals(full, withSelf)
    }

    @Test
    fun `buildRebindServiceLists removes shorthand entry and preserves other services in order`() {
        val current = "com.alpha/.A:$short:com.beta/com.beta.B"
        val (withoutSelf, withSelf) = ShizukuRebinder.buildRebindServiceLists(current, pkg, cls)
        assertEquals("com.alpha/.A:com.beta/com.beta.B", withoutSelf)
        assertEquals("com.alpha/.A:com.beta/com.beta.B:$full", withSelf)
    }

    @Test
    fun `buildRebindServiceLists deduplicates repeated entries and handles null or blank input`() {
        val (emptyWithout, emptyWith) = ShizukuRebinder.buildRebindServiceLists(null, pkg, cls)
        assertEquals("", emptyWithout)
        assertEquals(full, emptyWith)

        val (blankWithout, blankWith) = ShizukuRebinder.buildRebindServiceLists("   ", pkg, cls)
        assertEquals("", blankWithout)
        assertEquals(full, blankWith)

        val (dupWithout, dupWith) = ShizukuRebinder.buildRebindServiceLists("$full:$short:com.other/.S:$full", pkg, cls)
        assertEquals("com.other/.S", dupWithout)
        assertEquals("com.other/.S:$full", dupWith)
    }

    @Test
    fun `isValidServiceList accepts component lists and rejects shell metacharacters`() {
        assertTrue(ShizukuRebinder.isValidServiceList(""))
        assertTrue(ShizukuRebinder.isValidServiceList("com.alpha/.A:$full"))
        assertFalse(ShizukuRebinder.isValidServiceList("$full;id"))
        assertFalse(ShizukuRebinder.isValidServiceList("$full && rm -rf /"))
        assertFalse(ShizukuRebinder.isValidServiceList("$full|cat"))
        assertFalse(ShizukuRebinder.isValidServiceList("$(whoami)"))
        assertFalse(ShizukuRebinder.isValidServiceList("`$full`"))
        assertFalse(ShizukuRebinder.isValidServiceList("$full\""))
        assertFalse(ShizukuRebinder.isValidServiceList("$full\nother"))
    }
}
