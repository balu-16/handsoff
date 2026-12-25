// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff

import com.balarakesh.handsoff.accessibility.UiElement
import com.balarakesh.handsoff.agent.LoopDetector
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LoopDetectorTest {

    private fun sampleElements(label: String): List<UiElement> = listOf(
        UiElement(1, "Button", label, 500, 300, 400, 260, 600, 340, clickable = true, editable = false, scrollable = false, focused = false),
    )

    @Test
    fun `warns when screen stays unchanged across consecutive actions and resets on change`() {
        val detector = LoopDetector()
        val first = detector.observe("swipe:down", "com.launcher", sampleElements("Page 1"))
        assertTrue(first.screenChanged)
        assertNull(first.warning)

        val second = detector.observe("swipe:down", "com.launcher", sampleElements("Page 1"))
        assertFalse(second.screenChanged)
        assertNull(second.warning)

        val third = detector.observe("swipe:down", "com.launcher", sampleElements("Page 1"))
        assertFalse(third.screenChanged)
        assertNotNull(third.warning)

        val recovered = detector.observe("open_app:whatsapp", "com.whatsapp", sampleElements("Chats"))
        assertTrue(recovered.screenChanged)
        assertNull(recovered.warning)
    }

    @Test
    fun `warns on repeated identical action streak even if list scrolls slightly`() {
        val detector = LoopDetector()
        assertNull(detector.observe("swipe:down", "com.app", sampleElements("Item 1")).warning)
        assertNull(detector.observe("swipe:down", "com.app", sampleElements("Item 2")).warning)
        assertNotNull(detector.observe("swipe:down", "com.app", sampleElements("Item 3")).warning)
    }
}
