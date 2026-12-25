// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.accessibility

import android.content.Context
import androidx.annotation.Keep
import kotlin.system.exitProcess

/**
 * Isolated Shizuku UserService running in Shizuku's shell UID process.
 * Strictly validates component list arguments before toggling HandsOff's own
 * entry in `enabled_accessibility_services` via Android's `settings` command.
 */
@Keep
class ShizukuRebinderUserService : IShizukuRebinder.Stub {
    constructor()

    @Suppress("UNUSED_PARAMETER")
    constructor(context: Context)

    override fun destroy() {
        exitProcess(0)
    }

    override fun rebindAccessibilityService(withoutSelf: String, withSelf: String): Boolean {
        if (!ShizukuRebinder.isValidServiceList(withoutSelf)) return false
        if (!ShizukuRebinder.isValidServiceList(withSelf) || withSelf.isBlank()) return false

        return runCatching {
            ProcessBuilder("settings", "put", "secure", "enabled_accessibility_services", withoutSelf)
                .start()
                .waitFor()
            Thread.sleep(150L)
            val putWithSelf = ProcessBuilder(
                "settings",
                "put",
                "secure",
                "enabled_accessibility_services",
                withSelf,
            ).start().waitFor()
            val putEnabled = ProcessBuilder(
                "settings",
                "put",
                "secure",
                "accessibility_enabled",
                "1",
            ).start().waitFor()
            putWithSelf == 0 && putEnabled == 0
        }.getOrDefault(false)
    }
}
