// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.input

import android.text.InputType
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

/**
 * Policy checks that keep automated gestures and text entry away from
 * credentials, security dialogs, package installers, and system UI surfaces.
 */
object SystemGuards {
    private val SENSITIVE_TEXT_VARIATIONS = setOf(
        InputType.TYPE_TEXT_VARIATION_PASSWORD,
        InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
        InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
    )

    private val BLOCKED_PREFIXES = listOf(
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.samsung.android.packageinstaller",
        "com.miui.packageinstaller",
        "com.android.systemui",
        "com.android.keyguard",
        "com.google.android.gms.auth",
        "com.android.vpndialogs",
        "com.android.settings.biometrics",
    )

    // HandsOff: banking/finance/password-manager packages are now hard-blocked for
    // navigation, text entry, UI-tree reads and capture (mirrors the notification
    // privacy filter list). Password nodes were already excluded everywhere.
    private val BLOCKED_SUBSTRINGS = listOf(
        "credential",
        "biometric",
        "lockscreen",
        "pinentry",
        "keyguard",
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
        // HandsOff (audit2): major banks whose package names contain none of the above.
        "chase",
        "wellsfargo",
        "capitalone",
        "americanexpress",
        "citibank",
        "hsbc",
        "barclays",
        "kotak",
    )

    fun isSensitiveInputType(rawInputType: Int): Boolean {
        val klass = rawInputType and InputType.TYPE_MASK_CLASS
        val variation = rawInputType and InputType.TYPE_MASK_VARIATION
        return when (klass) {
            InputType.TYPE_CLASS_TEXT -> variation in SENSITIVE_TEXT_VARIATIONS
            InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            else -> false
        }
    }

    fun isBlockedPackage(pkgName: String?): Boolean {
        val normalized = pkgName?.trim()?.lowercase() ?: return false
        if (normalized.isEmpty()) return false
        return BLOCKED_PREFIXES.any { normalized.startsWith(it) } ||
            BLOCKED_SUBSTRINGS.any { it in normalized }
    }

    fun isNavigationAllowed(
        windowType: Int,
        windowPackage: String?,
        root: AccessibilityNodeInfo?,
    ): Boolean {
        if (windowType != AccessibilityWindowInfo.TYPE_APPLICATION) return false
        if (isBlockedPackage(windowPackage)) return false
        if (root != null && isBlockedPackage(root.packageName?.toString())) return false
        return true
    }
}
