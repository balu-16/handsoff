// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff

import android.accessibilityservice.AccessibilityService
import android.content.pm.ServiceInfo
import android.os.Build
import com.balarakesh.handsoff.capture.AccessibilityScreenCapturer
import com.balarakesh.handsoff.service.AgentForegroundService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ZeroPromptCaptureTest {

    @Test
    fun `nextAllowedCaptureDelayMs enforces system rate limit and error backoff`() {
        // First capture is allowed immediately
        assertEquals(
            0L,
            AccessibilityScreenCapturer.nextAllowedCaptureDelayMs(
                nowMs = 1_000L,
                lastAttemptAtMs = 0L,
                backoffUntilMs = 0L,
            ),
        )
        // Call inside MIN_SYSTEM_INTERVAL_MS waits exact remaining slot
        assertEquals(
            230L,
            AccessibilityScreenCapturer.nextAllowedCaptureDelayMs(
                nowMs = 1_150L,
                lastAttemptAtMs = 1_000L,
                backoffUntilMs = 0L,
            ),
        )
        // Error backoff overrides spacing when further out
        assertEquals(
            500L,
            AccessibilityScreenCapturer.nextAllowedCaptureDelayMs(
                nowMs = 1_150L,
                lastAttemptAtMs = 1_000L,
                backoffUntilMs = 1_650L,
            ),
        )
        // Elapsed interval & backoff allows immediate capture
        assertEquals(
            0L,
            AccessibilityScreenCapturer.nextAllowedCaptureDelayMs(
                nowMs = 2_000L,
                lastAttemptAtMs = 1_000L,
                backoffUntilMs = 1_500L,
            ),
        )
    }

    @Test
    fun `classifies Accessibility takeScreenshot error codes accurately`() {
        assertTrue(AccessibilityScreenCapturer.shouldBackoffError(AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR))
        assertTrue(AccessibilityScreenCapturer.shouldBackoffError(AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT))
        assertTrue(AccessibilityScreenCapturer.shouldBackoffError(AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY))
        assertTrue(AccessibilityScreenCapturer.shouldBackoffError(AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_WINDOW))
        assertFalse(AccessibilityScreenCapturer.shouldBackoffError(AccessibilityService.ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS))

        assertTrue(AccessibilityScreenCapturer.isNoAccessibilityAccessError(AccessibilityService.ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS))
        assertFalse(AccessibilityScreenCapturer.isNoAccessibilityAccessError(AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR))
    }

    @Test
    fun `resolveForegroundServiceTypes omits MEDIA_PROJECTION for zero-prompt capture`() {
        // Zero-prompt + Gemini Live (API 34 & 30): microphone ONLY
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            AgentForegroundService.resolveForegroundServiceTypes(
                hasProjection = false,
                isLiveVoice = true,
                sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
            ),
        )
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            AgentForegroundService.resolveForegroundServiceTypes(
                hasProjection = false,
                isLiveVoice = true,
                sdkInt = Build.VERSION_CODES.R,
            ),
        )
        // Zero-prompt + Smart Vision: specialUse on API 34+, 0 on API 30
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            AgentForegroundService.resolveForegroundServiceTypes(
                hasProjection = false,
                isLiveVoice = false,
                sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
            ),
        )
        assertEquals(
            0,
            AgentForegroundService.resolveForegroundServiceTypes(
                hasProjection = false,
                isLiveVoice = false,
                sdkInt = Build.VERSION_CODES.R,
            ),
        )
        // MediaProjection fallback preserves MEDIA_PROJECTION flag
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            AgentForegroundService.resolveForegroundServiceTypes(
                hasProjection = true,
                isLiveVoice = true,
                sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
            ),
        )
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            AgentForegroundService.resolveForegroundServiceTypes(
                hasProjection = true,
                isLiveVoice = false,
                sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
            ),
        )
    }

    @Test
    fun `both base and v33 accessibility XML configs declare canTakeScreenshot true`() {
        val candidates = listOf(
            java.io.File("src/main/res/xml/accessibility.xml"),
            java.io.File("src/main/res/xml-v33/accessibility.xml"),
        )
        for (file in candidates) {
            val resolved = if (file.exists()) file else java.io.File("app/${file.path}")
            assertTrue("Missing ${resolved.path}", resolved.exists())
            assertTrue(
                "Missing android:canTakeScreenshot=\"true\" in ${resolved.path}",
                resolved.readText().contains("android:canTakeScreenshot=\"true\""),
            )
        }
    }
}
