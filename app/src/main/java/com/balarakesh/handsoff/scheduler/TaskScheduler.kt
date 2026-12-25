// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.scheduler

import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.util.Log
import java.time.LocalTime

/**
 * AlarmManager wrapper for HandsOff's Autonomous Task Scheduler.
 * - Uses `setExactAndAllowWhileIdle` when `SCHEDULE_EXACT_ALARM` is granted on API 31+.
 * - Gracefully falls back to `setAndAllowWhileIdle` (never throws `SecurityException`).
 * - Provides synchronous [captureDeviceSnapshot] safe to call inside `BroadcastReceiver.onReceive`.
 */
object TaskScheduler {
    const val ACTION_FIRE_TASK = "com.balarakesh.handsoff.ACTION_FIRE_TASK"
    const val ACTION_RUN_NOW = "com.balarakesh.handsoff.ACTION_RUN_SCHEDULED_NOW"
    const val ACTION_SNOOZE_15M = "com.balarakesh.handsoff.ACTION_SNOOZE_TASK_15M"
    const val ACTION_SKIP_TASK = "com.balarakesh.handsoff.ACTION_SKIP_TASK"
    const val EXTRA_TASK_ID = "task_id"

    fun canScheduleExactAlarms(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val am = context.getSystemService(AlarmManager::class.java) ?: return false
        return am.canScheduleExactAlarms()
    }

    fun scheduleTask(context: Context, task: ScheduledTask): Boolean {
        val appCtx = context.applicationContext
        val am = appCtx.getSystemService(AlarmManager::class.java) ?: return false
        if (!task.enabled) {
            cancelTask(appCtx, task.id)
            return false
        }
        val triggerAt = if (task.triggerAtMs > System.currentTimeMillis() + 1_000L) {
            task.triggerAtMs
        } else {
            ScheduleCalculator.computeNextTriggerMs(task, System.currentTimeMillis())
        }
        val pi = alarmPendingIntent(appCtx, task.id)
        val exact = canScheduleExactAlarms(appCtx)
        return try {
            if (exact) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            }
            true
        } catch (se: SecurityException) {
            Log.w("HandsOff", "Exact alarm denied; falling back to inexact", se)
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            true
        } catch (e: Exception) {
            Log.e("HandsOff", "Failed to schedule task ${task.id}", e)
            false
        }
    }

    fun scheduleSnooze(context: Context, taskId: String, delayMinutes: Int = 15) {
        val appCtx = context.applicationContext
        val am = appCtx.getSystemService(AlarmManager::class.java) ?: return
        val triggerAt = System.currentTimeMillis() + delayMinutes * 60_000L
        val pi = alarmPendingIntent(appCtx, taskId, requestOffset = 10_000)
        try {
            if (canScheduleExactAlarms(appCtx)) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            }
        } catch (e: Exception) {
            Log.w("HandsOff", "Could not schedule snooze for $taskId", e)
        }
    }

    fun cancelTask(context: Context, taskId: String) {
        val appCtx = context.applicationContext
        val am = appCtx.getSystemService(AlarmManager::class.java) ?: return
        am.cancel(alarmPendingIntent(appCtx, taskId))
        am.cancel(alarmPendingIntent(appCtx, taskId, requestOffset = 10_000))
    }

    fun rescheduleAll(context: Context) {
        val appCtx = context.applicationContext
        val db = ScheduledTaskDatabase(appCtx)
        val now = System.currentTimeMillis()
        db.listAll().filter { it.enabled }.forEach { task ->
            val nextMs = if (task.triggerAtMs > now + 2_000L) {
                task.triggerAtMs
            } else {
                if (task.scheduleType == ScheduleType.ONCE) {
                    // Missed one-time alarm while powered off; disable cleanly instead of firing stale work.
                    db.upsert(task.copy(enabled = false, lastStatus = TaskRunStatus.SKIPPED_CONDITION, lastSummary = "Missed while device was off"))
                    return@forEach
                }
                ScheduleCalculator.computeNextTriggerMs(task, now)
            }
            val updated = task.copy(triggerAtMs = nextMs)
            db.upsert(updated)
            scheduleTask(appCtx, updated)
        }
    }

    fun captureDeviceSnapshot(context: Context): DeviceSnapshot {
        val appCtx = context.applicationContext
        val km = appCtx.getSystemService(KeyguardManager::class.java)
        val pm = appCtx.getSystemService(PowerManager::class.java)
        val isLocked = km?.isKeyguardLocked == true
        val isInteractive = pm?.isInteractive != false

        val cm = appCtx.getSystemService(ConnectivityManager::class.java)
        val caps = cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        val isWifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true ||
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true

        val batteryIntent = appCtx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val batteryPct = if (level >= 0 && scale > 0) (level * 100) / scale else 100
        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL

        return DeviceSnapshot(
            isLocked = isLocked,
            isInteractive = isInteractive,
            isWifi = isWifi,
            isCharging = isCharging,
            batteryPct = batteryPct,
            localHour = LocalTime.now().hour,
        )
    }

    private fun alarmPendingIntent(context: Context, taskId: String, requestOffset: Int = 0): PendingIntent {
        val intent = Intent(context, TaskAlarmReceiver::class.java).apply {
            action = ACTION_FIRE_TASK
            putExtra(EXTRA_TASK_ID, taskId)
        }
        val requestCode = (taskId.hashCode() and 0x00FF_FFFF) + requestOffset
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
