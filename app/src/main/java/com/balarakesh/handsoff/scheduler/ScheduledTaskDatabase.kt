// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.scheduler

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/** Persistence abstraction so task scheduling logic stays JVM unit-testable. */
interface ScheduledTaskStorage {
    fun upsert(task: ScheduledTask)
    fun get(id: String): ScheduledTask?
    fun listAll(): List<ScheduledTask>
    fun delete(id: String): Boolean
    fun recordRun(run: ScheduledTaskRun)
    fun recentRuns(taskId: String, limit: Int = 7): List<ScheduledTaskRun>
    fun loadPendingUnlockTasks(): List<ScheduledTask>
    fun setPendingUnlock(taskId: String, pending: Boolean)
}

/** In-memory storage for unit tests. */
class InMemoryTaskStorage : ScheduledTaskStorage {
    private val tasks = LinkedHashMap<String, ScheduledTask>()
    private val runs = mutableListOf<ScheduledTaskRun>()

    override fun upsert(task: ScheduledTask) {
        tasks[task.id] = task
    }

    override fun get(id: String): ScheduledTask? = tasks[id]

    override fun listAll(): List<ScheduledTask> =
        tasks.values.sortedByDescending { it.createdAt }

    override fun delete(id: String): Boolean {
        runs.removeAll { it.taskId == id }
        return tasks.remove(id) != null
    }

    override fun recordRun(run: ScheduledTaskRun) {
        runs.add(0, run)
        val taskRuns = runs.filter { it.taskId == run.taskId }
        if (taskRuns.size > 20) {
            val dropIds = taskRuns.drop(20).map { it.id }.toSet()
            runs.removeAll { it.id in dropIds }
        }
    }

    override fun recentRuns(taskId: String, limit: Int): List<ScheduledTaskRun> =
        runs.filter { it.taskId == taskId }.sortedByDescending { it.startedAt }.take(limit)

    override fun loadPendingUnlockTasks(): List<ScheduledTask> =
        tasks.values.filter { it.enabled && it.pendingUnlock }.sortedBy { it.triggerAtMs }

    override fun setPendingUnlock(taskId: String, pending: Boolean) {
        val current = tasks[taskId] ?: return
        tasks[taskId] = current.copy(pendingUnlock = pending)
    }
}

/**
 * Lightweight private on-device SQLite database (`handsoff_tasks.db`).
 * Stores scheduled tasks and last 20 execution logs per task for status dots and auditing.
 */
