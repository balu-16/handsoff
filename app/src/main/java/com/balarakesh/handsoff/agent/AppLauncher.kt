// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.agent

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.provider.AlarmClock
import android.provider.Settings
import android.view.KeyEvent
import com.balarakesh.handsoff.accessibility.UiElement
import com.balarakesh.handsoff.input.SystemGuards
import java.net.URI
import java.net.URLEncoder
import java.text.Normalizer

/**
 * Fast, bilingual (Arabic + English) launcher, deep-link dispatcher, and shortcut resolver.
 * Launches installed apps and in-app searches directly via Android Intents in <200ms
 * instead of blindly swiping across Home screen pages.
 */
object AppLauncher {
    data class InstalledApp(
        val label: String,
        val packageName: String,
    )

    data class DeepLinkSpec(
        val url: String,
        val targetPackage: String? = null,
        val label: String,
    )

    private val ARABIC_DIACRITICS = Regex("[\\u064B-\\u065F\\u0670\\u0640]")
    private val PUNCT_AND_SPACE = Regex("[\\s\\-_./,:;!?؟]+")

    /** Canonical English + Arabic + Egyptian colloquial aliases -> normalized English/package keywords. */
    private val BILINGUAL_ALIASES: Map<String, List<String>> = mapOf(
        "whatsapp" to listOf("whatsapp", "com.whatsapp", "واتساب", "واتس اب", "واتس", "الواتس", "الواتساب"),
        "whatsapp business" to listOf("whatsapp business", "com.whatsapp.w4b", "واتساب اعمال", "واتس اعمال", "واتساب بزنس"),
        "youtube" to listOf("youtube", "com.google.android.youtube", "يوتيوب", "اليوتيوب"),
        "youtube music" to listOf("youtube music", "yt music", "يوتيوب ميوزك"),
        "chrome" to listOf("chrome", "google chrome", "com.android.chrome", "كروم", "جوجل كروم", "متصفح", "المتصفح"),
        "camera" to listOf("camera", "كاميرا", "الكاميرا"),
        "settings" to listOf("settings", "com.android.settings", "اعدادات", "الاعدادات", "الضبط", "ضبط"),
        "maps" to listOf("maps", "google maps", "com.google.android.apps.maps", "خرائط", "خرايط", "الخرائط", "مابس", "جوجل مابس"),
        "gmail" to listOf("gmail", "com.google.android.gm", "جيميل", "الجيميل", "ايميل", "البريد"),
        "phone" to listOf("phone", "dialer", "call", "هاتف", "الهاتف", "اتصال", "الاتصال", "مكالمات", "المكالمات", "تليفون"),
        "messages" to listOf("messages", "sms", "رسائل", "الرسائل", "رسايل", "الرسايل"),
        "contacts" to listOf("contacts", "جهات الاتصال", "الاسماء", "اسماء"),
        "calculator" to listOf("calculator", "calc", "حاسبة", "الحاسبة", "الة حاسبة", "الالة الحاسبة"),
        "clock" to listOf("clock", "alarm", "timer", "ساعة", "الساعة", "منبه", "المنبه"),
        "calendar" to listOf("calendar", "تقويم", "التقويم", "نتيجة"),
        "gallery" to listOf("gallery", "photos", "google photos", "معرض", "المعرض", "صور", "الصور", "الاستوديو", "استوديو"),
        "files" to listOf("files", "file manager", "my files", "ملفات", "الملفات", "مدير الملفات"),
        "play store" to listOf("play store", "google play", "com.android.vending", "متجر", "المتجر", "بلاي ستور", "جوجل بلاي"),
        "spotify" to listOf("spotify", "سبوتيفاي", "سبوتفاي"),
        "instagram" to listOf("instagram", "insta", "com.instagram.android", "انستجرام", "انستغرام", "انستا"),
        "facebook" to listOf("facebook", "fb", "com.facebook.katana", "فيسبوك", "فيس بوك", "فيس"),
        "messenger" to listOf("messenger", "com.facebook.orca", "ماسنجر", "مسنجر"),
        "telegram" to listOf("telegram", "org.telegram.messenger", "تليجرام", "تلجرام", "تيليجرام"),
        "tiktok" to listOf("tiktok", "tik tok", "تيك توك", "تيكتوك"),
        "x" to listOf("x", "twitter", "com.twitter.android", "تويتر", "اكس"),
        "snapchat" to listOf("snapchat", "snap", "سناب", "سناب شات", "سنابشات"),
        "uber" to listOf("uber", "اوبر"),
        "indrive" to listOf("indrive", "in drive", "اندرايف", "ان درايف"),
        "careem" to listOf("careem", "كريم"),
        "talabat" to listOf("talabat", "طلبات"),
        "amazon" to listOf("amazon", "امازون"),
        "noon" to listOf("noon", "نون"),
        "notes" to listOf("notes", "keep", "google keep", "samsung notes", "ملاحظات", "الملاحظات", "نوتس"),
        "recorder" to listOf("recorder", "voice recorder", "sound recorder", "مسجل", "المسجل", "مسجل الصوت"),
        "weather" to listOf("weather", "طقس", "الطقس"),
        "drive" to listOf("drive", "google drive", "درايف", "جوجل درايف"),
        "translate" to listOf("translate", "google translate", "ترجمة", "الترجمة"),
        "chatgpt" to listOf("chatgpt", "chat gpt", "شات جي بي تي"),
        "gemini" to listOf("gemini", "جيميناي", "جيميني"),
        "netflix" to listOf("netflix", "نتفلكس", "نتفليكس"),
        "linkedin" to listOf("linkedin", "لينكدان", "لينكد ان"),
        "reddit" to listOf("reddit", "ريديت"),
        "discord" to listOf("discord", "ديسكورد"),
        "github" to listOf("github", "جيت هب", "جيتهاب"),
        "zoom" to listOf("zoom", "زوم"),
        "outlook" to listOf("outlook", "اوتلوك"),
        "teams" to listOf("teams", "microsoft teams", "تيمز"),
    )

