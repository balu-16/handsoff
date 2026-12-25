// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.scheduler

import java.util.UUID

enum class ScheduleType(val id: String) {
    ONCE("once"),
    INTERVAL("interval"),
    DAILY("daily"),
    WEEKLY("weekly"),
    ;

    companion object {
        fun fromId(raw: String?): ScheduleType = when (raw?.trim()?.lowercase()) {
            "once", "one_time", "delay" -> ONCE
            "interval", "hourly", "repeat", "every" -> INTERVAL
            "weekly", "week" -> WEEKLY
            else -> DAILY
        }
    }
}

enum class LockPolicy(val id: String) {
    /** Wait quietly and execute automatically the moment the user unlocks the phone. */
    RUN_ON_UNLOCK("run_on_unlock"),

    /** Show an actionable notification with Run Now / Snooze 15m / Skip buttons. */
    NOTIFY_ONLY("notify_only"),

    /** Skip this run silently if the phone is locked (great for hourly checks). */
    SKIP_IF_LOCKED("skip_if_locked"),
    ;

    companion object {
        fun fromId(raw: String?): LockPolicy = when (raw?.trim()?.lowercase()) {
            "notify_only", "notify", "ask" -> NOTIFY_ONLY
            "skip_if_locked", "skip", "silent_skip" -> SKIP_IF_LOCKED
            else -> RUN_ON_UNLOCK
        }
    }
}

enum class TaskRunStatus(val id: String) {
    IDLE("IDLE"),
    RUNNING("RUNNING"),
    SUCCESS("SUCCESS"),
    FAILED("FAILED"),
    PENDING_UNLOCK("PENDING_UNLOCK"),
    SKIPPED_LOCKED("SKIPPED_LOCKED"),
    SKIPPED_CONDITION("SKIPPED_CONDITION"),
    ;

    companion object {
        fun fromId(raw: String?): TaskRunStatus =
            entries.firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) } ?: IDLE
    }
}

data class ScheduledTask(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val prompt: String,
    val enabled: Boolean = true,
    val scheduleType: ScheduleType = ScheduleType.DAILY,
    val triggerAtMs: Long = 0L,
    val intervalMinutes: Int = 60,
    val hourOfDay: Int = 8,
    val minuteOfHour: Int = 0,
    /** 7-bit mask: bit 0 = Sunday .. bit 6 = Saturday. */
    val daysMask: Int = ALL_DAYS_MASK,
    val lockPolicy: LockPolicy = LockPolicy.RUN_ON_UNLOCK,
    val requireWifi: Boolean = false,
    val requireCharging: Boolean = false,
    val minBatteryPct: Int = 15,
    /** `-1` disables quiet hours; otherwise skip inside `[quietStartHour, quietEndHour)`. */
    val quietStartHour: Int = -1,
    val quietEndHour: Int = -1,
    val pendingUnlock: Boolean = false,
    val lastStatus: TaskRunStatus = TaskRunStatus.IDLE,
    val lastRunAt: Long = 0L,
    val lastSummary: String = "",
    val runCount: Int = 0,
    val createdAt: Long = System.currentTimeMillis(),
) {
    companion object {
        const val ALL_DAYS_MASK = 0b111_1111 // 127
        const val MIN_INTERVAL_MINUTES = 15
        const val MAX_INTERVAL_MINUTES = 1440
    }
}

data class ScheduledTaskRun(
    val id: String = UUID.randomUUID().toString(),
    val taskId: String,
    val startedAt: Long,
    val finishedAt: Long,
    val status: TaskRunStatus,
    val summary: String,
)

data class DeviceSnapshot(
    val isLocked: Boolean,
    val isInteractive: Boolean,
    val isWifi: Boolean,
    val isCharging: Boolean,
    val batteryPct: Int,
    val localHour: Int,
)

enum class ConditionOutcome {
    RUN_NOW,
    QUEUE_FOR_UNLOCK,
    NOTIFY_ONLY,
    SKIP_LOCKED,
    SKIP_QUIET_HOURS,
    SKIP_WIFI,
    SKIP_CHARGING,
    SKIP_BATTERY,
}
