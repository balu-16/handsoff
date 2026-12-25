// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.notifications

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.balarakesh.handsoff.triggers.EventTriggerEngine
import java.util.concurrent.ConcurrentHashMap

/**
 * Optional NotificationListenerService powering Notification Copilot:
 * reads incoming messages into an in-memory ring buffer (zero disk persistence,
 * banking/OTP filtered) and sends instant replies via Android's official RemoteInput.
 */
class HandsOffNotificationListener : NotificationListenerService() {
    data class ReplyHandle(
        val key: String,
        val pendingIntent: PendingIntent,
        val remoteInput: RemoteInput,
    )

    companion object {
        val buffer = NotificationBuffer(30)
        private val replyHandles = ConcurrentHashMap<String, ReplyHandle>()

        @Volatile
        var activeListener: HandsOffNotificationListener? = null
            private set

        fun isEnabled(context: Context): Boolean {
            val flat = runCatching {
                Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
            }.getOrNull().orEmpty()
            return flat.contains(context.packageName)
        }

        fun openAccessSettings(context: Context) {
            runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        }

        fun listActive(appFilter: String = "", limit: Int = 15): List<CapturedNotification> =
            buffer.list(appFilter, limit)

        fun replyTo(context: Context, target: String, message: String): Pair<Boolean, String> {
            val cleanMsg = message.trim()
            if (cleanMsg.isEmpty()) return false to "Reply message cannot be empty."
            val notif = buffer.findByIdOrSender(target)
                ?: return false to "No active notification matching '$target'."
            val handle = replyHandles[notif.id]
                ?: return false to "Notification from '${notif.title.ifBlank { notif.appName }}' does not support direct reply."
            return runCatching {
                val fillIn = Intent()
                val bundle = Bundle().apply {
                    putCharSequence(handle.remoteInput.resultKey, cleanMsg)
                }
                RemoteInput.addResultsToIntent(arrayOf(handle.remoteInput), fillIn, bundle)
                handle.pendingIntent.send(context.applicationContext, 0, fillIn)
                true to "Replied to ${notif.title.ifBlank { notif.appName }} via ${notif.appName}"
            }.getOrElse { err ->
                false to "Direct reply failed: ${err.message ?: err.javaClass.simpleName}"
            }
        }

        fun dismiss(target: String): Pair<Boolean, String> {
            val notif = buffer.findByIdOrSender(target)
                ?: return false to "No active notification matching '$target'."
            val listener = activeListener
                ?: return false to "Notification listener is disconnected."
            return runCatching {
                listener.cancelNotification(notif.key)
                buffer.removeByKey(notif.key)
                replyHandles.remove(notif.id)
                true to "Dismissed notification from ${notif.appName}"
            }.getOrElse { err ->
                false to "Dismiss failed: ${err.message ?: err.javaClass.simpleName}"
            }
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        activeListener = this
        buffer.clear()
        replyHandles.clear()
        runCatching { activeNotifications }.getOrNull()?.forEach { sbn ->
            capture(sbn, dispatchTrigger = false)
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        capture(sbn, dispatchTrigger = true)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        sbn ?: return
        val removed = buffer.removeByKey(sbn.key)
        if (removed != null) {
            replyHandles.remove(removed.id)
        }
    }

    override fun onListenerDisconnected() {
        activeListener = null
        replyHandles.clear()
        super.onListenerDisconnected()
    }

    private fun capture(sbn: StatusBarNotification, dispatchTrigger: Boolean) {
        if (sbn.isOngoing) return
        val notif = sbn.notification ?: return
        if ((notif.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return

        val extras = notif.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim().orEmpty()
        val text = bigText.ifEmpty {
            extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        }
        val convo = extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()?.trim().orEmpty()
        if (title.isEmpty() && text.isEmpty()) return

        val pkg = sbn.packageName.orEmpty()
        if (NotificationPrivacyFilter.isSensitive(pkg, title, text)) return

        val appLabel = runCatching {
            val ai = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(ai).toString()
        }.getOrDefault(pkg.substringAfterLast('.').replaceFirstChar { it.uppercase() })

        val replyPair = extractReplyAction(notif)
        val shortId = Integer.toUnsignedString(sbn.key.hashCode(), 16).take(6)
        val captured = CapturedNotification(
            id = shortId,
            key = sbn.key,
            packageName = pkg,
            appName = appLabel,
            title = title,
            text = text.take(400),
            postedAtMs = sbn.postTime,
            canReply = replyPair != null,
            conversationTitle = convo,
        )
        buffer.put(captured)
        if (replyPair != null) {
            replyHandles[shortId] = ReplyHandle(sbn.key, replyPair.first, replyPair.second)
        } else {
            replyHandles.remove(shortId)
        }

        if (dispatchTrigger) {
            EventTriggerEngine.onNotificationPosted(applicationContext, captured)
        }
    }

    private fun extractReplyAction(notif: Notification): Pair<PendingIntent, RemoteInput>? {
        val actions = notif.actions ?: return null
        for (action in actions) {
            val pi = action.actionIntent ?: continue
            val inputs = action.remoteInputs ?: continue
            val firstInput = inputs.firstOrNull { it.allowFreeFormInput } ?: inputs.firstOrNull()
            if (firstInput != null) {
                return pi to firstInput
            }
        }
        return null
    }
}
