// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff

import com.balarakesh.handsoff.agent.ActionParser
import com.balarakesh.handsoff.agent.AgentAction
import com.balarakesh.handsoff.scheduler.ConditionOutcome
import com.balarakesh.handsoff.scheduler.DeviceSnapshot
import com.balarakesh.handsoff.scheduler.InMemoryTaskStorage
import com.balarakesh.handsoff.scheduler.LockPolicy
import com.balarakesh.handsoff.scheduler.ScheduleCalculator
import com.balarakesh.handsoff.scheduler.ScheduleType
import com.balarakesh.handsoff.scheduler.ScheduledTask
import com.balarakesh.handsoff.scheduler.ScheduledTaskRun
import com.balarakesh.handsoff.scheduler.TaskRunStatus
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.ZoneId
import java.time.ZonedDateTime

class TaskSchedulerTest {

    private val utc = ZoneId.of("UTC")

    @Test
    fun `computeNextTriggerMs handles ONCE, INTERVAL, DAILY, and WEEKLY`() {
        val base = ZonedDateTime.of(2026, 12, 23, 10, 30, 0, 0, utc) // Wednesday
        val nowMs = base.toInstant().toEpochMilli()

        // ONCE future preserved
        val futureMs = nowMs + 3_600_000L
        val once = ScheduledTask(title = "Once", prompt = "test", scheduleType = ScheduleType.ONCE, triggerAtMs = futureMs)
        assertEquals(futureMs, ScheduleCalculator.computeNextTriggerMs(once, nowMs, utc))

        // INTERVAL clamps minimum to 15m and advances accurately
        val tooShort = ScheduledTask(title = "Fast", prompt = "test", scheduleType = ScheduleType.INTERVAL, intervalMinutes = 5)
        assertEquals(nowMs + 15 * 60_000L, ScheduleCalculator.computeNextTriggerMs(tooShort, nowMs, utc))
        val hourly = ScheduledTask(title = "Hourly", prompt = "test", scheduleType = ScheduleType.INTERVAL, intervalMinutes = 60)
        assertEquals(nowMs + 60 * 60_000L, ScheduleCalculator.computeNextTriggerMs(hourly, nowMs, utc))

        // DAILY before target time -> same day
        val dailyLater = ScheduledTask(title = "Evening", prompt = "test", scheduleType = ScheduleType.DAILY, hourOfDay = 18, minuteOfHour = 15)
        val expectedLater = ZonedDateTime.of(2026, 12, 23, 18, 15, 0, 0, utc).toInstant().toEpochMilli()
        assertEquals(expectedLater, ScheduleCalculator.computeNextTriggerMs(dailyLater, nowMs, utc))

        // DAILY after target time -> next day
        val dailyPast = ScheduledTask(title = "Morning", prompt = "test", scheduleType = ScheduleType.DAILY, hourOfDay = 8, minuteOfHour = 0)
        val expectedPast = ZonedDateTime.of(2026, 12, 24, 8, 0, 0, 0, utc).toInstant().toEpochMilli()
        assertEquals(expectedPast, ScheduleCalculator.computeNextTriggerMs(dailyPast, nowMs, utc))

        // WEEKLY only Friday at 09:00 from Wednesday 10:30 -> Dec 25 (Friday)
        val friMask = ScheduleCalculator.dayBit(DayOfWeek.FRIDAY)
        val weekly = ScheduledTask(title = "Fri", prompt = "test", scheduleType = ScheduleType.WEEKLY, hourOfDay = 9, minuteOfHour = 0, daysMask = friMask)
        val expectedFri = ZonedDateTime.of(2026, 12, 25, 9, 0, 0, 0, utc).toInstant().toEpochMilli()
        assertEquals(expectedFri, ScheduleCalculator.computeNextTriggerMs(weekly, nowMs, utc))
    }

    @Test
    fun `isInQuietHours supports overnight wrap-around and daytime windows`() {
        // Disabled
        assertFalse(ScheduleCalculator.isInQuietHours(2, -1, -1))
        assertFalse(ScheduleCalculator.isInQuietHours(2, 5, 5))

        // Overnight 23..7
        assertTrue(ScheduleCalculator.isInQuietHours(23, 23, 7))
        assertTrue(ScheduleCalculator.isInQuietHours(0, 23, 7))
        assertTrue(ScheduleCalculator.isInQuietHours(6, 23, 7))
        assertFalse(ScheduleCalculator.isInQuietHours(7, 23, 7))
        assertFalse(ScheduleCalculator.isInQuietHours(14, 23, 7))

        // Daytime 13..15
        assertTrue(ScheduleCalculator.isInQuietHours(13, 13, 15))
        assertTrue(ScheduleCalculator.isInQuietHours(14, 13, 15))
        assertFalse(ScheduleCalculator.isInQuietHours(15, 13, 15))
    }

