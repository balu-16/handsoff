// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.balarakesh.handsoff.R
import com.balarakesh.handsoff.accessibility.AccessibilityHealth
import com.balarakesh.handsoff.accessibility.SecureSettingsRebinder
import com.balarakesh.handsoff.providers.ProviderStore
import com.balarakesh.handsoff.scheduler.ScheduledTaskDatabase
import com.balarakesh.handsoff.scheduler.TaskRunStatus
import com.balarakesh.handsoff.triggers.EventTriggerDatabase
import com.balarakesh.handsoff.triggers.SystemEventMonitor
import com.balarakesh.handsoff.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Lightweight, silent opt-in Foreground Service ("Always-Ready Standby") that elevates
 * HandsOff's process priority so OEM task cleaners (HyperOS/MIUI, ColorOS, OneUI) do not
 * kill [ControlAccessibilityService] while idle.
 */
class KeepAliveService : Service() {
    companion object {
        const val CHANNEL_ID = "handsoff_standby"
        const val NOTIFICATION_ID = 2
        const val ACTION_STOP = "com.balarakesh.handsoff.KEEP_ALIVE_STOP"

        @Volatile
        var isRunning: Boolean = false
            private set

        fun sync(context: Context) {
            val appCtx = context.applicationContext
            val keepAliveEnabled = runCatching { ProviderStore(appCtx).load().alwaysReadyKeepAlive }.getOrDefault(false)
            val triggersEnabled = runCatching { EventTriggerDatabase(appCtx).hasEnabledTriggers() }.getOrDefault(false)
            if (keepAliveEnabled || triggersEnabled) {
                runCatching {
                    appCtx.startForegroundService(Intent(appCtx, KeepAliveService::class.java))
                }
            } else {
                stop(appCtx)
            }
        }

        fun stop(context: Context) {
            val appCtx = context.applicationContext
            runCatching { appCtx.stopService(Intent(appCtx, KeepAliveService::class.java)) }
        }
    }

    private val healScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var unlockReceiverRegistered = false

    private val unlockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            if (intent?.action != Intent.ACTION_USER_PRESENT) return
            if (AgentForegroundService.active != null) return
            val access = ControlAccessibilityService.instance ?: return
            if (!access.canTakeScreenshotNow()) return
            val db = ScheduledTaskDatabase(applicationContext)
            val nextPending = db.loadPendingUnlockTasks().firstOrNull() ?: return
            val now = System.currentTimeMillis()
            db.setPendingUnlock(nextPending.id, false)
            db.markRunResult(nextPending.id, TaskRunStatus.RUNNING, "Running after unlock…", now, now)
            runCatching {
                ContextCompat.startForegroundService(
                    applicationContext,
                    AgentForegroundService.scheduledTaskIntent(applicationContext, nextPending),
                )
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            runCatching { ProviderStore(applicationContext).setAlwaysReadyKeepAlive(false) }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val notification = buildNotification()
        val started = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        }.getOrDefault(false)

        if (!started) {
            stopSelf()
            return START_NOT_STICKY
        }

        isRunning = true
        SystemEventMonitor.register(applicationContext)
        if (!unlockReceiverRegistered) {
            val filter = IntentFilter(Intent.ACTION_USER_PRESENT)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(unlockReceiver, filter, RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(unlockReceiver, filter)
            }
            unlockReceiverRegistered = true
        }
        if (ControlAccessibilityService.instance == null &&
            AccessibilityHealth.isEnabledInSettings(applicationContext) &&
            SecureSettingsRebinder.hasPermission(applicationContext)
        ) {
            healScope.launch {
                runCatching { SecureSettingsRebinder.rebindControls(applicationContext) }
            }
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val enabled = runCatching { ProviderStore(applicationContext).load().alwaysReadyKeepAlive }.getOrDefault(false)
        if (enabled) {
            runCatching {
                applicationContext.startForegroundService(Intent(applicationContext, KeepAliveService::class.java))
            }
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        isRunning = false
        SystemEventMonitor.unregister(applicationContext)
        if (unlockReceiverRegistered) {
            runCatching { unregisterReceiver(unlockReceiver) }
            unlockReceiverRegistered = false
        }
        healScope.cancel()
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.keep_alive_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
            enableLights(false)
        }
        nm?.createNotificationChannel(channel)

        val openIntent = PendingIntent.getActivity(
            this,
            10,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val pauseIntent = PendingIntent.getService(
            this,
            11,
            Intent(this, KeepAliveService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_handsoff_tile)
            .setContentTitle(getString(R.string.keep_alive_notif_title))
            .setContentText(getString(R.string.keep_alive_notif_body))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openIntent)
            .addAction(0, getString(R.string.keep_alive_pause_action), pauseIntent)
            .build()
    }
}
