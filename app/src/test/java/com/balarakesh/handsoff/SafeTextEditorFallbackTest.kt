// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff

import com.balarakesh.handsoff.input.SafeTextEditor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SafeTextEditorFallbackTest {

    @Test
    fun `computeAppendedText replaces placeholder hint text`() {
        val result = SafeTextEditor.computeAppendedText(
            existing = "Search messages",
            isShowingHint = true,
            addition = "hello",
        )
        assertEquals("hello", result)
    }

    @Test
    fun `computeAppendedText appends to existing user text`() {
        val result = SafeTextEditor.computeAppendedText(
            existing = "hello",
            isShowingHint = false,
            addition = " world",
        )
        assertEquals("hello world", result)
    }

    @Test
    fun `computeAppendedText handles empty existing text`() {
        val result = SafeTextEditor.computeAppendedText(
            existing = "",
            isShowingHint = false,
            addition = "مرحبا",
        )
        assertEquals("مرحبا", result)
    }

    @Test
    fun `computeBackspacedText removes single character and returns null when empty or hint`() {
        assertEquals("hell", SafeTextEditor.computeBackspacedText("hello", isShowingHint = false))
        assertEquals("", SafeTextEditor.computeBackspacedText("a", isShowingHint = false))
        assertNull(SafeTextEditor.computeBackspacedText("", isShowingHint = false))
        assertNull(SafeTextEditor.computeBackspacedText("Search", isShowingHint = true))
    }

    @Test
    fun `computeBackspacedText removes full surrogate pair emoji cleanly`() {
        assertEquals("hi ", SafeTextEditor.computeBackspacedText("hi 🚀", isShowingHint = false))
    }
}
