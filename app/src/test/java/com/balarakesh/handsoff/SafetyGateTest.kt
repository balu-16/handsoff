// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff

import com.balarakesh.handsoff.safety.OnDeviceSafetyGate
import com.balarakesh.handsoff.safety.OnDeviceSafetyGate.Decision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SafetyGateTest {
    @Test
    fun deniesBlockedSystemSecurityPackages() {
        val verdict = OnDeviceSafetyGate.evaluate(
            actionType = "tap",
            targetPackage = "com.android.permissioncontroller",
            targetLabel = "Allow",
        )
        assertEquals(Decision.DENY, verdict.decision)
    }

    @Test
    fun confirmsEnglishAndArabicRiskyButtons() {
        val samples = listOf("Send", "Delete permanently", "Pay now", "Checkout", "إرسال", "حذف الحساب", "ادفع الآن", "شراء")
        for (label in samples) {
            val v = OnDeviceSafetyGate.evaluate("tap_element", "com.example.app", targetLabel = label)
            assertEquals("Expected CONFIRM for $label", Decision.CONFIRM, v.decision)
        }
    }

    @Test
    fun catchesZeroWidthObfuscatedRiskWords() {
        assertTrue(OnDeviceSafetyGate.isRiskyText("Se\u200Bnd"))
        assertTrue(OnDeviceSafetyGate.isRiskyText("ح\u200Cذف"))
    }

    @Test
    fun allowsCancelAndBackOutButtons() {
        assertFalse(OnDeviceSafetyGate.isRiskyText("Cancel"))
        assertFalse(OnDeviceSafetyGate.isRiskyText("إلغاء"))
        val v = OnDeviceSafetyGate.evaluate("tap_element", "com.example.app", targetLabel = "إلغاء")
        assertEquals(Decision.ALLOW, v.decision)
    }

    @Test
    fun confirmsMultilineTypedText() {
        val v = OnDeviceSafetyGate.evaluate("type_text", "com.example.chat", typedText = "Hello\n")
        assertEquals(Decision.CONFIRM, v.decision)
    }

    @Test
    fun allowsReadOnlyActionsWithoutConfirmation() {
        val v = OnDeviceSafetyGate.evaluate("press_back", "com.example.app", targetLabel = "Delete")
        assertEquals(Decision.ALLOW, v.decision)
    }
}
