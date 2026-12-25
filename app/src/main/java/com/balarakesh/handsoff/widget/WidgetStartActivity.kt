// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.widget

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import com.balarakesh.handsoff.providers.ProviderStore
import com.balarakesh.handsoff.providers.SessionMode
import com.balarakesh.handsoff.service.AgentForegroundService
import com.balarakesh.handsoff.service.ControlAccessibilityService
import com.balarakesh.handsoff.ui.MainActivity
// HandsOff: updater gate removed (was: hasUpdate blocked direct start).

/**
 * Trampoline activity launched by the 1×1 Home Screen widget.
 * When zero-prompt Accessibility capture and permissions are already ready,
 * toggles [AgentForegroundService] directly with zero UI flash and zero popup.
 */
class WidgetStartActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val running = AgentForegroundService.active
        if (running != null) {
            running.stopSession("Stopped from widget")
            finish()
            return
        }

        val store = ProviderStore(this)
        val cfg = store.load()
        val ax = ControlAccessibilityService.instance
        val hasMic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val canDirectStart =
            ax != null &&
            ax.canTakeScreenshotNow() &&
            cfg.useZeroPromptCapture &&
            hasMic &&
            cfg.validateForMode(SessionMode.GEMINI_LIVE) == null

        if (canDirectStart) {
            startForegroundService(
                Intent(this, AgentForegroundService::class.java)
                    .putExtra(AgentForegroundService.EXTRA_MODE, SessionMode.GEMINI_LIVE.id)
                    .putExtra(AgentForegroundService.EXTRA_TASK, "")
                    .putExtra(AgentForegroundService.EXTRA_STAY_IN_APP, true),
            )
        } else {
            startActivity(
                Intent(this, MainActivity::class.java)
                    .putExtra(MainActivity.EXTRA_AUTO_START, true)
                    .putExtra(MainActivity.EXTRA_STAY_IN_APP, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            )
        }
        finish()
    }
}
