// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.triggers

import android.content.Context
import android.util.Log
import androidx.core.content.ContextCompat
import com.balarakesh.handsoff.notifications.CapturedNotification
import com.balarakesh.handsoff.routines.RoutineDatabase
import com.balarakesh.handsoff.routines.RoutineExecutor
import com.balarakesh.handsoff.service.AgentForegroundService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Evaluates incoming system and notification events against saved [EventTrigger] rules
 * and executes either a 0-token Saved Routine or an AI instruction via [AgentForegroundService].
 */
object EventTriggerEngine {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun onSystemEvent(context: Context, type: TriggerType, payload: String) {
        val appCtx = context.applicationContext
        scope.launch {
            dispatchMatching(appCtx, type, payload)
        }
    }

    fun onNotificationPosted(context: Context, notif: CapturedNotification) {
        val payload = "${notif.appName} ${notif.packageName} ${notif.title} ${notif.text}"
        onSystemEvent(context, TriggerType.NOTIFICATION_MATCH, payload)
    }

    fun testTrigger(context: Context, trigger: EventTrigger, payload: String = "Test event") {
        val appCtx = context.applicationContext
        scope.launch {
            executeTrigger(appCtx, trigger, payload)
        }
    }

    private fun dispatchMatching(appCtx: Context, type: TriggerType, payload: String) {
        val db = EventTriggerDatabase(appCtx)
        val now = System.currentTimeMillis()
        val matched = db.listEnabled().filter { TriggerMatcher.matches(it, type, payload, now) }
        for (trigger in matched) {
            db.markFired(trigger.id, now)
            executeTrigger(appCtx, trigger, payload)
        }
    }

    private fun executeTrigger(appCtx: Context, trigger: EventTrigger, payload: String) {
        runCatching {
            when (trigger.actionKind) {
                TriggerActionKind.ROUTINE -> {
                    val routines = RoutineDatabase(appCtx).listAll()
                    val match = routines.firstOrNull {
                        it.id == trigger.routineId || it.name.equals(trigger.routineId, ignoreCase = true)
                    }
                    if (match != null) {
                        RoutineExecutor.executeSync(appCtx, match)
                    } else {
                        Log.w("HandsOff", "Trigger '${trigger.name}' routine '${trigger.routineId}' not found")
                    }
                }
                TriggerActionKind.AI_PROMPT -> {
                    if (AgentForegroundService.active != null) return
                    val expanded = trigger.prompt.replace("{event}", payload.take(240)).trim()
                    if (expanded.isEmpty()) return
                    ContextCompat.startForegroundService(
                        appCtx,
                        AgentForegroundService.triggerPromptIntent(appCtx, trigger.name, expanded),
                    )
                }
            }
        }.onFailure { err ->
            Log.w("HandsOff", "Trigger '${trigger.name}' failed", err)
        }
    }
}
