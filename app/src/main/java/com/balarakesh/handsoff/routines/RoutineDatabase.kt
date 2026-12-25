// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.routines

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray

/** Persistence abstraction so routine storage stays JVM unit-testable. */
interface RoutineStorage {
    fun upsert(routine: SavedRoutine)
    fun get(id: String): SavedRoutine?
    fun listAll(): List<SavedRoutine>
    fun delete(id: String): Boolean
    fun recordRun(id: String, atMs: Long)
}

/** Pure in-memory routine storage for JVM unit tests. */
class InMemoryRoutineStorage : RoutineStorage {
    private val map = LinkedHashMap<String, SavedRoutine>()

    override fun upsert(routine: SavedRoutine) {
        map[routine.id] = routine
    }

    override fun get(id: String): SavedRoutine? = map[id]

    override fun listAll(): List<SavedRoutine> =
        map.values.sortedByDescending { it.runCount * 1_000_000_000L + it.createdAt }

    override fun delete(id: String): Boolean = map.remove(id) != null

    override fun recordRun(id: String, atMs: Long) {
        val existing = map[id] ?: return
        map[id] = existing.copy(runCount = existing.runCount + 1, lastRunAt = atMs)
    }
}

/**
 * Private on-device SQLite database (`handsoff_routines.db`) storing
 * 0-token offline multi-step routines.
 */
class RoutineDatabase(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION),
    RoutineStorage {

    companion object {
        private const val DB_NAME = "handsoff_routines.db"
        private const val DB_VERSION = 1
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS saved_routines (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                emoji TEXT NOT NULL DEFAULT '⚡',
                triggers_json TEXT NOT NULL,
                steps_json TEXT NOT NULL,
                run_count INTEGER NOT NULL DEFAULT 0,
                last_run_at INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL
            )
            """.trimIndent(),
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        onCreate(db)
    }

    override fun upsert(routine: SavedRoutine) {
        val triggersJson = JSONArray(routine.triggerPhrases.map { it.trim() }.filter { it.isNotEmpty() }).toString()
        val values = ContentValues().apply {
            put("id", routine.id)
            put("name", routine.name.trim())
            put("emoji", routine.emoji.ifBlank { "⚡" })
            put("triggers_json", triggersJson)
            put("steps_json", RoutineStep.listToJson(routine.steps))
            put("run_count", routine.runCount)
            put("last_run_at", routine.lastRunAt)
            put("created_at", routine.createdAt)
        }
        writableDatabase.insertWithOnConflict("saved_routines", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    override fun get(id: String): SavedRoutine? {
        readableDatabase.rawQuery(
            "SELECT id, name, emoji, triggers_json, steps_json, run_count, last_run_at, created_at FROM saved_routines WHERE id = ? LIMIT 1",
            arrayOf(id),
        ).use { c ->
            return if (c.moveToFirst()) readRow(c) else null
        }
    }

    override fun listAll(): List<SavedRoutine> {
        val out = mutableListOf<SavedRoutine>()
        readableDatabase.rawQuery(
            "SELECT id, name, emoji, triggers_json, steps_json, run_count, last_run_at, created_at FROM saved_routines ORDER BY run_count DESC, created_at DESC",
            null,
        ).use { c ->
            while (c.moveToNext()) out += readRow(c)
        }
        return out
    }

    override fun delete(id: String): Boolean =
        writableDatabase.delete("saved_routines", "id = ?", arrayOf(id)) > 0

    override fun recordRun(id: String, atMs: Long) {
        val existing = get(id) ?: return
        upsert(existing.copy(runCount = existing.runCount + 1, lastRunAt = atMs))
    }

    private fun readRow(c: android.database.Cursor): SavedRoutine {
        val triggersRaw = c.getString(3)
        val triggers = runCatching {
            val arr = JSONArray(triggersRaw)
            List(arr.length()) { idx -> arr.optString(idx) }.filter { it.isNotBlank() }
        }.getOrDefault(emptyList())
        return SavedRoutine(
            id = c.getString(0),
            name = c.getString(1),
            emoji = c.getString(2),
            triggerPhrases = triggers,
            steps = RoutineStep.listFromJson(c.getString(4)),
            runCount = c.getInt(5),
            lastRunAt = c.getLong(6),
            createdAt = c.getLong(7),
        )
    }
}
