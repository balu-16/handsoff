// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.triggers

import java.util.UUID

enum class TriggerType(val id: String) {
    BLUETOOTH_CONNECTED("bluetooth_connected"),
    WIFI_CONNECTED("wifi_connected"),
    POWER_CONNECTED("power_connected"),
    POWER_DISCONNECTED("power_disconnected"),
    NOTIFICATION_MATCH("notification_match"),
    ;

    companion object {
        fun fromId(raw: String): TriggerType =
            entries.firstOrNull { it.id.equals(raw.trim(), ignoreCase = true) } ?: NOTIFICATION_MATCH
    }
}

enum class TriggerActionKind(val id: String) {
    ROUTINE("routine"),
    AI_PROMPT("ai_prompt"),
    ;

    companion object {
        fun fromId(raw: String): TriggerActionKind =
            entries.firstOrNull { it.id.equals(raw.trim(), ignoreCase = true) } ?: AI_PROMPT
    }
}

data class EventTrigger(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val type: TriggerType,
    val matchValue: String = "",
    val actionKind: TriggerActionKind,
    val routineId: String = "",
    val prompt: String = "",
    val enabled: Boolean = true,
    val cooldownSec: Int = 60,
    val lastFiredMs: Long = 0L,
    val fireCount: Int = 0,
    val createdAtMs: Long = System.currentTimeMillis(),
)

/**
 * Pure-Kotlin trigger matcher enforcing enabled state, event type,
 * case-insensitive substring matching, and anti-flap cooldown.
 */
object TriggerMatcher {
    fun matches(
        trigger: EventTrigger,
        eventType: TriggerType,
        eventPayload: String,
        nowMs: Long,
    ): Boolean {
        if (!trigger.enabled) return false
        if (trigger.type != eventType) return false
        val cooldownMs = trigger.cooldownSec.coerceAtLeast(0) * 1000L
        if (trigger.lastFiredMs > 0L && nowMs - trigger.lastFiredMs < cooldownMs) return false
        val needle = trigger.matchValue.trim()
        return needle.isEmpty() || eventPayload.contains(needle, ignoreCase = true)
    }
}
