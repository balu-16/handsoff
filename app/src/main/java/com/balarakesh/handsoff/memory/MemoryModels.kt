// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.memory

import org.json.JSONArray
import org.json.JSONObject

enum class FactSource { USER, LEARNED }

/** A durable user preference or fact ("Use WhatsApp for family messages"). */
data class MemoryFact(
    val id: String,
    val text: String,
    val source: FactSource = FactSource.USER,
    val pinned: Boolean = false,
    val createdAt: Long,
    val lastUsedAt: Long = createdAt,
    val uses: Int = 0,
    val category: String = "general",
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("text", text)
        .put("source", source.name)
        .put("pinned", pinned)
        .put("createdAt", createdAt)
        .put("lastUsedAt", lastUsedAt)
        .put("uses", uses)
        .put("category", category)

    companion object {
        fun fromJson(o: JSONObject): MemoryFact? {
            val text = o.optString("text", "").trim()
            if (text.isEmpty()) return null
            return MemoryFact(
                id = o.optString("id", "").ifBlank { MemoryText.newId() },
                text = text,
                source = runCatching { FactSource.valueOf(o.optString("source", "USER")) }.getOrDefault(FactSource.USER),
                pinned = o.optBoolean("pinned", false),
                createdAt = o.optLong("createdAt", 0L),
                lastUsedAt = o.optLong("lastUsedAt", 0L),
                uses = o.optInt("uses", 0),
                category = o.optString("category", "general").trim().ifEmpty { "general" },
            )
        }
    }
}

/** Learned user preference mapping an ambiguous alias (e.g., "whatsapp") to a specific package. */
data class PreferredApp(
    val alias: String,
    val packageName: String,
    val label: String = "",
    val uses: Int = 1,
    val updatedAt: Long = 0L,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("alias", alias)
        .put("packageName", packageName)
        .put("label", label)
        .put("uses", uses)
        .put("updatedAt", updatedAt)

    companion object {
        fun fromJson(o: JSONObject): PreferredApp? {
            val alias = o.optString("alias", "").trim()
            val pkg = o.optString("packageName", "").trim()
            if (alias.isEmpty() || pkg.isEmpty()) return null
            return PreferredApp(
                alias = alias,
                packageName = pkg,
                label = o.optString("label", "").trim(),
                uses = o.optInt("uses", 1).coerceAtLeast(1),
                updatedAt = o.optLong("updatedAt", 0L),
            )
        }
    }
}

/** A distilled, successful multi-step path inside one app, reused as a hint next time. */
data class AppPlaybook(
    val id: String,
    val appPackage: String,
    val taskExample: String,
    val keywords: List<String>,
    val steps: List<String>,
    val successes: Int = 1,
    val failures: Int = 0,
    val createdAt: Long,
    val lastUsedAt: Long = createdAt,
) {
    /** Laplace-smoothed success ratio in 0..1. */
    val confidence: Double get() = (successes + 1.0) / (successes + failures + 2.0)

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("appPackage", appPackage)
        .put("taskExample", taskExample)
        .put("keywords", JSONArray(keywords))
        .put("steps", JSONArray(steps))
        .put("successes", successes)
        .put("failures", failures)
        .put("createdAt", createdAt)
        .put("lastUsedAt", lastUsedAt)

    companion object {
        fun fromJson(o: JSONObject): AppPlaybook? {
            val steps = o.optJSONArray("steps").toStringList()
            if (steps.isEmpty()) return null
            return AppPlaybook(
                id = o.optString("id", "").ifBlank { MemoryText.newId() },
                appPackage = o.optString("appPackage", "unknown"),
                taskExample = o.optString("taskExample", ""),
                keywords = o.optJSONArray("keywords").toStringList(),
                steps = steps,
                successes = o.optInt("successes", 1),
                failures = o.optInt("failures", 0),
                createdAt = o.optLong("createdAt", 0L),
                lastUsedAt = o.optLong("lastUsedAt", 0L),
            )
        }
    }
}

/** A short rolling summary of a recent task so follow-ups like "do that again" work. */
data class TaskEpisode(
    val id: String,
    val task: String,
    val outcome: String,
    val appPackage: String?,
    val success: Boolean,
    val at: Long,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("task", task)
        .put("outcome", outcome)
        .put("appPackage", appPackage ?: JSONObject.NULL)
        .put("success", success)
        .put("at", at)

    companion object {
        fun fromJson(o: JSONObject): TaskEpisode? {
            val task = o.optString("task", "").trim()
            if (task.isEmpty()) return null
            return TaskEpisode(
                id = o.optString("id", "").ifBlank { MemoryText.newId() },
                task = task,
                outcome = o.optString("outcome", ""),
                appPackage = if (o.isNull("appPackage")) null else o.optString("appPackage"),
                success = o.optBoolean("success", false),
                at = o.optLong("at", 0L),
            )
        }
    }
}

/** Everything HandsOff remembers, persisted as one small JSON document. */
data class MemorySnapshot(
    val facts: List<MemoryFact> = emptyList(),
    val playbooks: List<AppPlaybook> = emptyList(),
    val episodes: List<TaskEpisode> = emptyList(),
    val preferredApps: List<PreferredApp> = emptyList(),
) {
    fun toJson(): JSONObject = JSONObject()
        .put("version", 2)
        .put("facts", JSONArray().apply { facts.forEach { put(it.toJson()) } })
        .put("playbooks", JSONArray().apply { playbooks.forEach { put(it.toJson()) } })
        .put("episodes", JSONArray().apply { episodes.forEach { put(it.toJson()) } })
        .put("preferredApps", JSONArray().apply { preferredApps.forEach { put(it.toJson()) } })

    companion object {
        fun fromJson(o: JSONObject): MemorySnapshot = MemorySnapshot(
            facts = o.optJSONArray("facts").mapObjects(MemoryFact::fromJson),
            playbooks = o.optJSONArray("playbooks").mapObjects(AppPlaybook::fromJson),
            episodes = o.optJSONArray("episodes").mapObjects(TaskEpisode::fromJson),
            preferredApps = o.optJSONArray("preferredApps").mapObjects(PreferredApp::fromJson),
        )
    }
}

private fun JSONArray?.toStringList(): List<String> {
    if (this == null) return emptyList()
    val out = ArrayList<String>(length())
    for (i in 0 until length()) {
        val v = optString(i, "").trim()
        if (v.isNotEmpty()) out += v
    }
    return out
}

private fun <T> JSONArray?.mapObjects(parse: (JSONObject) -> T?): List<T> {
    if (this == null) return emptyList()
    val out = ArrayList<T>(length())
    for (i in 0 until length()) {
        val o = optJSONObject(i) ?: continue
        parse(o)?.let(out::add)
    }
    return out
}
