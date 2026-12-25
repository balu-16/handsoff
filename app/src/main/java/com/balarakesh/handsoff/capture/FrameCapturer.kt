// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.capture

/**
 * Common contract for [ScreenCapturer] (MediaProjection) and
 * [AccessibilityScreenCapturer] (zero-prompt Android 11+ Accessibility capture).
 */
interface FrameCapturer : AutoCloseable {
    fun setLowBandwidth(enabled: Boolean)
    fun start(minIntervalMs: Long = 350L)
    fun latestFrame(): ScreenCapturer.CapturedFrame?
    suspend fun captureFreshFrame(
        afterMs: Long = System.currentTimeMillis(),
        timeoutMs: Long = 240L,
    ): ScreenCapturer.CapturedFrame?
}
