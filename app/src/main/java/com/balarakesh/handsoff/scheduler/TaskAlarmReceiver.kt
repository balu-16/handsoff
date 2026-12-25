// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.scheduler

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.balarakesh.handsoff.R
import com.balarakesh.handsoff.routines.RoutineDatabase
import com.balarakesh.handsoff.routines.RoutineExecutor
import com.balarakesh.handsoff.routines.RoutineMatcher
import com.balarakesh.handsoff.service.AgentForegroundService
import com.balarakesh.handsoff.service.ControlAccessibilityService
import com.balarakesh.handsoff.service.KeepAliveService
import com.balarakesh.handsoff.ui.ScheduledTasksActivity

/**
 * Handles AlarmManager deliveries and notification actions for scheduled tasks.
 *
 * CRITICAL Android 14/15 rule: When launching [AgentForegroundService], call
 * `ContextCompat.startForegroundService()` SYNCHRONOUSLY inside `onReceive()`
 * (zero coroutine hop!) so we stay within AlarmManager's background-start exemption.
 */
class TaskAlarmReceiver : BroadcastReceiver() {
    companion object {
        const val CHANNEL_ID = "handsoff_tasks"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val appCtx = context.applicationContext

        if (action == AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED) {
            TaskScheduler.rescheduleAll(appCtx)
            return
        }

        val taskId = intent.getStringExtra(TaskScheduler.EXTRA_TASK_ID) ?: return
        val db = ScheduledTaskDatabase(appCtx)
        val task = db.get(taskId) ?: return
        val nm = appCtx.getSystemService(NotificationManager::class.java)

        when (action) {
            TaskScheduler.ACTION_SKIP_TASK -> {
                nm?.cancel(notifId(taskId))
                db.setPendingUnlock(taskId, false)
                val now = System.currentTimeMillis()
                db.markRunResult(taskId, TaskRunStatus.SKIPPED_LOCKED, "Skipped by user", now, now)
                return
            }

            TaskScheduler.ACTION_SNOOZE_15M -> {
                nm?.cancel(notifId(taskId))
                db.setPendingUnlock(taskId, false)
                TaskScheduler.scheduleSnooze(appCtx, taskId, delayMinutes = 15)
                val now = System.currentTimeMillis()
                db.markRunResult(taskId, TaskRunStatus.PENDING_UNLOCK, "Snoozed 15m", now, now)
                return
            }

            TaskScheduler.ACTION_RUN_NOW -> {
                nm?.cancel(notifId(taskId))
                db.setPendingUnlock(taskId, false)
                launchTaskSynchronously(appCtx, db, task)
                return
            }

            TaskScheduler.ACTION_FIRE_TASK -> {
                if (!task.enabled) return
                val now = System.currentTimeMillis()

                // Reschedule next occurrence immediately before evaluating conditions.
                if (task.scheduleType == ScheduleType.ONCE) {
                    db.upsert(task.copy(enabled = false))
                } else {
                    val nextMs = ScheduleCalculator.computeNextTriggerMs(task, now)
                    val updated = task.copy(triggerAtMs = nextMs)
                    db.upsert(updated)
                    TaskScheduler.scheduleTask(appCtx, updated)
                }

                val snapshot = TaskScheduler.captureDeviceSnapshot(appCtx)
                val outcome = ScheduleCalculator.evaluateConditions(task, snapshot)
                when (outcome) {
                    ConditionOutcome.RUN_NOW -> launchTaskSynchronously(appCtx, db, task)

                    ConditionOutcome.QUEUE_FOR_UNLOCK -> {
                        db.markRunResult(
                            task.id,
                            TaskRunStatus.PENDING_UNLOCK,
                            "Waiting for phone unlock",
                            now,
                            now,
                        )
                        // Ensure KeepAliveService is listening for ACTION_USER_PRESENT when enabled.
                        KeepAliveService.sync(appCtx)
                        postActionableNotification(
                            appCtx,
                            task,
                            title = appCtx.getString(R.string.sched_notif_queued_title, task.title),
                            body = appCtx.getString(R.string.sched_notif_queued_body),
                        )
                    }

                    ConditionOutcome.NOTIFY_ONLY -> {
                        db.markRunResult(
                            task.id,
                            TaskRunStatus.PENDING_UNLOCK,
                            "Ready — awaiting tap",
                            now,
                            now,
                        )
                        postActionableNotification(
                            appCtx,
                            task,
                            title = task.title,
                            body = task.prompt.take(120),
                        )
                    }

                    ConditionOutcome.SKIP_LOCKED -> {
                        db.markRunResult(task.id, TaskRunStatus.SKIPPED_LOCKED, "Skipped (screen locked)", now, now)
                    }

                    ConditionOutcome.SKIP_QUIET_HOURS -> {
                        db.markRunResult(task.id, TaskRunStatus.SKIPPED_CONDITION, "Skipped (quiet hours)", now, now)
                    }

                    ConditionOutcome.SKIP_WIFI -> {
                        db.markRunResult(task.id, TaskRunStatus.SKIPPED_CONDITION, "Skipped (no Wi-Fi)", now, now)
                    }

                    ConditionOutcome.SKIP_CHARGING -> {
                        db.markRunResult(task.id, TaskRunStatus.SKIPPED_CONDITION, "Skipped (not charging)", now, now)
                    }

                    ConditionOutcome.SKIP_BATTERY -> {
                        db.markRunResult(
                            task.id,
                            TaskRunStatus.SKIPPED_CONDITION,
                            "Skipped (battery ${snapshot.batteryPct}% < ${task.minBatteryPct}%)",
                            now,
                            now,
                        )
                    }
                }
            }
        }
    }

