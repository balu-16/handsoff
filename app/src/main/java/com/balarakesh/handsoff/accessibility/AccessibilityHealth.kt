// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.accessibility

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import com.balarakesh.handsoff.service.ControlAccessibilityService

/**
 * Distinguishes the true OS state of [ControlAccessibilityService] so the UI
 * never misreports an enabled-but-reconnecting or swipe-killed service as "disabled".
 */
enum class AccessibilityState {
    /** Live binder is connected (`ControlAccessibilityService.instance != null`). */
    CONNECTED,

    /** Enabled in OS settings; waiting briefly for Android to finish async service rebind. */
    RECONNECTING,

    /**
     * Still toggled ON in OS settings, but the OS (e.g., Xiaomi HyperOS/MIUI) killed the
     * binder after clearing from Recents and did not auto-rebind it.
     */
    KILLED_BY_SYSTEM,

    /** Not enabled in Android Accessibility Settings. */
    DISABLED,
}

object AccessibilityHealth {
    const val RECONNECT_GRACE_MS = 4_000L

    fun currentState(context: Context, elapsedSinceCheckMs: Long): AccessibilityState {
        val live = ControlAccessibilityService.instance != null
        if (live) return AccessibilityState.CONNECTED
        val enabled = isEnabledInSettings(context)
        return resolveState(
            liveConnected = false,
            enabledInSettings = enabled,
            withinGraceWindow = elapsedSinceCheckMs < RECONNECT_GRACE_MS,
        )
    }

    fun isEnabledInSettings(context: Context): Boolean {
        val pkg = context.packageName
        val serviceClass = ControlAccessibilityService::class.java.name
        val am = context.getSystemService(AccessibilityManager::class.java)
        val listedByManager = runCatching {
            am?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                ?.any { info ->
                    val svc = info.resolveInfo?.serviceInfo
                    svc != null && svc.packageName == pkg && svc.name == serviceClass
                } == true
        }.getOrDefault(false)
        if (listedByManager) return true

        val raw = runCatching {
            Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            )
        }.getOrNull()
        return containsServiceComponent(raw, pkg, serviceClass)
    }

    internal fun resolveState(
        liveConnected: Boolean,
        enabledInSettings: Boolean,
        withinGraceWindow: Boolean,
    ): AccessibilityState = when {
        liveConnected -> AccessibilityState.CONNECTED
        !enabledInSettings -> AccessibilityState.DISABLED
        withinGraceWindow -> AccessibilityState.RECONNECTING
        else -> AccessibilityState.KILLED_BY_SYSTEM
    }

    internal fun containsServiceComponent(
        rawSetting: String?,
        packageName: String,
        serviceClassName: String,
    ): Boolean {
        if (rawSetting.isNullOrBlank()) return false
        val shortClass = if (serviceClassName.startsWith("$packageName.")) {
            serviceClassName.removePrefix(packageName)
        } else {
            serviceClassName
        }
        val expectedFull = "$packageName/$serviceClassName"
        val expectedShort = "$packageName/$shortClass"
        return rawSetting.split(':').any { token ->
            val trimmed = token.trim()
            trimmed == expectedFull || trimmed == expectedShort
        }
    }

    /**
     * Returns true when HandsOff should hide its main task card from Recents while idle on Home
     * so OEM "Clear All (X)" cleaners (e.g., Xiaomi HyperOS) do not hard-kill Accessibility.
     * Stays false during onboarding, when standby is off, or while switching out to copy API keys.
     */
    fun shouldExcludeFromRecents(
        setupComplete: Boolean,
        isHomeStage: Boolean,
        alwaysReadyKeepAlive: Boolean,
        leavingForExternalFlow: Boolean = false,
    ): Boolean = setupComplete && isHomeStage && alwaysReadyKeepAlive && !leavingForExternalFlow

    /**
     * Best-effort shortcut to OEM Autostart / Battery unrestricted settings so users can
     * prevent aggressive task killers (e.g., Xiaomi HyperOS/MIUI) from dropping Accessibility.
     */
    fun buildKeepAliveIntent(context: Context): Intent {
        buildXiaomiAutostartIntent(context)?.let { return it }
        return buildBatteryUnrestrictedIntent(context)
    }

    fun isXiaomiFamily(manufacturer: String = Build.MANUFACTURER.orEmpty()): Boolean {
        val m = manufacturer.lowercase()
        return m.contains("xiaomi") || m.contains("redmi") || m.contains("poco") || m.contains("blackshark")
    }

    fun isIgnoringBatteryOptimizations(context: Context): Boolean = runCatching {
        context.getSystemService(PowerManager::class.java)
            ?.isIgnoringBatteryOptimizations(context.packageName) == true
    }.getOrDefault(false)

    /**
     * Returns true when "Pause app activity if unused" / auto-revoke restrictions are turned OFF
     * for HandsOff (available natively on Android 11+, `minSdk = 30`).
     */
    fun isUnusedAppRestrictionsDisabled(context: Context): Boolean = runCatching {
        context.packageManager.isAutoRevokeWhitelisted
    }.getOrDefault(false)

    fun buildBatteryUnrestrictedIntent(context: Context): Intent {
        val pm = context.packageManager
        val direct = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:${context.packageName}"),
        )
        if (pm.resolveActivity(direct, 0) != null) return direct
        val list = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        if (pm.resolveActivity(list, 0) != null) return list
        return buildAppInfoIntent(context)
    }

    fun buildXiaomiAutostartIntent(context: Context): Intent? {
        if (!isXiaomiFamily()) return null
        val intent = Intent().setComponent(
            ComponentName(
                "com.miui.securitycenter",
                "com.miui.permcenter.autostart.AutoStartManagementActivity",
            ),
        )
        return intent.takeIf { context.packageManager.resolveActivity(it, 0) != null }
    }

    fun buildAppInfoIntent(context: Context): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            .setData(Uri.fromParts("package", context.packageName, null))
}