class ScheduledTaskDatabase(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION),
    ScheduledTaskStorage {

    companion object {
        private const val DB_NAME = "handsoff_tasks.db"
        private const val DB_VERSION = 1
        private const val MAX_RUNS_PER_TASK = 20
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS scheduled_tasks (
                id TEXT PRIMARY KEY,
                title TEXT NOT NULL,
                prompt TEXT NOT NULL,
                enabled INTEGER NOT NULL DEFAULT 1,
                schedule_type TEXT NOT NULL,
                trigger_at_ms INTEGER NOT NULL,
                interval_minutes INTEGER NOT NULL DEFAULT 60,
                hour_of_day INTEGER NOT NULL DEFAULT 8,
                minute_of_hour INTEGER NOT NULL DEFAULT 0,
                days_mask INTEGER NOT NULL DEFAULT 127,
                lock_policy TEXT NOT NULL DEFAULT 'RUN_ON_UNLOCK',
                require_wifi INTEGER NOT NULL DEFAULT 0,
                require_charging INTEGER NOT NULL DEFAULT 0,
                min_battery_pct INTEGER NOT NULL DEFAULT 15,
                quiet_start_hour INTEGER NOT NULL DEFAULT -1,
                quiet_end_hour INTEGER NOT NULL DEFAULT -1,
                pending_unlock INTEGER NOT NULL DEFAULT 0,
                last_status TEXT NOT NULL DEFAULT 'IDLE',
                last_run_at INTEGER NOT NULL DEFAULT 0,
                last_summary TEXT NOT NULL DEFAULT '',
                run_count INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS scheduled_task_runs (
                id TEXT PRIMARY KEY,
                task_id TEXT NOT NULL,
                started_at INTEGER NOT NULL,
                finished_at INTEGER NOT NULL,
                status TEXT NOT NULL,
                summary TEXT NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_task_runs_task_started ON scheduled_task_runs(task_id, started_at DESC)",
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        onCreate(db)
    }

    override fun upsert(task: ScheduledTask) {
        val values = ContentValues().apply {
            put("id", task.id)
            put("title", task.title.trim())
            put("prompt", task.prompt.trim())
            put("enabled", if (task.enabled) 1 else 0)
            put("schedule_type", task.scheduleType.name)
            put("trigger_at_ms", task.triggerAtMs)
            put("interval_minutes", task.intervalMinutes.coerceIn(ScheduledTask.MIN_INTERVAL_MINUTES, ScheduledTask.MAX_INTERVAL_MINUTES))
            put("hour_of_day", task.hourOfDay.coerceIn(0, 23))
            put("minute_of_hour", task.minuteOfHour.coerceIn(0, 59))
            put("days_mask", task.daysMask and ScheduledTask.ALL_DAYS_MASK)
            put("lock_policy", task.lockPolicy.name)
            put("require_wifi", if (task.requireWifi) 1 else 0)
            put("require_charging", if (task.requireCharging) 1 else 0)
            put("min_battery_pct", task.minBatteryPct.coerceIn(0, 100))
            put("quiet_start_hour", task.quietStartHour)
            put("quiet_end_hour", task.quietEndHour)
            put("pending_unlock", if (task.pendingUnlock) 1 else 0)
            put("last_status", task.lastStatus.name)
            put("last_run_at", task.lastRunAt)
            put("last_summary", task.lastSummary.take(400))
            put("run_count", task.runCount)
            put("created_at", task.createdAt)
        }
        writableDatabase.insertWithOnConflict("scheduled_tasks", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    override fun get(id: String): ScheduledTask? {
        readableDatabase.rawQuery(
            "SELECT * FROM scheduled_tasks WHERE id = ? LIMIT 1",
            arrayOf(id),
        ).use { c ->
            return if (c.moveToFirst()) readTask(c) else null
        }
    }

    override fun listAll(): List<ScheduledTask> {
        val out = mutableListOf<ScheduledTask>()
        readableDatabase.rawQuery(
            "SELECT * FROM scheduled_tasks ORDER BY enabled DESC, trigger_at_ms ASC, created_at DESC",
            null,
        ).use { c ->
            while (c.moveToNext()) out += readTask(c)
        }
        return out
    }

    override fun delete(id: String): Boolean {
        val db = writableDatabase
        db.delete("scheduled_task_runs", "task_id = ?", arrayOf(id))
        return db.delete("scheduled_tasks", "id = ?", arrayOf(id)) > 0
    }

    fun deleteMatching(query: String): Int {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return 0
        val matches = listAll().filter {
            it.id.equals(q, ignoreCase = true) ||
                it.title.lowercase().contains(q) ||
                it.prompt.lowercase().contains(q)
        }
        matches.forEach { delete(it.id) }
        return matches.size
    }

    override fun recordRun(run: ScheduledTaskRun) {
        val db = writableDatabase
        val values = ContentValues().apply {
            put("id", run.id)
            put("task_id", run.taskId)
            put("started_at", run.startedAt)
            put("finished_at", run.finishedAt)
            put("status", run.status.name)
            put("summary", run.summary.take(400))
        }
        db.insertWithOnConflict("scheduled_task_runs", null, values, SQLiteDatabase.CONFLICT_REPLACE)
        db.execSQL(
            """
            DELETE FROM scheduled_task_runs
            WHERE task_id = ? AND id NOT IN (
                SELECT id FROM scheduled_task_runs
                WHERE task_id = ?
                ORDER BY started_at DESC
                LIMIT $MAX_RUNS_PER_TASK
            )
            """.trimIndent(),
            arrayOf(run.taskId, run.taskId),
        )
    }

    override fun recentRuns(taskId: String, limit: Int): List<ScheduledTaskRun> {
        val out = mutableListOf<ScheduledTaskRun>()
        readableDatabase.rawQuery(
            "SELECT id, task_id, started_at, finished_at, status, summary FROM scheduled_task_runs WHERE task_id = ? ORDER BY started_at DESC LIMIT ?",
            arrayOf(taskId, limit.coerceIn(1, MAX_RUNS_PER_TASK).toString()),
        ).use { c ->
            while (c.moveToNext()) {
                out += ScheduledTaskRun(
                    id = c.getString(0),
                    taskId = c.getString(1),
                    startedAt = c.getLong(2),
                    finishedAt = c.getLong(3),
                    status = TaskRunStatus.fromId(c.getString(4)),
                    summary = c.getString(5),
                )
            }
        }
        return out
    }

    override fun loadPendingUnlockTasks(): List<ScheduledTask> {
        val out = mutableListOf<ScheduledTask>()
        readableDatabase.rawQuery(
            "SELECT * FROM scheduled_tasks WHERE enabled = 1 AND pending_unlock = 1 ORDER BY trigger_at_ms ASC",
            null,
        ).use { c ->
            while (c.moveToNext()) out += readTask(c)
        }
        return out
    }

    override fun setPendingUnlock(taskId: String, pending: Boolean) {
        val values = ContentValues().apply {
            put("pending_unlock", if (pending) 1 else 0)
        }
        writableDatabase.update("scheduled_tasks", values, "id = ?", arrayOf(taskId))
    }

    fun markRunResult(taskId: String, status: TaskRunStatus, summary: String, startedAt: Long, finishedAt: Long) {
        val existing = get(taskId) ?: return
        upsert(
            existing.copy(
                pendingUnlock = status == TaskRunStatus.PENDING_UNLOCK,
                lastStatus = status,
                lastRunAt = finishedAt,
                lastSummary = summary.take(400),
                runCount = if (status == TaskRunStatus.SUCCESS || status == TaskRunStatus.FAILED) {
                    existing.runCount + 1
                } else {
                    existing.runCount
                },
            ),
        )
        recordRun(
            ScheduledTaskRun(
                taskId = taskId,
                startedAt = startedAt,
                finishedAt = finishedAt,
                status = status,
                summary = summary.take(400),
            ),
        )
    }

    private fun readTask(c: android.database.Cursor): ScheduledTask = ScheduledTask(
        id = c.getString(c.getColumnIndexOrThrow("id")),
        title = c.getString(c.getColumnIndexOrThrow("title")),
        prompt = c.getString(c.getColumnIndexOrThrow("prompt")),
        enabled = c.getInt(c.getColumnIndexOrThrow("enabled")) != 0,
        scheduleType = ScheduleType.fromId(c.getString(c.getColumnIndexOrThrow("schedule_type"))),
        triggerAtMs = c.getLong(c.getColumnIndexOrThrow("trigger_at_ms")),
        intervalMinutes = c.getInt(c.getColumnIndexOrThrow("interval_minutes")),
        hourOfDay = c.getInt(c.getColumnIndexOrThrow("hour_of_day")),
        minuteOfHour = c.getInt(c.getColumnIndexOrThrow("minute_of_hour")),
        daysMask = c.getInt(c.getColumnIndexOrThrow("days_mask")),
        lockPolicy = LockPolicy.fromId(c.getString(c.getColumnIndexOrThrow("lock_policy"))),
        requireWifi = c.getInt(c.getColumnIndexOrThrow("require_wifi")) != 0,
        requireCharging = c.getInt(c.getColumnIndexOrThrow("require_charging")) != 0,
        minBatteryPct = c.getInt(c.getColumnIndexOrThrow("min_battery_pct")),
        quietStartHour = c.getInt(c.getColumnIndexOrThrow("quiet_start_hour")),
        quietEndHour = c.getInt(c.getColumnIndexOrThrow("quiet_end_hour")),
        pendingUnlock = c.getInt(c.getColumnIndexOrThrow("pending_unlock")) != 0,
        lastStatus = TaskRunStatus.fromId(c.getString(c.getColumnIndexOrThrow("last_status"))),
        lastRunAt = c.getLong(c.getColumnIndexOrThrow("last_run_at")),
        lastSummary = c.getString(c.getColumnIndexOrThrow("last_summary")),
        runCount = c.getInt(c.getColumnIndexOrThrow("run_count")),
        createdAt = c.getLong(c.getColumnIndexOrThrow("created_at")),
    )
}
