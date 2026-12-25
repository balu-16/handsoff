// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.triggers

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * Local SQLite store for Event Triggers (`handsoff_triggers.db`).
 */
class EventTriggerDatabase(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    companion object {
        private const val DB_NAME = "handsoff_triggers.db"
        private const val DB_VERSION = 1
        private const val TABLE = "event_triggers"
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                type TEXT NOT NULL,
                match_value TEXT NOT NULL,
                action_kind TEXT NOT NULL,
                routine_id TEXT NOT NULL,
                prompt TEXT NOT NULL,
                enabled INTEGER NOT NULL,
                cooldown_sec INTEGER NOT NULL,
                last_fired_ms INTEGER NOT NULL,
                fire_count INTEGER NOT NULL,
                created_at_ms INTEGER NOT NULL
            )
            """.trimIndent(),
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    fun listAll(): List<EventTrigger> = queryTriggers(onlyEnabled = false)

    fun listEnabled(): List<EventTrigger> = queryTriggers(onlyEnabled = true)

    fun hasEnabledTriggers(): Boolean {
        return readableDatabase.rawQuery(
            "SELECT COUNT(1) FROM $TABLE WHERE enabled = 1",
            null,
        ).use { c -> c.moveToFirst() && c.getInt(0) > 0 }
    }

    fun upsert(trigger: EventTrigger) {
        val values = ContentValues().apply {
            put("id", trigger.id)
            put("name", trigger.name.trim())
            put("type", trigger.type.id)
            put("match_value", trigger.matchValue.trim())
            put("action_kind", trigger.actionKind.id)
            put("routine_id", trigger.routineId.trim())
            put("prompt", trigger.prompt.trim())
            put("enabled", if (trigger.enabled) 1 else 0)
            put("cooldown_sec", trigger.cooldownSec.coerceIn(0, 86_400))
            put("last_fired_ms", trigger.lastFiredMs)
            put("fire_count", trigger.fireCount)
            put("created_at_ms", trigger.createdAtMs)
        }
        writableDatabase.insertWithOnConflict(TABLE, null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun setEnabled(id: String, enabled: Boolean) {
        val values = ContentValues().apply { put("enabled", if (enabled) 1 else 0) }
        writableDatabase.update(TABLE, values, "id = ?", arrayOf(id))
    }

    fun markFired(id: String, nowMs: Long) {
        writableDatabase.execSQL(
            "UPDATE $TABLE SET last_fired_ms = ?, fire_count = fire_count + 1 WHERE id = ?",
            arrayOf<Any>(nowMs, id),
        )
    }

    fun delete(id: String): Boolean =
        writableDatabase.delete(TABLE, "id = ?", arrayOf(id)) > 0

    private fun queryTriggers(onlyEnabled: Boolean): List<EventTrigger> {
        val sql = if (onlyEnabled) {
            "SELECT * FROM $TABLE WHERE enabled = 1 ORDER BY created_at_ms DESC"
        } else {
            "SELECT * FROM $TABLE ORDER BY created_at_ms DESC"
        }
        val out = mutableListOf<EventTrigger>()
        readableDatabase.rawQuery(sql, null).use { c ->
            while (c.moveToNext()) {
                out += EventTrigger(
                    id = c.getString(c.getColumnIndexOrThrow("id")),
                    name = c.getString(c.getColumnIndexOrThrow("name")),
                    type = TriggerType.fromId(c.getString(c.getColumnIndexOrThrow("type"))),
                    matchValue = c.getString(c.getColumnIndexOrThrow("match_value")),
                    actionKind = TriggerActionKind.fromId(c.getString(c.getColumnIndexOrThrow("action_kind"))),
                    routineId = c.getString(c.getColumnIndexOrThrow("routine_id")),
                    prompt = c.getString(c.getColumnIndexOrThrow("prompt")),
                    enabled = c.getInt(c.getColumnIndexOrThrow("enabled")) != 0,
                    cooldownSec = c.getInt(c.getColumnIndexOrThrow("cooldown_sec")),
                    lastFiredMs = c.getLong(c.getColumnIndexOrThrow("last_fired_ms")),
                    fireCount = c.getInt(c.getColumnIndexOrThrow("fire_count")),
                    createdAtMs = c.getLong(c.getColumnIndexOrThrow("created_at_ms")),
                )
            }
        }
        return out
    }
}