    @Test
    fun `evaluateConditions enforces quiet hours, battery, wifi, charging, and lock policies`() {
        val unlocked = DeviceSnapshot(isLocked = false, isInteractive = true, isWifi = true, isCharging = true, batteryPct = 80, localHour = 12)
        val locked = unlocked.copy(isLocked = true)

        val base = ScheduledTask(
            title = "Job",
            prompt = "Check weather",
            lockPolicy = LockPolicy.RUN_ON_UNLOCK,
            requireWifi = true,
            requireCharging = true,
            minBatteryPct = 20,
            quietStartHour = 23,
            quietEndHour = 7,
        )

        assertEquals(ConditionOutcome.RUN_NOW, ScheduleCalculator.evaluateConditions(base, unlocked))
        assertEquals(ConditionOutcome.SKIP_QUIET_HOURS, ScheduleCalculator.evaluateConditions(base, unlocked.copy(localHour = 2)))
        assertEquals(ConditionOutcome.SKIP_BATTERY, ScheduleCalculator.evaluateConditions(base, unlocked.copy(isCharging = false, batteryPct = 10)))
        assertEquals(ConditionOutcome.SKIP_CHARGING, ScheduleCalculator.evaluateConditions(base, unlocked.copy(isCharging = false)))
        assertEquals(ConditionOutcome.SKIP_WIFI, ScheduleCalculator.evaluateConditions(base, unlocked.copy(isWifi = false)))

        assertEquals(ConditionOutcome.QUEUE_FOR_UNLOCK, ScheduleCalculator.evaluateConditions(base.copy(lockPolicy = LockPolicy.RUN_ON_UNLOCK), locked))
        assertEquals(ConditionOutcome.NOTIFY_ONLY, ScheduleCalculator.evaluateConditions(base.copy(lockPolicy = LockPolicy.NOTIFY_ONLY), locked))
        assertEquals(ConditionOutcome.SKIP_LOCKED, ScheduleCalculator.evaluateConditions(base.copy(lockPolicy = LockPolicy.SKIP_IF_LOCKED), locked))
    }

    @Test
    fun `parseDaysMask and parseTimeOfDay handle English and Arabic inputs`() {
        assertEquals(8 to 30, ScheduleCalculator.parseTimeOfDay("08:30"))
        assertEquals(20 to 15, ScheduleCalculator.parseTimeOfDay("8:15 pm"))
        assertEquals(21 to 0, ScheduleCalculator.parseTimeOfDay("٩:٠٠ م"))
        assertEquals(0 to 5, ScheduleCalculator.parseTimeOfDay("12:05 am"))

        val arMask = ScheduleCalculator.parseDaysMask("الأحد, الثلاثاء, الخميس")
        assertTrue((arMask and ScheduleCalculator.dayBit(DayOfWeek.SUNDAY)) != 0)
        assertTrue((arMask and ScheduleCalculator.dayBit(DayOfWeek.TUESDAY)) != 0)
        assertTrue((arMask and ScheduleCalculator.dayBit(DayOfWeek.THURSDAY)) != 0)
        assertFalse((arMask and ScheduleCalculator.dayBit(DayOfWeek.FRIDAY)) != 0)

        val enMask = ScheduleCalculator.parseDaysMask("mon, wed, fri")
        assertTrue((enMask and ScheduleCalculator.dayBit(DayOfWeek.MONDAY)) != 0)
        assertTrue((enMask and ScheduleCalculator.dayBit(DayOfWeek.WEDNESDAY)) != 0)
        assertTrue((enMask and ScheduleCalculator.dayBit(DayOfWeek.FRIDAY)) != 0)
    }

    @Test
    fun `InMemoryTaskStorage caps history at 20 runs and tracks pending unlock`() {
        val store = InMemoryTaskStorage()
        val task = ScheduledTask(title = "Hourly", prompt = "check", scheduleType = ScheduleType.INTERVAL)
        store.upsert(task)
        repeat(25) { idx ->
            store.recordRun(
                ScheduledTaskRun(
                    taskId = task.id,
                    startedAt = idx * 1000L,
                    finishedAt = idx * 1000L + 500L,
                    status = if (idx % 2 == 0) TaskRunStatus.SUCCESS else TaskRunStatus.SKIPPED_LOCKED,
                    summary = "run $idx",
                ),
            )
        }
        assertEquals(20, store.recentRuns(task.id, limit = 50).size)
        assertEquals(7, store.recentRuns(task.id, limit = 7).size)

        store.setPendingUnlock(task.id, true)
        assertEquals(1, store.loadPendingUnlockTasks().size)
        store.setPendingUnlock(task.id, false)
        assertTrue(store.loadPendingUnlockTasks().isEmpty())
    }

    @Test
    fun `ActionParser parses schedule_task, list_scheduled_tasks, and cancel_scheduled_task`() {
        val sched = ActionParser.parseToolCall(
            "schedule_task",
            JSONObject()
                .put("title", "Hourly Check")
                .put("prompt", "Check battery and show card")
                .put("schedule_type", "interval")
                .put("interval_minutes", 60)
                .put("lock_policy", "skip_if_locked")
                .put("require_wifi", true),
        ) as? AgentAction.ScheduleTask
        assertNotNull(sched)
        assertEquals("Hourly Check", sched!!.title)
        assertEquals("interval", sched.scheduleType)
        assertEquals(60, sched.intervalMinutes)
        assertEquals("skip_if_locked", sched.lockPolicy)
        assertTrue(sched.requireWifi)

        val listAction = ActionParser.parseToolCall("list_scheduled_tasks", JSONObject())
        assertTrue(listAction is AgentAction.ListScheduledTasks)

        val cancelAction = ActionParser.parseToolCall(
            "cancel_scheduled_task",
            JSONObject().put("query", "Hourly"),
        ) as? AgentAction.CancelScheduledTask
        assertNotNull(cancelAction)
        assertEquals("Hourly", cancelAction!!.query)
    }
}
