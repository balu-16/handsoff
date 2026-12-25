// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.accessibility

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import com.balarakesh.handsoff.service.ControlAccessibilityService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Optional native self-heal helper that rebinds [ControlAccessibilityService] in ~0.1s
 * when the user grants `android.permission.WRITE_SECURE_SETTINGS` once via ADB
 * (same standard pattern used by Tasker, MacroDroid, and Key Mapper).
 * Completely inert when the permission is not granted.
 */
object SecureSettingsRebinder {
    fun hasPermission(context: Context): Boolean = runCatching {
        context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    fun adbGrantCommand(packageName: String): String =
        "adb shell pm grant $packageName android.permission.WRITE_SECURE_SETTINGS"

    suspend fun rebindControls(context: Context): Boolean {
        if (!hasPermission(context)) return false
        val cr = context.contentResolver
        val currentEnabled = runCatching {
            Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        }.getOrNull()
        val (withoutSelf, withSelf) = ShizukuRebinder.buildRebindServiceLists(
            currentEnabled = currentEnabled,
            packageName = context.packageName,
            serviceClassName = ControlAccessibilityService::class.java.name,
        )
        if (!ShizukuRebinder.isValidServiceList(withoutSelf) ||
            !ShizukuRebinder.isValidServiceList(withSelf) ||
            withSelf.isBlank()
        ) {
            return false
        }

        return withContext(Dispatchers.IO) {
            try {
                Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, withoutSelf)
                delay(100L)
                Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, withSelf)
                Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
                true
            } catch (_: SecurityException) {
                false
            } catch (_: Throwable) {
                false
            }
        }
    }
}
