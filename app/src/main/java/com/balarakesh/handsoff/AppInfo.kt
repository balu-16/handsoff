// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot
// HandsOff: new file — installed-version helper replacing the removed updater's
// version lookup (About screen + prompt runtime context only; no update check).

package com.balarakesh.handsoff

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

object AppInfo {
    fun installedVersionName(context: Context): String = runCatching {
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageInfo(
                context.packageName,
                PackageManager.PackageInfoFlags.of(0),
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0)
        }
        info.versionName.orEmpty()
    }.getOrDefault("")

    /** Upstream project HandsOff is based on (attribution, not an update source). */
    const val UPSTREAM_REPO_URL = "https://github.com/0PeterAdel/airpilot"
}
