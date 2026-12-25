// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.scheduler

import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale

/**
 * Pure-Kotlin schedule math, quiet-hours logic, condition evaluator, and bilingual
 * schedule label formatter. 100% JVM unit-testable with zero Android dependencies.
 */
object ScheduleCalculator {

    fun dayBit(dayOfWeek: DayOfWeek): Int = when (dayOfWeek) {
        DayOfWeek.SUNDAY -> 1 shl 0
        DayOfWeek.MONDAY -> 1 shl 1
        DayOfWeek.TUESDAY -> 1 shl 2
        DayOfWeek.WEDNESDAY -> 1 shl 3
        DayOfWeek.THURSDAY -> 1 shl 4
        DayOfWeek.FRIDAY -> 1 shl 5
        DayOfWeek.SATURDAY -> 1 shl 6
    }

    /**
     * Computes the next fire timestamp (epoch ms) strictly after [nowMs].
     * For [ScheduleType.ONCE], preserves [task.triggerAtMs] if it is still in the future,
     * otherwise falls back to `nowMs + 60_000L`.
     */
    fun computeNextTriggerMs(
        task: ScheduledTask,
        nowMs: Long,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): Long {
        val hour = task.hourOfDay.coerceIn(0, 23)
        val minute = task.minuteOfHour.coerceIn(0, 59)
        return when (task.scheduleType) {
            ScheduleType.ONCE -> if (task.triggerAtMs > nowMs + 1_000L) task.triggerAtMs else nowMs + 60_000L
            ScheduleType.INTERVAL -> {
                val mins = task.intervalMinutes.coerceIn(
                    ScheduledTask.MIN_INTERVAL_MINUTES,
                    ScheduledTask.MAX_INTERVAL_MINUTES,
                )
                nowMs + mins * 60_000L
            }
            ScheduleType.DAILY -> {
                val now = Instant.ofEpochMilli(nowMs).atZone(zoneId)
                var candidate = now.withHour(hour).withMinute(minute).withSecond(0).withNano(0)
                if (!candidate.toInstant().toEpochMilli().let { it > nowMs + 1_000L }) {
                    candidate = candidate.plusDays(1)
                }
                candidate.toInstant().toEpochMilli()
            }
            ScheduleType.WEEKLY -> {
                val mask = task.daysMask.takeIf { (it and ScheduledTask.ALL_DAYS_MASK) != 0 }
                    ?: ScheduledTask.ALL_DAYS_MASK
                val now = Instant.ofEpochMilli(nowMs).atZone(zoneId)
                for (offset in 0..7) {
                    val candidate: ZonedDateTime = now.plusDays(offset.toLong())
                        .withHour(hour).withMinute(minute).withSecond(0).withNano(0)
                    val bit = dayBit(candidate.dayOfWeek)
                    if ((mask and bit) != 0 && candidate.toInstant().toEpochMilli() > nowMs + 1_000L) {
                        return candidate.toInstant().toEpochMilli()
                    }
                }
                now.plusDays(7).withHour(hour).withMinute(minute).withSecond(0).withNano(0)
                    .toInstant().toEpochMilli()
            }
        }
    }

    /**
     * Checks whether [hour] (0..23) falls inside `[startHour, endHour)`.
     * Supports overnight wrap-around (e.g. `23..7`), daytime windows (`13..15`),
     * and returns `false` when disabled (`startHour < 0 || endHour < 0 || startHour == endHour`).
     */
    fun isInQuietHours(hour: Int, startHour: Int, endHour: Int): Boolean {
        if (startHour < 0 || endHour < 0 || startHour == endHour) return false
        val h = ((hour % 24) + 24) % 24
        val s = startHour.coerceIn(0, 23)
        val e = endHour.coerceIn(0, 23)
        return if (s < e) {
            h in s until e
        } else {
            h >= s || h < e
        }
    }

    fun evaluateConditions(task: ScheduledTask, snapshot: DeviceSnapshot): ConditionOutcome {
        if (isInQuietHours(snapshot.localHour, task.quietStartHour, task.quietEndHour)) {
            return ConditionOutcome.SKIP_QUIET_HOURS
        }
        if (task.minBatteryPct > 0 && !snapshot.isCharging && snapshot.batteryPct in 0 until task.minBatteryPct) {
            return ConditionOutcome.SKIP_BATTERY
        }
        if (task.requireCharging && !snapshot.isCharging) {
            return ConditionOutcome.SKIP_CHARGING
        }
        if (task.requireWifi && !snapshot.isWifi) {
            return ConditionOutcome.SKIP_WIFI
        }
        if (snapshot.isLocked || !snapshot.isInteractive) {
            return when (task.lockPolicy) {
                LockPolicy.RUN_ON_UNLOCK -> ConditionOutcome.QUEUE_FOR_UNLOCK
                LockPolicy.NOTIFY_ONLY -> ConditionOutcome.NOTIFY_ONLY
                LockPolicy.SKIP_IF_LOCKED -> ConditionOutcome.SKIP_LOCKED
            }
        }
        return ConditionOutcome.RUN_NOW
    }

    /**
     * Parses `HH:MM` (24h, supports Arabic-Indic digits) into `(hour, minute)`.
     */
    fun parseTimeOfDay(raw: String?): Pair<Int, Int>? {
        if (raw.isNullOrBlank()) return null
        val normalized = normalizeDigits(raw.trim()).lowercase()
        val match = Regex("""(\d{1,2})\s*[:.]\s*(\d{2})(?:\s*(am|pm|ص|م))?""").find(normalized)
            ?: Regex("""^(\d{1,2})\s*(am|pm|ص|م)$""").find(normalized)
            ?: return null
        var h = match.groupValues[1].toIntOrNull() ?: return null
        val m = if (match.groupValues.size >= 4) match.groupValues[2].toIntOrNull() ?: 0 else 0
        val meridiem = if (match.groupValues.size >= 4) match.groupValues[3] else match.groupValues[2]
        if (meridiem == "pm" || meridiem == "م") {
            if (h in 1..11) h += 12
        } else if (meridiem == "am" || meridiem == "ص") {
            if (h == 12) h = 0
        }
        if (h !in 0..23 || m !in 0..59) return null
        return h to m
    }

