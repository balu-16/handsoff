// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.accessibility

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.provider.Settings
import com.balarakesh.handsoff.service.ControlAccessibilityService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import kotlin.coroutines.resume

/**
 * Optional, user-consented Shizuku helper that rebinds [ControlAccessibilityService]
 * in ~0.1s when OEM killers (e.g., Xiaomi HyperOS) leave it in a malfunctioning state.
 * Completely inert when Shizuku is not installed or not running.
 */
object ShizukuRebinder {
    const val REQUEST_CODE = 4201
    private const val SERVICE_TAG = "handsoff_ax_rebinder"
    private const val BIND_TIMEOUT_MS = 4_000L
    private val SAFE_COMPONENT_LIST = Regex("^[A-Za-z0-9_.$:/]*$")

    fun isValidServiceList(raw: String): Boolean = SAFE_COMPONENT_LIST.matches(raw)

    /**
     * Removes HandsOff's component (in full or shorthand form) while preserving
     * every other enabled accessibility service in exact order.
     * Returns `(withoutSelf, withSelf)`.
     */
    internal fun buildRebindServiceLists(
        currentEnabled: String?,
        packageName: String,
        serviceClassName: String,
    ): Pair<String, String> {
        val shortClass = if (serviceClassName.startsWith("$packageName.")) {
            serviceClassName.removePrefix(packageName)
        } else {
            serviceClassName
        }
        val expectedFull = "$packageName/$serviceClassName"
        val expectedShort = "$packageName/$shortClass"

        val others = currentEnabled
            .orEmpty()
            .split(':')
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != expectedFull && it != expectedShort }

        val withoutSelf = others.joinToString(":")
        val withSelf = (others + expectedFull).joinToString(":")
        return withoutSelf to withSelf
    }

    fun isShizukuRunning(): Boolean = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    fun hasPermission(): Boolean = runCatching {
        Shizuku.pingBinder() &&
            !Shizuku.isPreV11() &&
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    fun requestPermission(): Boolean = runCatching {
        if (!Shizuku.pingBinder() || Shizuku.isPreV11()) return@runCatching false
        Shizuku.requestPermission(REQUEST_CODE)
        true
    }.getOrDefault(false)

    suspend fun rebindControls(context: Context): Boolean {
        if (!hasPermission()) return false
        val currentEnabled = runCatching {
            Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            )
        }.getOrNull()
        val (withoutSelf, withSelf) = buildRebindServiceLists(
            currentEnabled = currentEnabled,
            packageName = context.packageName,
            serviceClassName = ControlAccessibilityService::class.java.name,
        )
        if (!isValidServiceList(withoutSelf) || !isValidServiceList(withSelf) || withSelf.isBlank()) {
            return false
        }

        val args = Shizuku.UserServiceArgs(
            ComponentName(context.applicationContext, ShizukuRebinderUserService::class.java),
        )
            .tag(SERVICE_TAG)
            .daemon(false)
            .processNameSuffix("ax_rebind")
            .debuggable(false)
            .version(1)

        var activeConn: ServiceConnection? = null
        return try {
            val remote = withTimeoutOrNull(BIND_TIMEOUT_MS) {
                suspendCancellableCoroutine<IShizukuRebinder?> { cont ->
                    val conn = object : ServiceConnection {
                        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                            if (cont.isActive) {
                                cont.resume(service?.let(IShizukuRebinder.Stub::asInterface))
                            }
                        }

                        override fun onServiceDisconnected(name: ComponentName?) {
                            if (cont.isActive) cont.resume(null)
                        }
                    }
                    activeConn = conn
                    val started = runCatching {
                        Shizuku.bindUserService(args, conn)
                        true
                    }.getOrDefault(false)
                    if (!started && cont.isActive) {
                        cont.resume(null)
                    }
                }
            } ?: return false

            withContext(Dispatchers.IO) {
                runCatching { remote.rebindAccessibilityService(withoutSelf, withSelf) }.getOrDefault(false)
            }
        } finally {
            activeConn?.let { conn ->
                runCatching { Shizuku.unbindUserService(args, conn, true) }
            }
        }
    }
}