    private val SETTINGS_SECTIONS: Map<String, String> = mapOf(
        "wifi" to Settings.ACTION_WIFI_SETTINGS,
        "wi-fi" to Settings.ACTION_WIFI_SETTINGS,
        "واي فاي" to Settings.ACTION_WIFI_SETTINGS,
        "وايفاي" to Settings.ACTION_WIFI_SETTINGS,
        "bluetooth" to Settings.ACTION_BLUETOOTH_SETTINGS,
        "بلوتوث" to Settings.ACTION_BLUETOOTH_SETTINGS,
        "البلوتوث" to Settings.ACTION_BLUETOOTH_SETTINGS,
        "battery" to Settings.ACTION_BATTERY_SAVER_SETTINGS,
        "power" to Settings.ACTION_BATTERY_SAVER_SETTINGS,
        "بطارية" to Settings.ACTION_BATTERY_SAVER_SETTINGS,
        "البطارية" to Settings.ACTION_BATTERY_SAVER_SETTINGS,
        "display" to Settings.ACTION_DISPLAY_SETTINGS,
        "brightness" to Settings.ACTION_DISPLAY_SETTINGS,
        "screen" to Settings.ACTION_DISPLAY_SETTINGS,
        "شاشة" to Settings.ACTION_DISPLAY_SETTINGS,
        "الشاشة" to Settings.ACTION_DISPLAY_SETTINGS,
        "السطوع" to Settings.ACTION_DISPLAY_SETTINGS,
        "sound" to Settings.ACTION_SOUND_SETTINGS,
        "volume" to Settings.ACTION_SOUND_SETTINGS,
        "audio" to Settings.ACTION_SOUND_SETTINGS,
        "صوت" to Settings.ACTION_SOUND_SETTINGS,
        "الصوت" to Settings.ACTION_SOUND_SETTINGS,
        "alarms" to "android.intent.action.SHOW_ALARMS",
        "alarm" to "android.intent.action.SHOW_ALARMS",
        "منبه" to "android.intent.action.SHOW_ALARMS",
        "المنبه" to "android.intent.action.SHOW_ALARMS",
        "apps" to Settings.ACTION_APPLICATION_SETTINGS,
        "applications" to Settings.ACTION_APPLICATION_SETTINGS,
        "تطبيقات" to Settings.ACTION_APPLICATION_SETTINGS,
        "التطبيقات" to Settings.ACTION_APPLICATION_SETTINGS,
        "accessibility" to Settings.ACTION_ACCESSIBILITY_SETTINGS,
        "امكانية الوصول" to Settings.ACTION_ACCESSIBILITY_SETTINGS,
        "location" to Settings.ACTION_LOCATION_SOURCE_SETTINGS,
        "gps" to Settings.ACTION_LOCATION_SOURCE_SETTINGS,
        "موقع" to Settings.ACTION_LOCATION_SOURCE_SETTINGS,
        "الموقع" to Settings.ACTION_LOCATION_SOURCE_SETTINGS,
        "notifications" to Settings.ACTION_ALL_APPS_NOTIFICATION_SETTINGS,
        "اشعارات" to Settings.ACTION_ALL_APPS_NOTIFICATION_SETTINGS,
        "الاشعارات" to Settings.ACTION_ALL_APPS_NOTIFICATION_SETTINGS,
        "storage" to Settings.ACTION_INTERNAL_STORAGE_SETTINGS,
        "تخزين" to Settings.ACTION_INTERNAL_STORAGE_SETTINGS,
        "التخزين" to Settings.ACTION_INTERNAL_STORAGE_SETTINGS,
        "date" to Settings.ACTION_DATE_SETTINGS,
        "time" to Settings.ACTION_DATE_SETTINGS,
        "language" to Settings.ACTION_LOCALE_SETTINGS,
        "لغة" to Settings.ACTION_LOCALE_SETTINGS,
        "اللغة" to Settings.ACTION_LOCALE_SETTINGS,
        "network" to Settings.ACTION_WIRELESS_SETTINGS,
        "internet" to Settings.ACTION_WIRELESS_SETTINGS,
        "شبكة" to Settings.ACTION_WIRELESS_SETTINGS,
        "الشبكة" to Settings.ACTION_WIRELESS_SETTINGS,
        "airplane" to Settings.ACTION_AIRPLANE_MODE_SETTINGS,
        "طيران" to Settings.ACTION_AIRPLANE_MODE_SETTINGS,
        "وضع الطيران" to Settings.ACTION_AIRPLANE_MODE_SETTINGS,
    )