    private fun launchTaskSynchronously(appCtx: Context, db: ScheduledTaskDatabase, task: ScheduledTask) {
        val now = System.currentTimeMillis()
        // Zero-token offline path: scheduled `routine:<name>` executes locally without starting AI or network.
        val routineQuery = RoutineMatcher.extractScheduledRoutineQuery(task.prompt)
        if (routineQuery != null) {
            val routine = RoutineMatcher.findMatch(routineQuery, RoutineDatabase(appCtx).listAll())
            if (routine != null) {
                val report = RoutineExecutor.executeSync(appCtx, routine)
                db.markRunResult(
                    task.id,
                    if (report.ok) TaskRunStatus.SUCCESS else TaskRunStatus.FAILED,
                    report.summary,
                    now,
                    System.currentTimeMillis(),
                )
                return
            }
            db.markRunResult(task.id, TaskRunStatus.FAILED, "Routine not found: $routineQuery", now, now)
            return
        }
        if (AgentForegroundService.active != null) {
            db.markRunResult(task.id, TaskRunStatus.SKIPPED_CONDITION, "Another HandsOff session was active", now, now)
            return
        }
        val access = ControlAccessibilityService.instance
        if (access == null || !access.canTakeScreenshotNow()) {
            db.markRunResult(task.id, TaskRunStatus.FAILED, "HandsOff Controls not active", now, now)
            postActionableNotification(
                appCtx,
                task,
                title = appCtx.getString(R.string.sched_notif_needs_controls_title, task.title),
                body = appCtx.getString(R.string.sched_notif_needs_controls_body),
            )
            return
        }
        db.markRunResult(task.id, TaskRunStatus.RUNNING, "Running…", now, now)
        try {
            val svcIntent = AgentForegroundService.scheduledTaskIntent(appCtx, task)
            ContextCompat.startForegroundService(appCtx, svcIntent)
        } catch (e: Exception) {
            Log.e("HandsOff", "Could not launch scheduled task ${task.id}", e)
            db.markRunResult(
                task.id,
                TaskRunStatus.FAILED,
                "Could not start: ${e.message ?: e.javaClass.simpleName}",
                now,
                System.currentTimeMillis(),
            )
            postActionableNotification(
                appCtx,
                task,
                title = task.title,
                body = appCtx.getString(R.string.sched_notif_tap_run),
            )
        }
    }

    private fun postActionableNotification(
        context: Context,
        task: ScheduledTask,
        title: String,
        body: String,
    ) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.sched_channel_name),
                NotificationManager.IMPORTANCE_HIGH,
            ),
        )
        val openPi = PendingIntent.getActivity(
            context,
            notifId(task.id),
            Intent(context, ScheduledTasksActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val runPi = PendingIntent.getBroadcast(
            context,
            notifId(task.id) + 1,
            Intent(context, TaskAlarmReceiver::class.java)
                .setAction(TaskScheduler.ACTION_RUN_NOW)
                .putExtra(TaskScheduler.EXTRA_TASK_ID, task.id),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val snoozePi = PendingIntent.getBroadcast(
            context,
            notifId(task.id) + 2,
            Intent(context, TaskAlarmReceiver::class.java)
                .setAction(TaskScheduler.ACTION_SNOOZE_15M)
                .putExtra(TaskScheduler.EXTRA_TASK_ID, task.id),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val skipPi = PendingIntent.getBroadcast(
            context,
            notifId(task.id) + 3,
            Intent(context, TaskAlarmReceiver::class.java)
                .setAction(TaskScheduler.ACTION_SKIP_TASK)
                .putExtra(TaskScheduler.EXTRA_TASK_ID, task.id),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val note = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_handsoff_tile)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(openPi)
            .addAction(0, context.getString(R.string.sched_action_run_now), runPi)
            .addAction(0, context.getString(R.string.sched_action_snooze), snoozePi)
            .addAction(0, context.getString(R.string.sched_action_skip), skipPi)
            .build()
        nm.notify(notifId(task.id), note)
    }

    private fun notifId(taskId: String): Int = 40_000 + (taskId.hashCode() and 0x7FFF)
}
