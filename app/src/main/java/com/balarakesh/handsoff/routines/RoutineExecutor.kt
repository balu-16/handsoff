// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.routines

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.util.Log
import com.balarakesh.handsoff.agent.AppLauncher
import com.balarakesh.handsoff.service.ControlAccessibilityService
import kotlinx.coroutines.runBlocking

/**
 * Executes Saved Routines locally with zero AI tokens and zero internet required.
 * Interactive demonstration steps (`TAP_UI`, `TYPE_UI`, `SCROLL_UI`) run through
 * [DemonstrationReplayer]'s 4-tier matcher with automatic AI Self-Healing fallback.
 */
object RoutineExecutor {
    data class RunReport(
        val ok: Boolean,
        val succeededSteps: Int,
        val totalSteps: Int,
        val summary: String,
        val healedCount: Int = 0,
    )

    fun executeSync(context: Context, routine: SavedRoutine): RunReport {
        val appCtx = context.applicationContext
        if (routine.steps.isEmpty()) {
            return RunReport(false, 0, 0, "Routine has no steps")
        }
        var okCount = 0
        var healedCount = 0
        val updatedSteps = routine.steps.toMutableList()
        val errors = mutableListOf<String>()

        routine.steps.forEachIndexed { idx, step ->
            val axBefore = ControlAccessibilityService.instance
            val revBefore = axBefore?.currentUiRevision() ?: 0L
            val nextHint = routine.steps.getOrNull(idx + 1)?.describe(false).orEmpty()
            val (ok, detail) = try {
                when (step.type) {
                    RoutineStepType.OPEN_APP -> AppLauncher.openApp(appCtx, step.arg1)
                    RoutineStepType.OPEN_SETTINGS -> AppLauncher.openSettings(appCtx, step.arg1.ifBlank { "settings" })
                    RoutineStepType.WEB_SEARCH -> AppLauncher.openWebSearch(appCtx, step.arg1)
                    RoutineStepType.OPEN_URL -> AppLauncher.openSafeUrl(appCtx, step.arg1)
                    RoutineStepType.DEVICE_SHORTCUT -> AppLauncher.executeDeviceShortcut(appCtx, step.arg1, step.arg2)
                    RoutineStepType.PRESS_KEY -> {
                        val ax = ControlAccessibilityService.instance
                        val action = when (step.arg1.lowercase()) {
                            "home" -> AccessibilityService.GLOBAL_ACTION_HOME
                            "back" -> AccessibilityService.GLOBAL_ACTION_BACK
                            else -> -1
                        }
                        if (ax != null && action >= 0) {
                            val did = ax.performGlobalAction(action)
                            did to if (did) "Pressed ${step.arg1}" else "Failed ${step.arg1}"
                        } else {
                            false to "Controls unavailable for key ${step.arg1}"
                        }
                    }
                    RoutineStepType.WAIT -> {
                        Thread.sleep(step.delayMs.coerceIn(50L, 5_000L))
                        true to "Waited ${step.delayMs}ms"
                    }
                    RoutineStepType.TAP_UI,
                    RoutineStepType.TYPE_UI,
                    RoutineStepType.SCROLL_UI,
                    -> {
                        val outcome = runBlocking {
                            DemonstrationReplayer.executeStep(
                                appCtx,
                                step,
                                DemonstrationReplayer.RoutineContext(
                                    routineName = routine.name,
                                    stepIndex = idx,
                                    totalSteps = routine.steps.size,
                                    nextStepHint = nextHint,
                                ),
                            )
                        }
                        if (outcome.healedStep != null) {
                            updatedSteps[idx] = outcome.healedStep
                            healedCount++
                        }
                        outcome.ok to outcome.detail
                    }
                }
            } catch (e: Exception) {
                Log.w("HandsOff", "Routine step ${idx + 1} failed (${step.type.id})", e)
                false to (e.message ?: e.javaClass.simpleName)
            }

            if (ok) okCount++ else errors += detail
            if (step.type != RoutineStepType.WAIT && idx < routine.steps.lastIndex && step.delayMs > 0L) {
                val axAfter = ControlAccessibilityService.instance
                if (axAfter != null) {
                    runBlocking {
                        axAfter.awaitUiSettle(
                            sinceRevision = revBefore,
                            minSettleMs = 70L,
                            maxWaitMs = step.delayMs.coerceIn(120L, 450L),
                        )
                    }
                } else {
                    runCatching { Thread.sleep(step.delayMs.coerceIn(50L, 450L)) }
                }
            }
        }

        val db = RoutineDatabase(appCtx)
        if (healedCount > 0) {
            runCatching { db.upsert(routine.copy(steps = updatedSteps, runCount = routine.runCount + 1, lastRunAt = System.currentTimeMillis())) }
        } else {
            runCatching { db.recordRun(routine.id, System.currentTimeMillis()) }
        }
        val allOk = okCount == routine.steps.size
        val summary = when {
            allOk && healedCount > 0 -> "Ran '${routine.name}' ($okCount/${routine.steps.size}, healed $healedCount)"
            allOk -> "Ran '${routine.name}' ($okCount/${routine.steps.size} steps, 0 tokens)"
            else -> "Ran '${routine.name}' ($okCount/${routine.steps.size} ok; ${errors.firstOrNull().orEmpty()})"
        }
        return RunReport(
            ok = okCount > 0,
            succeededSteps = okCount,
            totalSteps = routine.steps.size,
            summary = summary,
            healedCount = healedCount,
        )
    }
}
