// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.notifications

import com.balarakesh.handsoff.input.SystemGuards

/**
 * In-memory snapshot of a posted notification. Never persisted to disk for privacy.
 */
data class CapturedNotification(
    val id: String,
    val key: String,
    val packageName: String,
    val appName: String,
    val title: String,
    val text: String,
    val postedAtMs: Long,
    val canReply: Boolean,
    val conversationTitle: String = "",
)

/**
 * Pure-Kotlin privacy shield that keeps banking notifications, password managers,
 * HandsOff's own UI alerts, and OTP/verification codes out of the agent buffer.
 */
object NotificationPrivacyFilter {
    private val SELF_PACKAGES = setOf(
        "com.balarakesh.handsoff",
        "com.balarakesh.handsoff.debug",
    )

    private val SENSITIVE_PACKAGE_SUBSTRINGS = listOf(
        "bank",
        "wallet",
        "paypal",
        "instapay",
        "vodafonecash",
        "fawry",
        "authenticator",
        "1password",
        "bitwarden",
        "keepass",
        "lastpass",
        "dashlane",
        "stripe",
        "wise",
        "revolut",
        "binance",
        "coinbase",
    )

    private val OTP_KEYWORD_RE = Regex(
        "(\\botp\\b|\\bcode\\b|\\bverify\\b|\\bverification\\b|\\bpin\\b|\\bpasscode\\b|" +
            "رمز|التحقق|كود|تفعيل|سري)",
        RegexOption.IGNORE_CASE,
    )

    private val OTP_DIGITS_RE = Regex("\\b\\d{4,8}\\b")

    fun isSensitive(packageName: String, title: String, text: String): Boolean {
        val pkg = packageName.trim().lowercase()
        if (pkg in SELF_PACKAGES) return true
        if (SystemGuards.isBlockedPackage(pkg)) return true
        if (SENSITIVE_PACKAGE_SUBSTRINGS.any { it in pkg }) return true
        val combined = "$title $text"
        return OTP_KEYWORD_RE.containsMatchIn(combined) && OTP_DIGITS_RE.containsMatchIn(combined)
    }
}

/**
 * Thread-safe bounded ring buffer of active notifications kept strictly in RAM.
 */
class NotificationBuffer(private val maxSize: Int = 30) {
    private val entries = LinkedHashMap<String, CapturedNotification>(maxSize, 0.75f, false)

    @Synchronized
    fun put(notification: CapturedNotification) {
        entries.remove(notification.key)
        entries[notification.key] = notification
        while (entries.size > maxSize) {
            val eldestKey = entries.entries.iterator().next().key
            entries.remove(eldestKey)
        }
    }

    @Synchronized
    fun removeByKey(key: String): CapturedNotification? = entries.remove(key)

    @Synchronized
    fun list(appFilter: String = "", limit: Int = 15): List<CapturedNotification> {
        val needle = appFilter.trim().lowercase()
        return entries.values
            .toList()
            .asReversed()
            .filter { notif ->
                needle.isEmpty() ||
                    notif.appName.lowercase().contains(needle) ||
                    notif.packageName.lowercase().contains(needle) ||
                    notif.title.lowercase().contains(needle)
            }
            .take(limit.coerceIn(1, maxSize))
    }

    @Synchronized
    fun findByIdOrSender(query: String): CapturedNotification? {
        val q = query.trim()
        if (q.isEmpty()) return null
        val lower = q.lowercase()
        val all = entries.values.toList().asReversed()
        return all.firstOrNull { it.id.equals(q, ignoreCase = true) || it.key == q }
            ?: all.firstOrNull { it.title.equals(q, ignoreCase = true) || it.conversationTitle.equals(q, ignoreCase = true) }
            ?: all.firstOrNull {
                it.title.lowercase().contains(lower) ||
                    it.conversationTitle.lowercase().contains(lower) ||
                    it.appName.lowercase().contains(lower)
            }
    }

    @Synchronized
    fun clear() {
        entries.clear()
    }

    @Synchronized
    fun size(): Int = entries.size
}
