// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.copilot

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.balarakesh.handsoff.R
import com.balarakesh.handsoff.input.SafeTextEditor
import com.balarakesh.handsoff.service.ControlAccessibilityService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Holds the most recent underlying app snapshot captured right before Spotlight opens,
 * and safely inserts drafted replies after Spotlight dismisses via [SafeTextEditor].
 */
object CopilotContextHolder {
    private const val SNAPSHOT_TTL_MS = 60_000L
    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var lastSnapshot: ScreenSnapshot? = null

    fun captureBeforeLaunch(context: Context, service: ControlAccessibilityService?) {
        val snap = CopilotScreenReader.captureUnderlyingSnapshot(context, service)
        lastSnapshot = snap
    }

    fun consumeFreshOrCapture(context: Context, service: ControlAccessibilityService?): ScreenSnapshot {
        val existing = lastSnapshot
        val now = System.currentTimeMillis()
        if (existing != null && (now - existing.capturedAtMs) in 0L..SNAPSHOT_TTL_MS &&
            existing.packageName.isNotBlank() && existing.packageName != context.packageName
        ) {
            return existing
        }
        return CopilotScreenReader.captureUnderlyingSnapshot(context, service).also {
            lastSnapshot = it
        }
    }

    fun clear() {
        lastSnapshot = null
    }

    fun insertReplyAfterDismiss(context: Context, text: String) {
        val appCtx = context.applicationContext
        val payload = text.trim()
        if (payload.isEmpty()) return
        bgScope.launch {
            delay(260L)
            val service = ControlAccessibilityService.instance
            if (service == null) {
                showToast(appCtx, appCtx.getString(R.string.copilot_insert_no_controls))
                return@launch
            }
            val target = service.currentTarget()
                ?: CopilotScreenReader.findUnderlyingTarget(appCtx, service)
            if (target == null) {
                showToast(appCtx, appCtx.getString(R.string.copilot_insert_failed))
                return@launch
            }
            val ok = SafeTextEditor.typeText(service, target, payload, pressEnter = false)
            val msg = if (ok) {
                appCtx.getString(R.string.copilot_inserted_toast)
            } else {
                appCtx.getString(R.string.copilot_insert_failed)
            }
            showToast(appCtx, msg)
        }
    }

    private fun showToast(context: Context, message: String) {
        mainHandler.post {
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        }
    }
}
