// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.triggers

import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build

/**
 * Dynamically registers lightweight listeners for power, Bluetooth ACL, and Wi-Fi
 * connections while [com.balarakesh.handsoff.service.KeepAliveService] is running.
 */
object SystemEventMonitor {
    @Volatile
    private var registered = false

    private var appContext: Context? = null
    private var receiver: BroadcastReceiver? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    @Synchronized
    fun register(context: Context) {
        if (registered) return
        val appCtx = context.applicationContext
        appContext = appCtx

        val br = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_POWER_CONNECTED ->
                        EventTriggerEngine.onSystemEvent(appCtx, TriggerType.POWER_CONNECTED, "Power connected")
                    Intent.ACTION_POWER_DISCONNECTED ->
                        EventTriggerEngine.onSystemEvent(appCtx, TriggerType.POWER_DISCONNECTED, "Power disconnected")
                    BluetoothDevice.ACTION_ACL_CONNECTED -> {
                        val name = extractBluetoothName(intent)
                        EventTriggerEngine.onSystemEvent(appCtx, TriggerType.BLUETOOTH_CONNECTED, name)
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appCtx.registerReceiver(br, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                appCtx.registerReceiver(br, filter)
            }
            receiver = br
        }

        val cm = appCtx.getSystemService(ConnectivityManager::class.java)
        if (cm != null) {
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    EventTriggerEngine.onSystemEvent(appCtx, TriggerType.WIFI_CONNECTED, "Wi-Fi connected")
                }
            }
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            runCatching {
                cm.registerNetworkCallback(request, cb)
                networkCallback = cb
            }
        }

        registered = true
    }

    @Synchronized
    fun unregister(context: Context? = null) {
        if (!registered) return
        val appCtx = context?.applicationContext ?: appContext
        receiver?.let { br ->
            runCatching { appCtx?.unregisterReceiver(br) }
        }
        receiver = null
        networkCallback?.let { cb ->
            val cm = appCtx?.getSystemService(ConnectivityManager::class.java)
            runCatching { cm?.unregisterNetworkCallback(cb) }
        }
        networkCallback = null
        appContext = null
        registered = false
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun extractBluetoothName(intent: Intent): String = runCatching {
        val device = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }
        device?.name?.takeIf { it.isNotBlank() } ?: "Bluetooth"
    }.getOrDefault("Bluetooth")
}
