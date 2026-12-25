// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff

import com.balarakesh.handsoff.accessibility.UiElement
import com.balarakesh.handsoff.agent.AppLauncher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppLauncherTest {

    private val sampleApps = listOf(
        AppLauncher.InstalledApp("WhatsApp", "com.whatsapp"),
        AppLauncher.InstalledApp("YouTube", "com.google.android.youtube"),
        AppLauncher.InstalledApp("Chrome", "com.android.chrome"),
        AppLauncher.InstalledApp("Camera", "com.android.camera"),
        AppLauncher.InstalledApp("Settings", "com.android.settings"),
        AppLauncher.InstalledApp("Calculator", "com.google.android.calculator"),
        AppLauncher.InstalledApp("Google Maps", "com.google.android.apps.maps"),
        AppLauncher.InstalledApp("Permission Controller", "com.google.android.permissioncontroller"),
    )

    @Test
    fun `matches Arabic and Egyptian colloquial app names to installed packages`() {
        assertEquals("com.whatsapp", AppLauncher.matchBestApp("واتساب", sampleApps)?.packageName)
        assertEquals("com.whatsapp", AppLauncher.matchBestApp("الواتس", sampleApps)?.packageName)
        assertEquals("com.google.android.youtube", AppLauncher.matchBestApp("يوتيوب", sampleApps)?.packageName)
        assertEquals("com.android.settings", AppLauncher.matchBestApp("الإعدادات", sampleApps)?.packageName)
        assertEquals("com.android.camera", AppLauncher.matchBestApp("الكاميرا", sampleApps)?.packageName)
        assertEquals("com.google.android.calculator", AppLauncher.matchBestApp("آلة حاسبة", sampleApps)?.packageName)
        assertEquals("com.google.android.apps.maps", AppLauncher.matchBestApp("تطبيق خرائط", sampleApps)?.packageName)
    }

    @Test
    fun `matches English names and blocks system security packages`() {
        assertEquals("com.android.chrome", AppLauncher.matchBestApp("Chrome", sampleApps)?.packageName)
        assertNull(AppLauncher.matchBestApp("Permission Controller", sampleApps))
        assertNull(AppLauncher.matchBestApp("nonexistent_app_xyz", sampleApps))
    }

    @Test
    fun `resolves English and Arabic Settings sections`() {
        assertEquals("android.settings.WIFI_SETTINGS", AppLauncher.resolveSettingsAction("wifi"))
        assertEquals("android.settings.WIFI_SETTINGS", AppLauncher.resolveSettingsAction("واي فاي"))
        assertEquals("android.settings.BLUETOOTH_SETTINGS", AppLauncher.resolveSettingsAction("البلوتوث"))
        assertEquals("android.settings.BATTERY_SAVER_SETTINGS", AppLauncher.resolveSettingsAction("البطارية"))
        assertEquals("android.settings.DISPLAY_SETTINGS", AppLauncher.resolveSettingsAction("display"))
        assertEquals("android.intent.action.SHOW_ALARMS", AppLauncher.resolveSettingsAction("منبه"))
        assertEquals("android.settings.SETTINGS", AppLauncher.resolveSettingsAction("unknown"))
    }

    @Test
    fun `validates safe web URLs and rejects dangerous schemes`() {
        assertEquals("https://github.com/0PeterAdel/airpilot", AppLauncher.validateWebUrl("https://github.com/0PeterAdel/airpilot"))
        assertEquals("https://example.com/test", AppLauncher.validateWebUrl("example.com/test"))
        assertNull(AppLauncher.validateWebUrl("javascript:alert(1)"))
        assertNull(AppLauncher.validateWebUrl("file:///etc/passwd"))
        assertNull(AppLauncher.validateWebUrl("content://settings/secure"))
        assertNull(AppLauncher.validateWebUrl("tel:+201000000000"))
        assertNull(AppLauncher.validateWebUrl("https://user:pass@example.com"))
        assertTrue(AppLauncher.buildWebSearchUrl("Cairo weather").startsWith("https://www.google.com/search?q="))
    }

    @Test
    fun `findBestElement prioritizes clickable exact and Arabic-normalized matches`() {
        val els = listOf(
            UiElement(1, "Text", "بحث", 200, 100, 150, 80, 250, 120, clickable = false, editable = false, scrollable = false, focused = false),
            UiElement(2, "Button", "بحث", 500, 100, 450, 80, 550, 120, clickable = true, editable = false, scrollable = false, focused = false),
            UiElement(3, "Button", "الإعدادات", 300, 400, 250, 380, 350, 420, clickable = true, editable = false, scrollable = false, focused = false),
        )
        assertEquals(2, AppLauncher.findBestElement("بحث", els)?.id)
        assertEquals(3, AppLauncher.findBestElement("الاعدادات", els)?.id)
        assertNotNull(AppLauncher.findBestElement("إعدادات", els))
        assertNull(AppLauncher.findBestElement("completely missing", els))
    }

    @Test
    fun `resolveFastPackages maps Arabic colloquial and English names directly`() {
        assertEquals(listOf("com.whatsapp", "com.whatsapp.w4b"), AppLauncher.resolveFastPackages("واتساب"))
        assertEquals(listOf("com.whatsapp", "com.whatsapp.w4b"), AppLauncher.resolveFastPackages("الواتس"))
        assertEquals(listOf("com.whatsapp.w4b"), AppLauncher.resolveFastPackages("WhatsApp Business"))
        assertEquals(listOf("com.google.android.youtube"), AppLauncher.resolveFastPackages("تطبيق يوتيوب"))
        assertEquals(listOf("com.instagram.android"), AppLauncher.resolveFastPackages("انستا"))
        assertEquals(listOf("org.telegram.messenger", "org.telegram.messenger.web"), AppLauncher.resolveFastPackages("تليجرام"))
        assertTrue(AppLauncher.resolveFastPackages("unknown_app_xyz").isEmpty())
    }
}