    private const val CACHE_TTL_MS = 5 * 60 * 1000L
    private val cacheLock = Any()
    @Volatile private var cachedApps: List<InstalledApp>? = null
    @Volatile private var cachedAtMs: Long = 0L

    /** Direct normalized Arabic/English/colloquial app names -> well-known package IDs for <5ms launches. */
    private val FAST_KNOWN_PACKAGES: Map<String, List<String>> = mapOf(
        "whatsapp" to listOf("com.whatsapp", "com.whatsapp.w4b"),
        "واتساب" to listOf("com.whatsapp", "com.whatsapp.w4b"),
        "واتس اب" to listOf("com.whatsapp", "com.whatsapp.w4b"),
        "واتس" to listOf("com.whatsapp", "com.whatsapp.w4b"),
        "whatsapp business" to listOf("com.whatsapp.w4b"),
        "واتساب اعمال" to listOf("com.whatsapp.w4b"),
        "واتس اعمال" to listOf("com.whatsapp.w4b"),
        "واتساب بزنس" to listOf("com.whatsapp.w4b"),
        "youtube" to listOf("com.google.android.youtube"),
        "يوتيوب" to listOf("com.google.android.youtube"),
        "youtube music" to listOf("com.google.android.apps.youtube.music"),
        "yt music" to listOf("com.google.android.apps.youtube.music"),
        "يوتيوب ميوزك" to listOf("com.google.android.apps.youtube.music"),
        "chrome" to listOf("com.android.chrome"),
        "google chrome" to listOf("com.android.chrome"),
        "كروم" to listOf("com.android.chrome"),
        "جوجل كروم" to listOf("com.android.chrome"),
        "maps" to listOf("com.google.android.apps.maps"),
        "google maps" to listOf("com.google.android.apps.maps"),
        "خرائط" to listOf("com.google.android.apps.maps"),
        "خرايط" to listOf("com.google.android.apps.maps"),
        "مابس" to listOf("com.google.android.apps.maps"),
        "جوجل مابس" to listOf("com.google.android.apps.maps"),
        "settings" to listOf("com.android.settings"),
        "اعدادات" to listOf("com.android.settings"),
        "ضبط" to listOf("com.android.settings"),
        "gmail" to listOf("com.google.android.gm"),
        "جيميل" to listOf("com.google.android.gm"),
        "instagram" to listOf("com.instagram.android"),
        "insta" to listOf("com.instagram.android"),
        "انستا" to listOf("com.instagram.android"),
        "انستجرام" to listOf("com.instagram.android"),
        "انستغرام" to listOf("com.instagram.android"),
        "facebook" to listOf("com.facebook.katana"),
        "fb" to listOf("com.facebook.katana"),
        "فيسبوك" to listOf("com.facebook.katana"),
        "فيس بوك" to listOf("com.facebook.katana"),
        "فيس" to listOf("com.facebook.katana"),
        "messenger" to listOf("com.facebook.orca"),
        "ماسنجر" to listOf("com.facebook.orca"),
        "مسنجر" to listOf("com.facebook.orca"),
        "telegram" to listOf("org.telegram.messenger", "org.telegram.messenger.web"),
        "تليجرام" to listOf("org.telegram.messenger", "org.telegram.messenger.web"),
        "تلجرام" to listOf("org.telegram.messenger", "org.telegram.messenger.web"),
        "تيليجرام" to listOf("org.telegram.messenger", "org.telegram.messenger.web"),
        "tiktok" to listOf("com.zhiliaoapp.musically", "com.ss.android.ugc.trill"),
        "tik tok" to listOf("com.zhiliaoapp.musically", "com.ss.android.ugc.trill"),
        "تيك توك" to listOf("com.zhiliaoapp.musically", "com.ss.android.ugc.trill"),
        "تيكتوك" to listOf("com.zhiliaoapp.musically", "com.ss.android.ugc.trill"),
        "x" to listOf("com.twitter.android"),
        "twitter" to listOf("com.twitter.android"),
        "تويتر" to listOf("com.twitter.android"),
        "spotify" to listOf("com.spotify.music"),
        "سبوتيفاي" to listOf("com.spotify.music"),
        "سبوتفاي" to listOf("com.spotify.music"),
        "play store" to listOf("com.android.vending"),
        "google play" to listOf("com.android.vending"),
        "بلاي ستور" to listOf("com.android.vending"),
        "جوجل بلاي" to listOf("com.android.vending"),
        "snapchat" to listOf("com.snapchat.android"),
        "snap" to listOf("com.snapchat.android"),
        "سناب" to listOf("com.snapchat.android"),
        "سناب شات" to listOf("com.snapchat.android"),
        "سنابشات" to listOf("com.snapchat.android"),
        "chatgpt" to listOf("com.openai.chatgpt"),
        "chat gpt" to listOf("com.openai.chatgpt"),
        "شات جي بي تي" to listOf("com.openai.chatgpt"),
        "gemini" to listOf("com.google.android.apps.bard"),
        "جيميني" to listOf("com.google.android.apps.bard"),
        "جيميناي" to listOf("com.google.android.apps.bard"),
        "uber" to listOf("com.ubercab"),
        "اوبر" to listOf("com.ubercab"),
        "talabat" to listOf("com.talabat"),
        "طلبات" to listOf("com.talabat"),
        "discord" to listOf("com.discord"),
        "ديسكورد" to listOf("com.discord"),
        "netflix" to listOf("com.netflix.mediaclient"),
        "نتفلكس" to listOf("com.netflix.mediaclient"),
        "نتفليكس" to listOf("com.netflix.mediaclient"),
        "linkedin" to listOf("com.linkedin.android"),
        "لينكدان" to listOf("com.linkedin.android"),
        "لينكد ان" to listOf("com.linkedin.android"),
        "reddit" to listOf("com.reddit.frontpage"),
        "ريديت" to listOf("com.reddit.frontpage"),
        "github" to listOf("com.github.android"),
        "جيت هب" to listOf("com.github.android"),
        "جيتهاب" to listOf("com.github.android"),
    )

