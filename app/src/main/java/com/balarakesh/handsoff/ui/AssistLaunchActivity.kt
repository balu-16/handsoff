// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import com.balarakesh.handsoff.copilot.CopilotContextHolder
import com.balarakesh.handsoff.providers.ProviderStore
import com.balarakesh.handsoff.providers.SessionMode
import com.balarakesh.handsoff.service.AgentForegroundService
import com.balarakesh.handsoff.service.ControlAccessibilityService
// HandsOff: updater gate removed (was: hasUpdate blocked direct start).

/**
 * Opt-in transparent Digital Assistant trampoline (`android.intent.action.ASSIST`).
 * Launches [AgentForegroundService] directly over the current app by default, or
 * [SpotlightCopilotActivity] when `assistLaunchesSpotlight` is enabled in Settings.
 */
class AssistLaunchActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val running = AgentForegroundService.active
        if (running != null) {
            running.stopSession("Stopped")
            finish()
            return
        }

        val cfg = ProviderStore(this).load()
        val ax = ControlAccessibilityService.instance
        if (cfg.assistLaunchesSpotlight) {
            CopilotContextHolder.captureBeforeLaunch(this, ax)
            startActivity(
                Intent(this, SpotlightCopilotActivity::class.java)
                    .addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_NO_ANIMATION,
                    ),
            )
            finish()
            return
        }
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
