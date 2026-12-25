// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff

import com.balarakesh.handsoff.agent.ActionParser
import com.balarakesh.handsoff.agent.AgentAction
import com.balarakesh.handsoff.notifications.CapturedNotification
import com.balarakesh.handsoff.notifications.NotificationBuffer
import com.balarakesh.handsoff.notifications.NotificationPrivacyFilter
import com.balarakesh.handsoff.safety.OnDeviceSafetyGate
import com.balarakesh.handsoff.triggers.EventTrigger
import com.balarakesh.handsoff.triggers.TriggerActionKind
import com.balarakesh.handsoff.triggers.TriggerMatcher
import com.balarakesh.handsoff.triggers.TriggerType
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationAndTriggerTest {

    @Test
    fun privacyFilterBlocksBankingManagersSelfAndOtp() {
        assertTrue(NotificationPrivacyFilter.isSensitive("com.egypt.instapay", "Transfer", "Sent 500 EGP"))
        assertTrue(NotificationPrivacyFilter.isSensitive("com.paypal.android.p2pmobile", "Payment", "Received"))
        assertTrue(NotificationPrivacyFilter.isSensitive("com.bitwarden.mobile", "Vault", "Unlocked"))
        assertTrue(NotificationPrivacyFilter.isSensitive("com.balarakesh.handsoff", "HandsOff", "Ready"))
        assertTrue(NotificationPrivacyFilter.isSensitive("com.balarakesh.handsoff.debug", "Beta", "Ready"))
        assertTrue(NotificationPrivacyFilter.isSensitive("com.google.android.apps.messaging", "Verify", "Your OTP code is 482913"))
        assertTrue(NotificationPrivacyFilter.isSensitive("com.google.android.apps.messaging", "تحقق", "رمز التحقق الخاص بك هو 123456"))

        // Normal messages remain visible
        assertFalse(NotificationPrivacyFilter.isSensitive("com.whatsapp", "Ahmed", "On my way in 10 minutes"))
        assertFalse(NotificationPrivacyFilter.isSensitive("org.telegram.messenger", "Team", "Standup starts at 11"))
    }

    @Test
    fun bufferSupportsRingEvictionFilterAndLookup() {
        val buf = NotificationBuffer(maxSize = 3)
        fun notif(id: String, key: String, app: String, title: String, text: String) = CapturedNotification(
            id = id,
            key = key,
            packageName = "com.$app",
            appName = app,
            title = title,
            text = text,
            postedAtMs = 1L,
            canReply = true,
        )

        buf.put(notif("1", "k1", "WhatsApp", "Ali", "Hi"))
        buf.put(notif("2", "k2", "Telegram", "Sara", "Check this"))
        buf.put(notif("3", "k3", "WhatsApp", "Ahmed", "Lunch?"))
        assertEquals(3, buf.size())

        // Update existing key in place
        buf.put(notif("1", "k1", "WhatsApp", "Ali", "Updated"))
        assertEquals(3, buf.size())
        assertEquals("Updated", buf.list().first().text)

        // Evicts eldest ("k2") on 4th distinct key
        buf.put(notif("4", "k4", "Gmail", "Boss", "Report due"))
        assertEquals(3, buf.size())
        assertNull(buf.findByIdOrSender("Sara"))
        assertEquals(1, buf.list(appFilter = "gmail").size)
        assertNotNull(buf.findByIdOrSender("ahmed"))
    }

    @Test
    fun triggerMatcherChecksTypeFilterEnabledAndCooldown() {
        val base = EventTrigger(
            name = "Delivery Alert",
            type = TriggerType.NOTIFICATION_MATCH,
            matchValue = "delivery",
            actionKind = TriggerActionKind.AI_PROMPT,
            prompt = "Summarize {event}",
            cooldownSec = 60,
            lastFiredMs = 100_000L,
        )

        // Wrong type
        assertFalse(TriggerMatcher.matches(base, TriggerType.WIFI_CONNECTED, "delivery", 200_000L))
        // Inside cooldown
        assertFalse(TriggerMatcher.matches(base, TriggerType.NOTIFICATION_MATCH, "Your delivery arrived", 120_000L))
        // After cooldown with case-insensitive match
        assertTrue(TriggerMatcher.matches(base, TriggerType.NOTIFICATION_MATCH, "Your DELIVERY arrived", 160_000L))
        // Non-matching payload
        assertFalse(TriggerMatcher.matches(base, TriggerType.NOTIFICATION_MATCH, "Hello world", 200_000L))
        // Disabled trigger never fires
        assertFalse(TriggerMatcher.matches(base.copy(enabled = false), TriggerType.NOTIFICATION_MATCH, "delivery", 200_000L))
        // Blank matchValue acts as wildcard
        val anyPower = base.copy(type = TriggerType.POWER_CONNECTED, matchValue = "", lastFiredMs = 0L)
        assertTrue(TriggerMatcher.matches(anyPower, TriggerType.POWER_CONNECTED, "Power connected", 50_000L))
    }

    @Test
    fun actionParserAndSafetyGateHandleNotificationTools() {
        val listAction = ActionParser.parseToolCall("list_notifications", JSONObject().put("app_filter", "WhatsApp"))
        assertTrue(listAction is AgentAction.ListNotifications)
        assertEquals("WhatsApp", (listAction as AgentAction.ListNotifications).appFilter)

        val replyAction = ActionParser.parseToolCall(
            "reply_notification",
            JSONObject().put("notification_id", "abc123").put("message", "On my way"),
        )
        assertTrue(replyAction is AgentAction.ReplyNotification)
        assertEquals("abc123", (replyAction as AgentAction.ReplyNotification).target)
        assertEquals("On my way", replyAction.message)

        val dismissAction = ActionParser.parseToolCall(
            "dismiss_notification",
            JSONObject().put("notification_id", "abc123"),
        )
        assertTrue(dismissAction is AgentAction.DismissNotification)

        assertEquals(
            OnDeviceSafetyGate.Decision.ALLOW,
            OnDeviceSafetyGate.evaluate("list_notifications", "com.whatsapp").decision,
        )
        assertEquals(
            OnDeviceSafetyGate.Decision.ALLOW,
            OnDeviceSafetyGate.evaluate("dismiss_notification", "com.whatsapp").decision,
        )
        assertEquals(
            OnDeviceSafetyGate.Decision.CONFIRM,
            OnDeviceSafetyGate.evaluate("reply_notification", "com.whatsapp").decision,
        )
    }
}
