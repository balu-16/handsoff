// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.memory

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray

/** Persistence abstraction so the memory engine stays 100% unit-testable on the JVM. */
interface MemoryStorage {
    fun load(): MemorySnapshot
    fun save(snapshot: MemorySnapshot)
    fun clear()
}

/** Pure in-memory storage used by unit tests and ephemeral sessions. */
class InMemoryStorage(initial: MemorySnapshot = MemorySnapshot()) : MemoryStorage {
    private var snapshot: MemorySnapshot = initial
    override fun load(): MemorySnapshot = snapshot
    override fun save(snapshot: MemorySnapshot) {
        this.snapshot = snapshot
    }
    override fun clear() {
        snapshot = MemorySnapshot()
    }
}

/**
 * Lightweight on-device SQLite store (`handsoff_memory.db`).
 * Stored strictly inside app-private storage with `allowBackup="false"`,
 * so learned facts and playbooks never leave the phone unless sent in a fenced prompt.
 */
class MemoryDatabase(context: Context) :
    SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION), MemoryStorage {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS memory_facts (
                id TEXT PRIMARY KEY,
                text TEXT NOT NULL,
                source TEXT NOT NULL,
                pinned INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL,
                last_used_at INTEGER NOT NULL,
                uses INTEGER NOT NULL DEFAULT 0,
                category TEXT NOT NULL DEFAULT 'general'
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS app_preferences (
                alias TEXT PRIMARY KEY,
                package_name TEXT NOT NULL,
                label TEXT NOT NULL DEFAULT '',
                uses INTEGER NOT NULL DEFAULT 1,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS app_playbooks (
                id TEXT PRIMARY KEY,
                app_package TEXT NOT NULL,
                task_example TEXT NOT NULL,
                keywords_json TEXT NOT NULL,
                steps_json TEXT NOT NULL,
                successes INTEGER NOT NULL DEFAULT 1,
                failures INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL,
                last_used_at INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS task_episodes (
                id TEXT PRIMARY KEY,
                task TEXT NOT NULL,
                outcome TEXT NOT NULL,
                app_package TEXT,
                success INTEGER NOT NULL DEFAULT 0,
                at INTEGER NOT NULL
            )
            """.trimIndent(),
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            runCatching {
                db.execSQL("ALTER TABLE memory_facts ADD COLUMN category TEXT NOT NULL DEFAULT 'general'")
            }
        }
        onCreate(db)
    }

    override fun load(): MemorySnapshot {
        val db = readableDatabase
        val facts = mutableListOf<MemoryFact>()
        db.rawQuery(
            "SELECT id, text, source, pinned, created_at, last_used_at, uses, category FROM memory_facts ORDER BY pinned DESC, last_used_at DESC",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                val src = runCatching { FactSource.valueOf(c.getString(2)) }.getOrDefault(FactSource.USER)
                facts += MemoryFact(
                    id = c.getString(0),
                    text = c.getString(1),
                    source = src,
                    pinned = c.getInt(3) != 0,
                    createdAt = c.getLong(4),
                    lastUsedAt = c.getLong(5),
                    uses = c.getInt(6),
                    category = if (c.isNull(7)) "general" else c.getString(7).ifBlank { "general" },
                )
            }
        }

        val playbooks = mutableListOf<AppPlaybook>()
        db.rawQuery(
            "SELECT id, app_package, task_example, keywords_json, steps_json, successes, failures, created_at, last_used_at FROM app_playbooks ORDER BY last_used_at DESC",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                playbooks += AppPlaybook(
                    id = c.getString(0),
                    appPackage = c.getString(1),
                    taskExample = c.getString(2),
                    keywords = decodeStringList(c.getString(3)),
                    steps = decodeStringList(c.getString(4)),
                    successes = c.getInt(5),
                    failures = c.getInt(6),
                    createdAt = c.getLong(7),
                    lastUsedAt = c.getLong(8),
                )
            }
        }

        val episodes = mutableListOf<TaskEpisode>()
        db.rawQuery(
            "SELECT id, task, outcome, app_package, success, at FROM task_episodes ORDER BY at DESC",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                episodes += TaskEpisode(
                    id = c.getString(0),
                    task = c.getString(1),
                    outcome = c.getString(2),
                    appPackage = if (c.isNull(3)) null else c.getString(3),
                    success = c.getInt(4) != 0,
                    at = c.getLong(5),
                )
            }
        }
        val preferredApps = mutableListOf<PreferredApp>()
        db.rawQuery(
            "SELECT alias, package_name, label, uses, updated_at FROM app_preferences ORDER BY updated_at DESC",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                preferredApps += PreferredApp(
                    alias = c.getString(0),
                    packageName = c.getString(1),
                    label = c.getString(2),
                    uses = c.getInt(3),
                    updatedAt = c.getLong(4),
                )
            }
        }
        return MemorySnapshot(
            facts = facts,
            playbooks = playbooks,
            episodes = episodes,
            preferredApps = preferredApps,
        )
    }

    override fun save(snapshot: MemorySnapshot) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("memory_facts", null, null)
            db.delete("app_playbooks", null, null)
            db.delete("task_episodes", null, null)
            db.delete("app_preferences", null, null)

            snapshot.facts.forEach { f ->
                db.insert(
                    "memory_facts",
                    null,
                    ContentValues().apply {
                        put("id", f.id)
                        put("text", f.text)
                        put("source", f.source.name)
                        put("pinned", if (f.pinned) 1 else 0)
                        put("created_at", f.createdAt)
                        put("last_used_at", f.lastUsedAt)
                        put("uses", f.uses)
                        put("category", f.category)
                    },
                )
            }
            snapshot.preferredApps.forEach { pref ->
                db.insert(
                    "app_preferences",
                    null,
                    ContentValues().apply {
                        put("alias", pref.alias)
                        put("package_name", pref.packageName)
                        put("label", pref.label)
                        put("uses", pref.uses)
                        put("updated_at", pref.updatedAt)
                    },
                )
            }
            snapshot.playbooks.forEach { p ->
                db.insert(
                    "app_playbooks",
                    null,
                    ContentValues().apply {
                        put("id", p.id)
                        put("app_package", p.appPackage)
                        put("task_example", p.taskExample)
                        put("keywords_json", JSONArray(p.keywords).toString())
                        put("steps_json", JSONArray(p.steps).toString())
                        put("successes", p.successes)
                        put("failures", p.failures)
                        put("created_at", p.createdAt)
                        put("last_used_at", p.lastUsedAt)
                    },
                )
            }
            snapshot.episodes.forEach { e ->
                db.insert(
                    "task_episodes",
                    null,
                    ContentValues().apply {
                        put("id", e.id)
                        put("task", e.task)
                        put("outcome", e.outcome)
                        if (e.appPackage != null) put("app_package", e.appPackage) else putNull("app_package")
                        put("success", if (e.success) 1 else 0)
                        put("at", e.at)
                    },
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun clear() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("memory_facts", null, null)
            db.delete("app_playbooks", null, null)
            db.delete("task_episodes", null, null)
            db.delete("app_preferences", null, null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun decodeStringList(raw: String): List<String> = runCatching {
        val arr = JSONArray(raw)
        buildList(arr.length()) {
            for (i in 0 until arr.length()) {
                val item = arr.optString(i, "").trim()
                if (item.isNotEmpty()) add(item)
            }
        }
    }.getOrDefault(emptyList())

    companion object {
        const val DB_NAME = "handsoff_memory.db"
        const val DB_VERSION = 2
    }
}