    fun invalidateCache() {
        synchronized(cacheLock) {
            cachedApps = null
            cachedAtMs = 0L
        }
    }

    fun warmCacheAsync(context: Context) {
        val now = System.currentTimeMillis()
        val snap = cachedApps
        if (snap != null && now - cachedAtMs < CACHE_TTL_MS) return
        val appCtx = context.applicationContext
        Thread(
            { runCatching { queryInstalledApps(appCtx) } },
            "handsoff-app-index",
        ).apply {
            isDaemon = true
            start()
        }
    }

    internal fun normalizeForDedup(raw: String): String =
        normalizeText(raw).removePrefix("ال").trim()

    internal fun resolveFastPackages(rawQuery: String): List<String> {
        val norm = normalizeText(rawQuery)
        if (norm.isEmpty()) return emptyList()
        val noAl = norm.removePrefix("ال").trim()
        FAST_KNOWN_PACKAGES[norm]?.let { return it }
        FAST_KNOWN_PACKAGES[noAl]?.let { return it }
        return emptyList()
    }

    fun queryInstalledApps(context: Context, forceRefresh: Boolean = false): List<InstalledApp> {
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            val snap = cachedApps
            if (snap != null && now - cachedAtMs < CACHE_TTL_MS) {
                return snap
            }
        }
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = runCatching { pm.queryIntentActivities(intent, 0) }.getOrDefault(emptyList())
        val fresh = resolved.mapNotNull { ri ->
            val pkg = ri.activityInfo?.packageName ?: return@mapNotNull null
            if (pkg == context.packageName || SystemGuards.isBlockedPackage(pkg)) return@mapNotNull null
            val label = runCatching { ri.loadLabel(pm)?.toString().orEmpty().trim() }.getOrDefault("")
            if (label.isEmpty()) return@mapNotNull null
            InstalledApp(label = label, packageName = pkg)
        }.distinctBy { it.packageName }.sortedBy { it.label.lowercase() }
        synchronized(cacheLock) {
            cachedApps = fresh
            cachedAtMs = System.currentTimeMillis()
        }
        return fresh
    }

    fun openApp(
        context: Context,
        query: String,
        preferredPackage: String? = null,
    ): Pair<Boolean, String> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return false to "App name is empty"

        val pm = context.packageManager

        // Learned preference path (<3ms): honor the user's explicit/learned app choice first.
        if (!preferredPackage.isNullOrBlank() &&
            preferredPackage != context.packageName &&
            !SystemGuards.isBlockedPackage(preferredPackage)
        ) {
            val prefIntent = runCatching { pm.getLaunchIntentForPackage(preferredPackage) }.getOrNull()
            if (prefIntent != null) {
                prefIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                val ok = runCatching {
                    context.startActivity(prefIntent)
                    true
                }.getOrDefault(false)
                if (ok) return true to "Opened $trimmed ($preferredPackage)"
            }
        }

        // Fast path (<5ms): try direct launch intent for well-known packages without full Binder scan.
        for (pkg in resolveFastPackages(trimmed)) {
            if (pkg == context.packageName || SystemGuards.isBlockedPackage(pkg)) continue
            val fastIntent = runCatching { pm.getLaunchIntentForPackage(pkg) }.getOrNull() ?: continue
            fastIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            val ok = runCatching {
                context.startActivity(fastIntent)
                true
            }.getOrDefault(false)
            if (ok) return true to "Opened $trimmed ($pkg)"
        }

        // Cached index path (~1-3ms); force-refresh once if cache misses in case an app was just installed.
        val hadCache = cachedApps != null
        var installed = queryInstalledApps(context, forceRefresh = false)
        var match = matchBestApp(trimmed, installed)
        if (match == null && hadCache) {
            installed = queryInstalledApps(context, forceRefresh = true)
            match = matchBestApp(trimmed, installed)
        }
        if (match == null) return false to buildNotFoundMessage(trimmed, installed)
        if (SystemGuards.isBlockedPackage(match.packageName)) {
            return false to "Blocked system security app: ${match.label}"
        }
        val launch = pm.getLaunchIntentForPackage(match.packageName)
            ?: return false to "No launcher activity for ${match.label} (${match.packageName})"
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return runCatching {
            context.startActivity(launch)
            true to "Opened ${match.label} (${match.packageName})"
        }.getOrElse { err ->
            false to "Failed to open ${match.label}: ${err.message ?: err.javaClass.simpleName}"
        }
    }

    fun listInstalledAppsSummary(context: Context, filter: String = "", limit: Int = 40): String {
        val installed = queryInstalledApps(context)
        if (installed.isEmpty()) return "(no launcher apps found)"
        val filtered = if (filter.isBlank()) {
            installed.take(limit)
        } else {
            val ranked = installed
                .map { it to scoreApp(filter, it) }
                .filter { it.second >= 40 }
                .sortedByDescending { it.second }
                .take(limit)
                .map { it.first }
            ranked.ifEmpty { installed.take(limit) }
        }
        return filtered.joinToString("\n") { "${it.label} (${it.packageName})" }
    }

    fun openSettings(context: Context, section: String): Pair<Boolean, String> {
        val action = resolveSettingsAction(section)
        val intent = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            context.startActivity(intent)
            true to "Opened settings ($action)"
        }.getOrElse {
            runCatching {
                context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                true to "Opened main Settings"
            }.getOrElse { err ->
                false to "Could not open Settings: ${err.message ?: err.javaClass.simpleName}"
            }
        }
    }

    fun openWebSearch(context: Context, query: String): Pair<Boolean, String> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return false to "Search query is empty"
        val url = buildWebSearchUrl(trimmed)
        return openSafeUrl(context, url, label = "Searched web for \"$trimmed\"")
    }

    fun openSafeUrl(context: Context, rawUrl: String, label: String? = null): Pair<Boolean, String> {
        val safeUrl = validateWebUrl(rawUrl)
            ?: return false to "Blocked or invalid URL (only http/https web URLs are allowed)"
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(safeUrl))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            context.startActivity(intent)
            true to (label ?: "Opened $safeUrl")
        }.getOrElse { err ->
            false to "Could not open URL: ${err.message ?: err.javaClass.simpleName}"
        }
    }

    internal fun buildAppSearchDeepLink(appQuery: String, searchQuery: String): DeepLinkSpec? {
        val q = searchQuery.trim()
        if (q.isEmpty()) return null
        val app = normalizeText(appQuery).removePrefix("ال")
        if (app.isEmpty()) return null
        val enc = URLEncoder.encode(q, "UTF-8")
        return when (app) {
            "youtube", "يوتيوب" -> DeepLinkSpec(
                url = "https://www.youtube.com/results?search_query=$enc",
                targetPackage = "com.google.android.youtube",
                label = "Searched YouTube for \"$q\"",
            )
            "maps", "google maps", "خرائط", "خرايط", "مابس", "جوجل مابس" -> DeepLinkSpec(
                url = "geo:0,0?q=$enc",
                targetPackage = "com.google.android.apps.maps",
                label = "Searched Maps for \"$q\"",
            )
            "play store", "google play", "متجر", "بلاي ستور", "جوجل بلاي" -> DeepLinkSpec(
                url = "market://search?q=$enc",
                targetPackage = "com.android.vending",
                label = "Searched Play Store for \"$q\"",
            )
            "chrome", "كروم", "google", "جوجل", "web", "متصفح", "browser" -> DeepLinkSpec(
                url = buildWebSearchUrl(q),
                targetPackage = null,
                label = "Searched web for \"$q\"",
            )
            else -> null
        }
    }

    fun openDeepLink(context: Context, spec: DeepLinkSpec): Pair<Boolean, String> {
        val uri = Uri.parse(spec.url)
        val targeted = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (!spec.targetPackage.isNullOrBlank()) {
            targeted.setPackage(spec.targetPackage)
            val launched = runCatching {
                context.startActivity(targeted)
                true
            }.getOrDefault(false)
            if (launched) return true to spec.label
            if (!spec.url.startsWith("https://")) {
                return false to "Could not open ${spec.targetPackage} for deep-link search"
            }
        }
        return runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true to spec.label
        }.getOrElse { err ->
            false to "Could not open deep-link: ${err.message ?: err.javaClass.simpleName}"
        }
    }

    fun executeDeviceShortcut(
        context: Context,
        kind: String,
        value: String = "",
        label: String = "",
    ): Pair<Boolean, String> = when (kind.trim().lowercase()) {
        "set_timer" -> {
            val sec = parseTimerSeconds(value)
                ?: return false to "Invalid timer duration: \"$value\""
            val intent = Intent(AlarmClock.ACTION_SET_TIMER)
                .putExtra(AlarmClock.EXTRA_LENGTH, sec)
                .putExtra(AlarmClock.EXTRA_MESSAGE, label.take(60))
                .putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching {
                context.startActivity(intent)
                true to "Opened timer for ${sec}s"
            }.getOrElse { err ->
                false to "Could not set timer: ${err.message ?: err.javaClass.simpleName}"
            }
        }
        "set_alarm" -> {
            val (hour, minute) = parseAlarmTime(value)
                ?: return false to "Invalid alarm time: \"$value\" (use HH:MM)"
            val intent = Intent(AlarmClock.ACTION_SET_ALARM)
                .putExtra(AlarmClock.EXTRA_HOUR, hour)
                .putExtra(AlarmClock.EXTRA_MINUTES, minute)
                .putExtra(AlarmClock.EXTRA_MESSAGE, label.take(60))
                .putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching {
                context.startActivity(intent)
                true to "Opened alarm for %02d:%02d".format(hour, minute)
            }.getOrElse { err ->
                false to "Could not set alarm: ${err.message ?: err.javaClass.simpleName}"
            }
        }
        "open_dialer" -> {
            val phone = sanitizePhoneNumber(value)
                ?: return false to "Invalid phone number"
            val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$phone"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching {
                context.startActivity(intent)
                true to "Opened dialer with $phone"
            }.getOrElse { err ->
                false to "Could not open dialer: ${err.message ?: err.javaClass.simpleName}"
            }
        }
        "media_control" -> {
            val am = context.getSystemService(AudioManager::class.java)
                ?: return false to "AudioManager unavailable"
            val cmd = value.trim().lowercase()
            runCatching {
                when (cmd) {
                    "play_pause", "pause", "play" -> {
                        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
                        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
                    }
                    "next" -> {
                        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT))
                        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_NEXT))
                    }
                    "previous", "prev" -> {
                        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PREVIOUS))
                        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PREVIOUS))
                    }
                    "volume_up" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                    "volume_down" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                    "mute" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
                    else -> return false to "Unsupported media_control: $cmd"
                }
                true to "Media command: $cmd"
            }.getOrElse { err ->
                false to "Media control failed: ${err.message ?: err.javaClass.simpleName}"
            }
        }
        else -> false to "Unsupported device_shortcut kind: $kind"
    }

    internal fun parseTimerSeconds(raw: String): Int? {
        val text = normalizeText(raw)
        if (text.isEmpty()) return null
        val plain = text.toIntOrNull()
        if (plain != null) return plain.takeIf { it in 1..86_400 }
        val match = Regex("^(\\d+)\\s*(s|sec|secs|second|seconds|ثانيه|ثانية|ثواني|m|min|mins|minute|minutes|دقيقه|دقيقة|دقايق|دقائق|h|hr|hrs|hour|hours|ساعه|ساعة|ساعات)$")
            .matchEntire(text) ?: return null
        val amount = match.groupValues[1].toIntOrNull() ?: return null
        val unit = match.groupValues[2]
        val mult = when {
            unit.startsWith("h") || unit.startsWith("ساع") -> 3600
            unit.startsWith("m") || unit.startsWith("دق") -> 60
            else -> 1
        }
        val total = amount.toLong() * mult.toLong()
        return if (total in 1..86_400) total.toInt() else null
    }

    internal fun parseAlarmTime(raw: String): Pair<Int, Int>? {
        val text = raw.trim()
        val match = Regex("^(\\d{1,2})(?::(\\d{2}))?$").matchEntire(text) ?: return null
        val hour = match.groupValues[1].toIntOrNull() ?: return null
        val minute = match.groupValues[2].takeIf { it.isNotEmpty() }?.toIntOrNull() ?: 0
        if (hour !in 0..23 || minute !in 0..59) return null
        return hour to minute
    }

    internal fun sanitizePhoneNumber(raw: String): String? {
        val clean = raw.trim().replace(Regex("[\\s\\-()]+"), "")
        if (clean.length !in 3..20) return null
        if (!Regex("^\\+?[0-9*#]+$").matches(clean)) return null
        return clean
    }

    internal fun findSearchControl(elements: List<UiElement>): UiElement? {
        if (elements.isEmpty()) return null
        val exactIds = setOf("search_src_text", "search_bar", "search_button", "menu_search")
        val generalHints = listOf("ابحث في", "search", "بحث", "ابحث")
        return elements
            .filter { el -> (el.clickable || el.editable) && el.label.isNotBlank() }
            .mapNotNull { el ->
                val lower = normalizeText(el.label)
                var score = when {
                    exactIds.any { lower.contains(normalizeText(it)) } -> 60
                    generalHints.any { lower == normalizeText(it) } -> 50
                    generalHints.any { lower.contains(normalizeText(it)) } -> 35
                    else -> return@mapNotNull null
                }
                if (el.editable) score += 25
                // Prefer search bars/icons near the top of the screen over bottom items
                score -= (el.centerY / 200)
                el to score
            }
            .maxByOrNull { it.second }
            ?.first
    }

    internal fun resolveSettingsAction(rawSection: String): String {
        val norm = normalizeText(rawSection)
        if (norm.isEmpty() || norm == "settings" || norm == "main" || norm == "اعدادات" || norm == "ضبط") {
            return Settings.ACTION_SETTINGS
        }
        SETTINGS_SECTIONS[norm]?.let { return it }
        SETTINGS_SECTIONS.entries.firstOrNull { (key, _) ->
            norm.contains(normalizeText(key))
        }?.let { return it.value }
        return Settings.ACTION_SETTINGS
    }

    internal fun buildWebSearchUrl(query: String): String {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        return "https://www.google.com/search?q=$encoded"
    }

    internal fun validateWebUrl(rawUrl: String): String? {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() || it.isISOControl() }) return null
        val lower = trimmed.lowercase()
        val forbiddenSchemes = listOf("javascript:", "file:", "content:", "intent:", "tel:", "mailto:", "sms:", "data:")
        if (forbiddenSchemes.any { lower.startsWith(it) }) return null
        val candidate = if (lower.startsWith("https://") || lower.startsWith("http://")) {
            trimmed
        } else if (!trimmed.contains("://") && trimmed.contains('.')) {
            "https://$trimmed"
        } else {
            return null
        }
        val uri = runCatching { URI(candidate) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        val host = uri.host?.trim().orEmpty()
        if (scheme !in setOf("http", "https") || host.isEmpty() || !host.contains('.')) return null
        if (uri.userInfo != null) return null
        return candidate
    }

    internal fun matchBestApp(query: String, installed: List<InstalledApp>): InstalledApp? {
        if (query.isBlank() || installed.isEmpty()) return null
        val best = installed
            .filterNot { SystemGuards.isBlockedPackage(it.packageName) }
            .map { it to scoreApp(query, it) }
            .maxByOrNull { it.second }
        return if (best != null && best.second >= 55) best.first else null
    }

    internal fun findBestElement(query: String, elements: List<UiElement>): UiElement? {
        val target = normalizeText(query)
        if (target.isEmpty() || elements.isEmpty()) return null
        var best: UiElement? = null
        var bestScore = 0
        for (el in elements) {
            val label = normalizeText(el.label)
            if (label.isEmpty()) continue
            var score = when {
                label == target -> 100
                label.startsWith(target) -> 88
                label.contains(target) -> 78
                target.contains(label) && label.length >= 3 -> 70
                else -> (bigramSimilarity(target, label) * 68).toInt()
            }
            if (score < 55) continue
            if (el.clickable || el.editable) score += 6
            if (score > bestScore) {
                bestScore = score
                best = el
            }
        }
        return best
    }

    internal fun normalizeText(raw: String): String {
        val nfkc = Normalizer.normalize(raw, Normalizer.Form.NFKC)
        val noDiacritics = ARABIC_DIACRITICS.replace(nfkc, "")
        val unified = buildString(noDiacritics.length) {
            for (ch in noDiacritics.lowercase()) {
                when (ch) {
                    'أ', 'إ', 'آ', 'ٱ' -> append('ا')
                    'ة' -> append('ه')
                    'ى' -> append('ي')
                    else -> append(ch)
                }
            }
        }
        return PUNCT_AND_SPACE.replace(unified, " ")
            .trim()
            .removePrefix("تطبيق ")
            .removePrefix("برنامج ")
            .removePrefix("app ")
            .trim()
    }

    private fun scoreApp(rawQuery: String, app: InstalledApp): Int {
        val q = normalizeText(rawQuery)
        if (q.isEmpty()) return 0
        val qNoAl = q.removePrefix("ال")
        val labelNorm = normalizeText(app.label)
        val labelNoAl = labelNorm.removePrefix("ال")
        val pkgLower = app.packageName.lowercase()
        val pkgTokens = pkgLower.split('.')

        // Expand query through bilingual alias table (e.g. "واتساب" -> ["whatsapp", "com.whatsapp", ...])
        val expandedQueries = buildSet {
            add(q)
            if (qNoAl.isNotEmpty()) add(qNoAl)
            for ((canonical, aliases) in BILINGUAL_ALIASES) {
                val normAliases = aliases.map { normalizeText(it) }
                if (q in normAliases || qNoAl in normAliases || normAliases.any { it.removePrefix("ال") == qNoAl && qNoAl.length >= 3 }) {
                    add(normalizeText(canonical))
                    normAliases.forEach(::add)
                }
            }
        }

        var best = 0
        for (candidate in expandedQueries) {
            if (candidate.isEmpty()) continue
            val candNoAl = candidate.removePrefix("ال")
            val score = when {
                labelNorm == candidate || labelNoAl == candNoAl -> 100
                pkgLower == candidate -> 98
                labelNorm.startsWith(candidate) || labelNoAl.startsWith(candNoAl) -> 88
                labelNorm.contains(candidate) || (candNoAl.length >= 3 && labelNoAl.contains(candNoAl)) -> 80
                candidate.length >= 3 && pkgTokens.any { it == candidate } -> 78
                candidate.length >= 4 && pkgLower.contains(candidate) -> 72
                else -> (bigramSimilarity(candidate, labelNorm) * 70).toInt()
            }
            if (score > best) best = score
        }
        return best
    }

    private fun bigramSimilarity(a: String, b: String): Double {
        if (a.length < 2 || b.length < 2) return 0.0
        val aBigrams = a.windowed(2).toSet()
        val bBigrams = b.windowed(2).toSet()
        if (aBigrams.isEmpty() || bBigrams.isEmpty()) return 0.0
        val overlap = aBigrams.intersect(bBigrams).size
        return (2.0 * overlap) / (aBigrams.size + bBigrams.size)
    }

    private fun buildNotFoundMessage(query: String, installed: List<InstalledApp>): String {
        val suggestions = installed
            .map { it to scoreApp(query, it) }
            .filter { it.second >= 25 }
            .sortedByDescending { it.second }
            .take(4)
            .map { it.first.label }
        return if (suggestions.isNotEmpty()) {
            "App \"$query\" not found. Closest installed: ${suggestions.joinToString(", ")}"
        } else {
            "App \"$query\" not found. Call list_installed_apps to inspect available apps."
        }
    }
}