    /**
     * Parses English and Arabic day names/aliases into a 7-bit Sunday-first mask.
     * Defaults to [ScheduledTask.ALL_DAYS_MASK] when blank or unrecognized.
     */
    fun parseDaysMask(spec: String?): Int {
        if (spec.isNullOrBlank()) return ScheduledTask.ALL_DAYS_MASK
        val lower = spec.trim().lowercase(Locale.ROOT)
        if (lower.contains("daily") || lower.contains("every day") || lower.contains("يوم") || lower == "all") {
            return ScheduledTask.ALL_DAYS_MASK
        }
        if (lower.contains("weekday") || lower.contains("أيام العمل") || lower.contains("ايام العمل")) {
            // Sun–Thu for Arabic context? Wait: standard Mon–Fri if English "weekday"
            return if (lower.contains("عمل")) {
                (1 shl 0) or (1 shl 1) or (1 shl 2) or (1 shl 3) or (1 shl 4)
            } else {
                (1 shl 1) or (1 shl 2) or (1 shl 3) or (1 shl 4) or (1 shl 5)
            }
        }
        if (lower.contains("weekend") || lower.contains("نهاية الأسبوع") || lower.contains("الويك اند")) {
            return if (lower.contains("أسبوع") || lower.contains("ويك")) {
                (1 shl 5) or (1 shl 6)
            } else {
                (1 shl 0) or (1 shl 6)
            }
        }
        var mask = 0
        if (Regex("""\bsun|\bsunday|الأحد|الاحد|احد|أحد""").containsMatchIn(lower)) mask = mask or (1 shl 0)
        if (Regex("""\bmon|\bmonday|الاثنين|الإثنين|اثنين|إثنين""").containsMatchIn(lower)) mask = mask or (1 shl 1)
        if (Regex("""\btue|\btuesday|الثلاثاء|ثلاثاء""").containsMatchIn(lower)) mask = mask or (1 shl 2)
        if (Regex("""\bwed|\bwednesday|الأربعاء|الاربعاء|اربعاء|أربعاء""").containsMatchIn(lower)) mask = mask or (1 shl 3)
        if (Regex("""\bthu|\bthursday|الخميس|خميس""").containsMatchIn(lower)) mask = mask or (1 shl 4)
        if (Regex("""\bfri|\bfriday|الجمعة|جمعة|الجمعه|جمعه""").containsMatchIn(lower)) mask = mask or (1 shl 5)
        if (Regex("""\bsat|\bsaturday|السبت|سبت""").containsMatchIn(lower)) mask = mask or (1 shl 6)
        return if (mask == 0) ScheduledTask.ALL_DAYS_MASK else mask
    }

    fun formatScheduleBadge(task: ScheduledTask, isArabic: Boolean): String {
        val hhmm = String.format(Locale.US, "%02d:%02d", task.hourOfDay, task.minuteOfHour)
        return when (task.scheduleType) {
            ScheduleType.ONCE -> if (isArabic) "مرة واحدة" else "Once"
            ScheduleType.INTERVAL -> {
                val mins = task.intervalMinutes
                when {
                    mins == 60 -> if (isArabic) "كل ساعة" else "Every 1h"
                    mins % 60 == 0 -> if (isArabic) "كل ${mins / 60} س" else "Every ${mins / 60}h"
                    else -> if (isArabic) "كل $mins د" else "Every ${mins}m"
                }
            }
            ScheduleType.DAILY -> if (isArabic) "يومياً $hhmm" else "Daily $hhmm"
            ScheduleType.WEEKLY -> {
                val labels = if (isArabic) {
                    listOf("ح", "ن", "ث", "ر", "خ", "ج", "س")
                } else {
                    listOf("Su", "Mo", "Tu", "We", "Th", "Fr", "Sa")
                }
                val active = (0..6).filter { (task.daysMask and (1 shl it)) != 0 }.map { labels[it] }
                val days = if (active.size == 7) {
                    if (isArabic) "يومياً" else "Daily"
                } else {
                    active.joinToString("/")
                }
                "$days $hhmm"
            }
        }
    }

    fun formatCountdown(triggerAtMs: Long, nowMs: Long, isArabic: Boolean): String {
        val diffMs = triggerAtMs - nowMs
        if (diffMs <= 60_000L) return if (isArabic) "خلال أقل من دقيقة" else "In < 1m"
        val totalMin = diffMs / 60_000L
        val days = totalMin / (24 * 60)
        val hours = (totalMin % (24 * 60)) / 60
        val mins = totalMin % 60
        return when {
            days > 0 -> if (isArabic) "بعد ${days}ي ${hours}س" else "In ${days}d ${hours}h"
            hours > 0 -> if (isArabic) "بعد ${hours}س ${mins}د" else "In ${hours}h ${mins}m"
            else -> if (isArabic) "بعد ${mins}د" else "In ${mins}m"
        }
    }

    fun normalizeDigits(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input) {
            when (ch) {
                in '٠'..'٩' -> sb.append('0' + (ch - '٠'))
                in '۰'..'۹' -> sb.append('0' + (ch - '۰'))
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }
}
