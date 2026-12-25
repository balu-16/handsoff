// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.ui

import android.Manifest
import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.animation.OvershootInterpolator
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.balarakesh.handsoff.R
import com.balarakesh.handsoff.accessibility.AccessibilityHealth
import com.balarakesh.handsoff.accessibility.AccessibilityState
import com.balarakesh.handsoff.accessibility.SecureSettingsRebinder
import com.balarakesh.handsoff.accessibility.ShizukuRebinder
import com.balarakesh.handsoff.agent.AppLauncher
import com.balarakesh.handsoff.providers.ProviderConfig
import com.balarakesh.handsoff.providers.ProviderStore
import com.balarakesh.handsoff.providers.ProviderType
import com.balarakesh.handsoff.providers.SessionMode
import com.balarakesh.handsoff.service.AgentForegroundService
import com.balarakesh.handsoff.service.ControlAccessibilityService
import com.balarakesh.handsoff.service.KeepAliveService
import com.balarakesh.handsoff.AppInfo
// HandsOff: AppUpdateManager/MandatoryUpdateDialog removed — no forced update.
import com.balarakesh.handsoff.wake.WakeModelManager
import com.balarakesh.handsoff.wake.WakeProfileStore
import com.balarakesh.handsoff.wake.WakeWordService
import com.balarakesh.handsoff.widget.HandsOffWidget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku

/**
 * HandsOff v2 main activity:
 * - Pure OLED onboarding (Welcome -> Provider -> Access -> Home)
 * - Clean Home Launchpad launching Gemini Live Voice + Screen directly from the 204dp Orb
 * - Sleek Dark OLED connected-provider switcher pill when more than one provider key is linked
 * - Dark OLED bottom sheets for overflow options and dialogs (zero stock light popups)
 */
class MainActivity : ComponentActivity() {
    companion object {
        const val EXTRA_AUTO_START = "auto_start"
        const val EXTRA_STAY_IN_APP = "stay_in_app"
        private const val GITHUB_URL = "https://github.com/0PeterAdel/airpilot"
    }

    private enum class Stage { WELCOME, ACCESS, HOME }

    private lateinit var store: ProviderStore
    private lateinit var rootFrame: FrameLayout
    private lateinit var stageContainer: FrameLayout
    private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    // HandsOff: onboarding-permission asks happen once per cold start (flag below).
    private var onboardingPermsAsked = false

    private var currentStage = Stage.HOME
    private var triedAccessibility = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private var axCheckStartedAtMs = 0L
    private var pendingStartAfterReconnect = false
    private var pendingStayInApp = false
    private var leavingForExternalFlow = false
    private var lastSelfHealAttemptMs = 0L
    private var selfHealingInFlight = false

    private val shizukuPermissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == ShizukuRebinder.REQUEST_CODE) {
            runOnUiThread {
                val granted = grantResult == PackageManager.PERMISSION_GRANTED
                if (granted) {
                    store.setShizukuSelfHeal(true)
                    Toast.makeText(this, "Shizuku auto-reconnect enabled", Toast.LENGTH_SHORT).show()
                    if (currentAccessibilityState() == AccessibilityState.KILLED_BY_SYSTEM) {
                        attemptAutoSelfHeal(startAfter = false)
                    } else if (currentStage == Stage.HOME) {
                        refreshHome()
                    }
                } else {
                    store.setShizukuSelfHeal(false)
                    Toast.makeText(this, "Shizuku permission denied", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private val reconnectRecheckRunnable = Runnable {
        if (currentStage == Stage.HOME) {
            refreshHome()
        }
        if (pendingStartAfterReconnect) {
            pendingStartAfterReconnect = false
            if (ControlAccessibilityService.instance != null) {
                beginLiveSession()
            } else {
                showAccessibilityRecoverySheet()
            }
        }
    }

    private val accessibilityListener: () -> Unit = {
        runOnUiThread {
            if (ControlAccessibilityService.instance != null) {
                mainHandler.removeCallbacks(reconnectRecheckRunnable)
                val shouldStart = pendingStartAfterReconnect
                pendingStartAfterReconnect = false
                if (currentStage == Stage.ACCESS) {
                    showStage(finishOnboarding())
                } else if (currentStage == Stage.HOME) {
                    refreshHome()
                }
                if (shouldStart) {
                    beginLiveSession()
                }
            } else if (currentStage == Stage.HOME) {
                axCheckStartedAtMs = SystemClock.elapsedRealtime()
                refreshHome()
            }
        }
    }

    // Home view references
    private var homeOrb: HandsOffOrbView? = null
    private var homeOrbLabel: TextView? = null
    private var homeStatus: TextView? = null
    private var homeProviderPill: LinearLayout? = null
    private var homeProviderDot: View? = null
    private var homeProviderText: TextView? = null
    private var homeWidgetOffer: TextView? = null
    private var homeZeroKeyRow: LinearLayout? = null
    private var homeMoreBtn: ImageButton? = null

    private val providerSetupLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (!store.isSetupComplete()) {
            showStage(if (ControlAccessibilityService.instance == null) Stage.ACCESS else finishOnboarding())
        } else {
            refreshHome()
        }
    }

    private val micPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            startCaptureOrLaunch()
        } else {
            Toast.makeText(this, "Microphone permission is required for Gemini Live voice", Toast.LENGTH_LONG).show()
        }
    }

    // HandsOff onboarding: mic + notification asks. Granting here must NOT start a
    // session (unlike micPermissionLauncher above), so it uses its own launchers.
    private val onboardingMicLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        requestOnboardingNotificationPermission()
    }

    private val onboardingNotifLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        // Granted or denied, onboarding continues — notifications are not required to use the app.
    }

    /** HandsOff: ask microphone first, then notifications (Android 13+). Safe to re-call from the button. */
    private fun requestOnboardingPermissions() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            onboardingMicLauncher.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            requestOnboardingNotificationPermission()
        }
    }

    private fun requestOnboardingNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            onboardingNotifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private val screenCaptureLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val data = res.data
        val stayInApp = pendingStayInApp || store.load().stayInCurrentApp
        pendingStayInApp = false
        if (res.resultCode == RESULT_OK && data != null) {
            launchAgentService(projectionData = data, stayInApp = stayInApp)
        } else {
            Toast.makeText(this, "Screen capture permission is required", Toast.LENGTH_SHORT).show()
        }
    }

    private fun launchAgentService(projectionData: Intent?, stayInApp: Boolean) {
        val svc = Intent(this, AgentForegroundService::class.java)
            .putExtra(AgentForegroundService.EXTRA_MODE, SessionMode.GEMINI_LIVE.id)
            .putExtra(AgentForegroundService.EXTRA_TASK, "")
            .putExtra(AgentForegroundService.EXTRA_STAY_IN_APP, stayInApp)
        if (projectionData != null) {
            svc.putExtra(AgentForegroundService.EXTRA_PROJECTION, projectionData)
        }
        startForegroundService(svc)
        if (stayInApp) {
            moveTaskToBack(true)
        } else {
            refreshHome()
        }
    }

    private fun startCaptureOrLaunch() {
        val cfg = store.load()
        val ax = ControlAccessibilityService.instance
        val stayInApp = pendingStayInApp || cfg.stayInCurrentApp
        if (cfg.useZeroPromptCapture && ax != null && ax.canTakeScreenshotNow()) {
            pendingStayInApp = false
            launchAgentService(projectionData = null, stayInApp = stayInApp)
        } else {
            requestScreenCapture()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = ProviderStore(this)

        rootFrame = FrameLayout(this).apply { setBackgroundColor(UiKit.BG) }
        stageContainer = FrameLayout(this)
        rootFrame.addView(stageContainer, MATCH_PARENT, MATCH_PARENT)
        UiKit.applySystemBarPadding(rootFrame, stageContainer, horizDp = 24, topExtraDp = 12, bottomExtraDp = 20)
        setContentView(rootFrame)

        axCheckStartedAtMs = SystemClock.elapsedRealtime()
        ControlAccessibilityService.addStatusListener(accessibilityListener)
        runCatching { Shizuku.addRequestPermissionResultListener(shizukuPermissionListener) }
        KeepAliveService.sync(this)
        AppLauncher.warmCacheAsync(applicationContext)

        val initial = if (!store.isSetupComplete()) Stage.WELCOME else Stage.HOME
        showStage(initial)

        if (handleRoutineImportIntent(intent)) {
            return
        }
        if (intent?.getBooleanExtra(EXTRA_AUTO_START, false) == true && currentStage == Stage.HOME) {
            pendingStayInApp = intent?.getBooleanExtra(EXTRA_STAY_IN_APP, false) == true
            beginLiveSession()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (handleRoutineImportIntent(intent)) return
        if (intent.getBooleanExtra(EXTRA_AUTO_START, false) && currentStage == Stage.HOME) {
            pendingStayInApp = intent.getBooleanExtra(EXTRA_STAY_IN_APP, false)
            beginLiveSession()
        }
    }

    private fun handleRoutineImportIntent(intent: Intent?): Boolean {
        val data = intent?.data ?: return false
        if (data.scheme != "handsoff" || data.host != "routine") return false
        startActivity(
            Intent(this, RoutinesActivity::class.java)
                .putExtra(RoutinesActivity.EXTRA_IMPORT_RECIPE, data.toString()),
        )
        intent.data = null
        return true
    }

    override fun onResume() {
        super.onResume()
        if (AgentForegroundService.active == null) {
            val wakeStore = WakeProfileStore(this)
            if (wakeStore.isWakeEnabled() &&
                wakeStore.hasEnrolledProfile() &&
                WakeModelManager.isPackReady(this) &&
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            ) {
                WakeWordService.start(this)
            }
        }

        axCheckStartedAtMs = SystemClock.elapsedRealtime()
        leavingForExternalFlow = false
        syncRecentsShield()
        if (currentStage == Stage.ACCESS) {
            if (ControlAccessibilityService.instance != null) {
                showStage(finishOnboarding())
            } else if (triedAccessibility) {
                showStage(Stage.ACCESS)
            }
        } else if (currentStage == Stage.HOME) {
            refreshHome()
        }
    }

    override fun onPause() {
        syncRecentsShield()
        super.onPause()
    }

    private fun syncRecentsShield() {
        val exclude = AccessibilityHealth.shouldExcludeFromRecents(
            setupComplete = store.isSetupComplete(),
            isHomeStage = currentStage == Stage.HOME,
            alwaysReadyKeepAlive = store.load().alwaysReadyKeepAlive,
            leavingForExternalFlow = leavingForExternalFlow,
        )
        runCatching {
            getSystemService(ActivityManager::class.java)?.appTasks?.forEach { task ->
                task.setExcludeFromRecents(exclude)
            }
        }
    }

    private fun openProviderSettings(onboarding: Boolean = false) {
        leavingForExternalFlow = true
        syncRecentsShield()
        val intent = Intent(this, ProviderSettingsActivity::class.java)
        if (onboarding) {
            intent.putExtra(ProviderSettingsActivity.EXTRA_ONBOARDING, true)
            providerSetupLauncher.launch(intent)
        } else {
            startActivity(intent)
        }
    }

    override fun onDestroy() {
        mainScope.cancel()
        mainHandler.removeCallbacks(reconnectRecheckRunnable)
        runCatching { Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener) }
        ControlAccessibilityService.removeStatusListener(accessibilityListener)
        super.onDestroy()
    }

    // HandsOff: triggerUpdateCheck/showMandatoryUpdate deleted with the updater.

    private fun finishOnboarding(): Stage {
        // HandsOff: if Accessibility was already on, ACCESS stage was skipped — still
        // ask for microphone + notifications once instead of waiting for first session.
        if (!onboardingPermsAsked) {
            onboardingPermsAsked = true
            requestOnboardingPermissions()
        }
        store.setSetupComplete(true)
        if (AccessibilityHealth.isXiaomiFamily() && !AccessibilityHealth.isIgnoringBatteryOptimizations(this)) {
            val prefs = getSharedPreferences("handsoff_prefs", MODE_PRIVATE)
            if (!prefs.getBoolean("hyperos_keep_alive_shown", false)) {
                prefs.edit().putBoolean("hyperos_keep_alive_shown", true).apply()
                mainHandler.postDelayed({
                    if (!isFinishing && !isDestroyed) {
                        showKeepAliveSheet(needsReconnect = false)
                    }
                }, 450L)
            }
        }
        return Stage.HOME
    }

    private fun showStage(stage: Stage) {
        currentStage = stage
        // HandsOff: on first reaching the Accessibility step, also ask for mic + notifications.
        if (stage == Stage.ACCESS && !onboardingPermsAsked) {
            onboardingPermsAsked = true
            requestOnboardingPermissions()
        }
        if (stage == Stage.HOME) leavingForExternalFlow = false
        syncRecentsShield()
        stageContainer.removeAllViews()
        val view = when (stage) {
            Stage.WELCOME -> buildWelcomeView()
            Stage.ACCESS -> buildAccessView()
            Stage.HOME -> buildHomeView()
        }
        view.alpha = 0f
        stageContainer.addView(view, MATCH_PARENT, MATCH_PARENT)
        view.animate().alpha(1f).setDuration(220L).start()
        if (stage == Stage.HOME) refreshHome()
    }

    // ─────────────────── Step 1: Welcome Stage ───────────────────

    private fun buildWelcomeView(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(UiKit.dp(this@MainActivity, 6), 0, UiKit.dp(this@MainActivity, 6), 0)
        }
        col.addView(View(this), LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        col.addView(HandsOffOrbView(this), LinearLayout.LayoutParams(UiKit.dp(this, 220), UiKit.dp(this, 220)))

        col.addView(
            UiKit.pageTitle(this, getString(R.string.welcome_title)).apply {
                gravity = Gravity.CENTER
                textSize = 30f
                setPadding(0, UiKit.dp(this@MainActivity, 20), 0, UiKit.dp(this@MainActivity, 10))
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT),
        )
        col.addView(
            UiKit.caption(this, getString(R.string.welcome_body)).apply {
                gravity = Gravity.CENTER
                textSize = 15.5f
                setPadding(UiKit.dp(this@MainActivity, 12), 0, UiKit.dp(this@MainActivity, 12), 0)
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT),
        )

        col.addView(View(this), LinearLayout.LayoutParams(MATCH_PARENT, 0, 1.2f))

        val startBtn = UiKit.pillButton(this, getString(R.string.get_started), primary = true).apply {
            setOnClickListener {
                openProviderSettings(onboarding = true)
            }
        }
        val skipBtn = TextView(this).apply {
            text = getString(R.string.skip_for_now)
            setTextColor(UiKit.MUTED)
            textSize = 14.5f
            gravity = Gravity.CENTER
            setPadding(0, UiKit.dp(this@MainActivity, 16), 0, UiKit.dp(this@MainActivity, 6))
            setOnClickListener {
                showStage(if (ControlAccessibilityService.instance == null) Stage.ACCESS else finishOnboarding())
            }
        }
        col.addView(startBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        col.addView(skipBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        return col
    }

    // ─────────────────── Step 3: Access / Orbit Stage ───────────────────

    private fun buildAccessView(): View {
        val isSamsung = Build.MANUFACTURER.equals("samsung", ignoreCase = true)
        val openAccessibility = { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topRow.addView(
            UiKit.backButton(this) { showStage(Stage.WELCOME) },
            LinearLayout.LayoutParams(UiKit.dp(this, 42), UiKit.dp(this, 42)),
        )
        col.addView(topRow)

        // HandsOff (fix): on Android 13+ the restricted-settings guide is the FIRST thing
        // shown — sideloaded apps cannot enable Accessibility until the user allows
        // restricted settings in App info. Previously it only appeared after a failed attempt.
        val showRestrictedGuide = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
        val headingText = getString(if (showRestrictedGuide) R.string.setup_restricted_title else R.string.setup_access_title)
        col.addView(
            UiKit.pageTitle(this, headingText).apply {
                setPadding(0, UiKit.dp(this@MainActivity, 14), 0, 0)
            },
        )

        val stageArt: View = if (showRestrictedGuide) RestrictedSettingsGuideView(this) else AppOrbitView(this)
        col.addView(
            stageArt,
            LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply {
                topMargin = UiKit.dp(this@MainActivity, 12)
                bottomMargin = UiKit.dp(this@MainActivity, 12)
            },
        )

        val controlsName = getString(R.string.controls_name)
        val bodyText = when {
            showRestrictedGuide && isSamsung -> getString(R.string.setup_galaxy_body, controlsName)
            showRestrictedGuide -> getString(R.string.setup_restricted_body, controlsName)
            else -> getString(R.string.setup_access_body)
        }
        col.addView(
            UiKit.caption(this, bodyText).apply {
                textSize = 14.5f
                setPadding(0, 0, 0, UiKit.dp(this@MainActivity, 18))
            },
        )

        val primaryBtn: Button = if (showRestrictedGuide) {
            UiKit.pillButton(this, getString(R.string.setup_step1_app_info), primary = true).apply {
                setOnClickListener { openAppInfo() }
            }
        } else {
            UiKit.pillButton(this, getString(R.string.open_accessibility), primary = true).apply {
                setOnClickListener {
                    triedAccessibility = true
                    openAccessibility()
                }
            }
        }
        col.addView(primaryBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val secondaryBtn = UiKit.pillButton(
            this,
            if (showRestrictedGuide) getString(R.string.setup_step2_accessibility) else getString(R.string.skip_for_now),
            primary = false,
        ).apply {
            setOnClickListener {
                if (showRestrictedGuide) {
                    triedAccessibility = true
                    openAccessibility()
                } else {
                    showStage(finishOnboarding())
                }
            }
        }
        col.addView(
            secondaryBtn,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = UiKit.dp(this@MainActivity, 10)
            },
        )

        // HandsOff: mic/notification ask and an obvious way to turn Accessibility back off.
        // (Restricted-settings steps are now the heading/body/guide above on Android 13+.)
        col.addView(
            UiKit.caption(this, getString(R.string.onboarding_perms_body)).apply {
                textSize = 13.5f
                setPadding(0, UiKit.dp(this@MainActivity, 10), 0, 0)
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT),
        )
        val permsBtn = UiKit.pillButton(this, getString(R.string.onboarding_perms_btn), primary = false).apply {
            setOnClickListener { requestOnboardingPermissions() }
        }
        col.addView(
            permsBtn,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = UiKit.dp(this@MainActivity, 10)
            },
        )
        val turnOffBtn = UiKit.pillButton(
            this,
            getString(R.string.turn_off_accessibility_btn),
            primary = false,
            fill = 0x33ef4444,
            ink = UiKit.DANGER,
            strokeColor = 0x44ef4444,
        ).apply {
            setOnClickListener { openAccessibility() }
        }
        col.addView(
            turnOffBtn,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = UiKit.dp(this@MainActivity, 10)
            },
        )
        col.addView(
            UiKit.caption(this, getString(R.string.turn_off_accessibility_hint, controlsName)).apply {
                textSize = 12.5f
                setPadding(0, UiKit.dp(this@MainActivity, 6), 0, 0)
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT),
        )
        return col
    }

    // ─────────────────── Step 4: Home Launchpad ───────────────────

    private fun buildHomeView(): View {
        val frame = FrameLayout(this)

        val more = ImageButton(this).apply {
            setImageResource(R.drawable.ic_more)
            contentDescription = getString(R.string.more_options)
            background = UiKit.roundedBg(this@MainActivity, UiKit.SURFACE_ALT, 999, UiKit.BORDER)
            setPadding(UiKit.dp(this@MainActivity, 10), UiKit.dp(this@MainActivity, 10), UiKit.dp(this@MainActivity, 10), UiKit.dp(this@MainActivity, 10))
            setOnClickListener { showOverflowMenu() }
        }
        homeMoreBtn = more
        frame.addView(more, FrameLayout.LayoutParams(UiKit.dp(this, 44), UiKit.dp(this, 44), Gravity.TOP or Gravity.END))

        val brand = TextView(this).apply {
            text = getString(R.string.app_name)
            setTextColor(UiKit.TEXT)
            textSize = 18f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER_VERTICAL
        }
        frame.addView(brand, FrameLayout.LayoutParams(WRAP_CONTENT, UiKit.dp(this, 44), Gravity.TOP or Gravity.START))

        val centerCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        val orbSize = UiKit.dp(this, 204)
        val orbContainer = object : FrameLayout(this) {
            override fun setPressed(pressed: Boolean) {
                super.setPressed(pressed)
                val s = if (pressed) 0.94f else 1f
                animate().scaleX(s).scaleY(s)
                    .setInterpolator(if (pressed) null else OvershootInterpolator(1.8f))
                    .setDuration(if (pressed) 80L else 230L)
                    .start()
            }
        }.apply {
            isClickable = true
            isFocusable = true
            setOnClickListener { handleOrbTap() }
            setOnLongClickListener { showOverflowMenu(); true }
        }

        val orbView = HandsOffOrbView(this).apply { configureGlider(visible = true, offsetYFraction = -0.14f) }
        homeOrb = orbView
        val orbText = TextView(this).apply {
            text = getString(R.string.start)
            setTextColor(0xffffffff.toInt())
            textSize = 22f
            letterSpacing = -0.015f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM
            setPadding(0, 0, 0, UiKit.dp(this@MainActivity, 38))
        }
        homeOrbLabel = orbText
        orbContainer.addView(orbView, MATCH_PARENT, MATCH_PARENT)
        orbContainer.addView(orbText, MATCH_PARENT, MATCH_PARENT)
        centerCol.addView(orbContainer, LinearLayout.LayoutParams(orbSize, orbSize))

        val status = UiKit.caption(this, "").apply {
            gravity = Gravity.CENTER
            textSize = 14f
            setPadding(UiKit.dp(this@MainActivity, 12), UiKit.dp(this@MainActivity, 16), UiKit.dp(this@MainActivity, 12), 0)
        }
        homeStatus = status
        centerCol.addView(status, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // Connected multi-provider switcher pill (visible when 2+ provider keys are linked)
        val provPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            background = UiKit.roundedBg(this@MainActivity, UiKit.SURFACE, 999, UiKit.BORDER)
            setPadding(UiKit.dp(this@MainActivity, 14), UiKit.dp(this@MainActivity, 9), UiKit.dp(this@MainActivity, 10), UiKit.dp(this@MainActivity, 9))
            setOnClickListener { showConnectedProvidersSheet() }
        }
        val dot = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(UiKit.GREEN)
            }
        }
        homeProviderDot = dot
        val provLabel = TextView(this).apply {
            setTextColor(UiKit.TEXT)
            textSize = 13.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        }
        homeProviderText = provLabel
        provPill.addView(dot, LinearLayout.LayoutParams(UiKit.dp(this, 8), UiKit.dp(this, 8)).apply {
            marginEnd = UiKit.dp(this@MainActivity, 8)
        })
        provPill.addView(provLabel)
        provPill.addView(
            ImageView(this).apply {
                setImageResource(R.drawable.ic_chevron_down)
                contentDescription = "Switch provider"
            },
            LinearLayout.LayoutParams(UiKit.dp(this, 18), UiKit.dp(this, 18)).apply {
                marginStart = UiKit.dp(this@MainActivity, 6)
            },
        )
        homeProviderPill = provPill
        centerCol.addView(
            provPill,
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                topMargin = UiKit.dp(this@MainActivity, 16)
            },
        )

        // Zero-key first 60 seconds row (shown only before user links an AI key)
        val zeroKeyRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        val offlineBtn = UiKit.pillButton(
            this,
            getString(R.string.home_zero_key_routines),
            primary = false,
            fill = 0x1a22c55e,
            ink = UiKit.GREEN,
            strokeColor = 0x4422c55e,
        ).apply {
            textSize = 12.5f
            minHeight = UiKit.dp(this@MainActivity, 38)
            setPadding(UiKit.dp(this@MainActivity, 14), 0, UiKit.dp(this@MainActivity, 14), 0)
            setOnClickListener { startActivity(Intent(this@MainActivity, RoutinesActivity::class.java)) }
        }
        val connectBtn = UiKit.pillButton(
            this,
            getString(R.string.home_zero_key_connect),
            primary = false,
            fill = 0x1a22d3ee,
            ink = UiKit.CYAN,
            strokeColor = 0x4422d3ee,
        ).apply {
            textSize = 12.5f
            minHeight = UiKit.dp(this@MainActivity, 38)
            setPadding(UiKit.dp(this@MainActivity, 14), 0, UiKit.dp(this@MainActivity, 14), 0)
            setOnClickListener { openProviderSettings() }
        }
        zeroKeyRow.addView(
            offlineBtn,
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                marginEnd = UiKit.dp(this@MainActivity, 8)
            },
        )
        zeroKeyRow.addView(connectBtn)
        homeZeroKeyRow = zeroKeyRow
        centerCol.addView(
            zeroKeyRow,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = UiKit.dp(this@MainActivity, 16)
            },
        )

        val widgetOffer = TextView(this).apply {
            text = getString(R.string.add_widget)
            setTextColor(UiKit.CYAN)
            textSize = 13.5f
            visibility = View.GONE
            setPadding(0, UiKit.dp(this@MainActivity, 16), 0, 0)
            setOnClickListener {
                HandsOffWidget.requestPin(this@MainActivity)
                visibility = View.GONE
            }
        }
        homeWidgetOffer = widgetOffer
        centerCol.addView(widgetOffer, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))

        frame.addView(
            centerCol,
            FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER),
        )

        frame.addView(
            UiKit.caption(this, getString(R.string.home_credit)).apply {
                textSize = 12.5f
                gravity = Gravity.CENTER
            },
            FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM),
        )
        return frame
    }

    private fun currentAccessibilityState(): AccessibilityState {
        val elapsed = (SystemClock.elapsedRealtime() - axCheckStartedAtMs).coerceAtLeast(0L)
        return AccessibilityHealth.currentState(this, elapsed)
    }

    private fun scheduleReconnectRecheckIfNeeded(state: AccessibilityState) {
        mainHandler.removeCallbacks(reconnectRecheckRunnable)
        if (state == AccessibilityState.RECONNECTING) {
            val elapsed = (SystemClock.elapsedRealtime() - axCheckStartedAtMs).coerceAtLeast(0L)
            val remaining = (AccessibilityHealth.RECONNECT_GRACE_MS - elapsed).coerceAtLeast(100L)
            mainHandler.postDelayed(reconnectRecheckRunnable, remaining)
        }
    }

    private fun refreshHome() {
        val cfg = store.load()
        val running = AgentForegroundService.active != null
        val axState = currentAccessibilityState()
        if (!running && axState == AccessibilityState.KILLED_BY_SYSTEM && canAutoSelfHeal(cfg)) {
            attemptAutoSelfHeal(startAfter = false)
        }
        scheduleReconnectRecheckIfNeeded(axState)
        val hasLiveKey = cfg.effectiveGeminiLiveKey().isNotBlank()
        val connected = store.connectedProviders()

        homeOrb?.setLive(running)
        homeOrbLabel?.text = getString(if (running) R.string.stop else R.string.start)

        homeStatus?.text = when {
            running -> AgentForegroundService.status.value
            selfHealingInFlight -> getString(R.string.home_auto_healing)
            axState == AccessibilityState.RECONNECTING -> getString(R.string.home_reconnecting_accessibility)
            axState == AccessibilityState.KILLED_BY_SYSTEM -> getString(R.string.home_accessibility_killed)
            axState == AccessibilityState.DISABLED -> getString(R.string.home_enable_accessibility)
            !hasLiveKey -> getString(R.string.home_connect_gemini_key)
            else -> "Gemini Live · ${cfg.geminiLiveModel}"
        }
        homeStatus?.setTextColor(
            when {
                running || selfHealingInFlight || axState == AccessibilityState.RECONNECTING -> UiKit.CYAN
                axState != AccessibilityState.CONNECTED || !hasLiveKey -> UiKit.AMBER
                else -> UiKit.MUTED
            },
        )

        if (!running && connected.size > 1) {
            val activeShort = shortProviderName(cfg.providerType)
            homeProviderText?.text = "$activeShort · ${connected.size} keys"
            (homeProviderDot?.background as? GradientDrawable)?.setColor(providerColor(cfg.providerType))
            homeProviderPill?.visibility = View.VISIBLE
        } else {
            homeProviderPill?.visibility = View.GONE
        }

        homeZeroKeyRow?.visibility = if (!running && !hasLiveKey && connected.isEmpty()) View.VISIBLE else View.GONE
        homeWidgetOffer?.visibility = if (!running && HandsOffWidget.shouldOfferWidget(this)) View.VISIBLE else View.GONE
    }

    private fun showConnectedProvidersSheet() {
        val connected = store.connectedProviders()
        val active = store.load().providerType
        val options = connected.map { type ->
            val masked = store.maskedKeyFor(type)
            val model = store.loadModelFor(type)
            val role = if (type == ProviderType.GEMINI) "Live Voice" else "Saved key"
            val sub = buildString {
                if (masked.isNotEmpty()) append(masked) else append("Local endpoint")
                if (model.isNotBlank()) append(" · $model")
            }
            DarkSheets.SheetOption(
                id = type.id,
                title = type.displayName.substringBefore(" ("),
                subtitle = sub,
                badge = role,
                badgeColor = if (type == ProviderType.GEMINI) UiKit.CYAN else UiKit.GREEN,
                badgeBg = if (type == ProviderType.GEMINI) 0x2622d3ee else 0x2622c55e,
            )
        } + DarkSheets.SheetOption(
            id = "__manage__",
            title = "Manage providers & keys",
            subtitle = "Connect, replace, or remove API keys",
        )
        DarkSheets.showPickerSheet(
            context = this,
            title = "Connected providers",
            subtitle = "Gemini Live uses your Google AI Studio key by default.",
            options = options,
            selectedId = active.id,
            searchable = false,
        ) { chosen ->
            if (chosen.id == "__manage__") {
                openProviderSettings()
            } else {
                store.setActiveProvider(ProviderType.fromId(chosen.id))
                refreshHome()
                Toast.makeText(this, "Active provider: ${chosen.title}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun handleOrbTap() {
        val running = AgentForegroundService.active
        if (running != null) {
            running.stopSession("Stopped by user")
            refreshHome()
            return
        }
        beginLiveSession()
    }

    private fun showOverflowMenu() {
        val currentVer = AppInfo.installedVersionName(this)
        val hero = DarkSheets.GridOption(
            id = "providers",
            iconRes = R.drawable.ic_key,
            title = getString(R.string.menu_providers),
            subtitle = "Keys, OAuth & models",
            accentColor = UiKit.CYAN,
        )
        val secondaryHero = DarkSheets.GridOption(
            id = "wake",
            iconRes = R.drawable.ic_mic,
            title = getString(R.string.menu_wake_word),
            subtitle = "Offline custom phrase & Voice Match",
            accentColor = 0xff60a5fa.toInt(),
        )
        val gridItems = listOf(
            DarkSheets.GridOption("copilot", R.drawable.ic_spark, getString(R.string.menu_copilot), "Silent bar", UiKit.CYAN),
            DarkSheets.GridOption("routines", R.drawable.ic_menu_routines, getString(R.string.menu_routines), "AI & Record", UiKit.GREEN),
            DarkSheets.GridOption("tasks", R.drawable.ic_menu_schedule, getString(R.string.menu_scheduled_tasks), "Auto schedule", UiKit.AMBER),
            DarkSheets.GridOption("memory", R.drawable.ic_menu_memory, getString(R.string.menu_memory), "Playbooks", 0xffa78bfa.toInt()),
            DarkSheets.GridOption("keep_alive", R.drawable.ic_menu_shield, getString(R.string.menu_keep_alive), "Stay active", 0xff34d399.toInt()),
            DarkSheets.GridOption("mcp", R.drawable.ic_menu_mcp, getString(R.string.menu_mcp), "SOON", 0xff64748b.toInt()),
            DarkSheets.GridOption("widget", R.drawable.ic_menu_widget, getString(R.string.menu_widget), "1×1 launcher", 0xff94a3b8.toInt()),
            DarkSheets.GridOption("replay", R.drawable.ic_menu_replay, getString(R.string.menu_replay_setup), "Setup guide", 0xff94a3b8.toInt()),
        )
        val footerItems = listOf(
            DarkSheets.GridOption("about", R.drawable.ic_menu_info, getString(R.string.menu_about), "v$currentVer · Based on AirPilot"),
            DarkSheets.GridOption("github", R.drawable.ic_menu_code, "GitHub"),
        )
        DarkSheets.showGridMenuSheet(
            this,
            getString(R.string.app_name),
            hero,
            gridItems,
            footerItems,
            secondaryHero = secondaryHero,
        ) { id ->
            when (id) {
                "providers" -> openProviderSettings()
                "copilot" -> {
                    com.balarakesh.handsoff.copilot.CopilotContextHolder.captureBeforeLaunch(this, ControlAccessibilityService.instance)
                    startActivity(Intent(this, SpotlightCopilotActivity::class.java))
                }
                "wake" -> startActivity(Intent(this, WakeWordSetupActivity::class.java))
                "tasks" -> startActivity(Intent(this, ScheduledTasksActivity::class.java))
                "routines" -> startActivity(Intent(this, RoutinesActivity::class.java))
                "memory" -> startActivity(Intent(this, MemoryActivity::class.java))
                "mcp" -> Toast.makeText(this, getString(R.string.menu_mcp_soon_toast), Toast.LENGTH_SHORT).show()
                "keep_alive" -> showKeepAliveSheet(needsReconnect = currentAccessibilityState() != AccessibilityState.CONNECTED)
                "about" -> startActivity(Intent(this, AboutActivity::class.java))
                "widget" -> {
                    if (!HandsOffWidget.requestPin(this)) {
                        Toast.makeText(this, "Pin widgets from your launcher's widget drawer", Toast.LENGTH_SHORT).show()
                    }
                }
                "replay" -> {
                    triedAccessibility = false
                    showStage(Stage.WELCOME)
                }
                "github" -> runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(GITHUB_URL))) }
            }
        }
    }

    private fun openAppInfo() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            .setData(Uri.fromParts("package", packageName, null))
        startActivity(intent)
    }

    private fun showAccessibilityRecoverySheet() {
        showKeepAliveSheet(needsReconnect = true)
    }

    private fun canAutoSelfHeal(cfg: ProviderConfig): Boolean {
        if (selfHealingInFlight) return false
        val now = SystemClock.elapsedRealtime()
        if (lastSelfHealAttemptMs != 0L && now - lastSelfHealAttemptMs < 15_000L) return false
        return SecureSettingsRebinder.hasPermission(this) ||
            (cfg.shizukuSelfHeal && ShizukuRebinder.hasPermission())
    }

    private fun attemptAutoSelfHeal(startAfter: Boolean) {
        if (selfHealingInFlight) return
        val useSecureSettings = SecureSettingsRebinder.hasPermission(this)
        val useShizuku = store.load().shizukuSelfHeal && ShizukuRebinder.hasPermission()
        if (!useSecureSettings && !useShizuku) {
            if (startAfter) showAccessibilityRecoverySheet()
            return
        }
        lastSelfHealAttemptMs = SystemClock.elapsedRealtime()
        selfHealingInFlight = true
        if (startAfter) pendingStartAfterReconnect = true
        homeStatus?.text = getString(if (useSecureSettings) R.string.home_auto_healing else R.string.home_shizuku_healing)
        homeStatus?.setTextColor(UiKit.CYAN)
        mainScope.launch {
            val ok = when {
                useSecureSettings -> runCatching { SecureSettingsRebinder.rebindControls(this@MainActivity) }.getOrDefault(false)
                else -> runCatching { ShizukuRebinder.rebindControls(this@MainActivity) }.getOrDefault(false)
            }
            selfHealingInFlight = false
            if (isFinishing || isDestroyed) return@launch
            if (ok) {
                axCheckStartedAtMs = SystemClock.elapsedRealtime()
                scheduleReconnectRecheckIfNeeded(AccessibilityState.RECONNECTING)
                if (currentStage == Stage.HOME) refreshHome()
            } else {
                val shouldShowSheet = pendingStartAfterReconnect
                pendingStartAfterReconnect = false
                if (currentStage == Stage.HOME) refreshHome()
                if (shouldShowSheet) showAccessibilityRecoverySheet()
            }
        }
    }

    private fun showKeepAliveSheet(needsReconnect: Boolean) {
        val cfg = store.load()
        val standbyOn = cfg.alwaysReadyKeepAlive
        val standbyActive = standbyOn && KeepAliveService.isRunning
        val secureHealGranted = SecureSettingsRebinder.hasPermission(this)
        val unusedOff = AccessibilityHealth.isUnusedAppRestrictionsDisabled(this)
        val shizukuRunning = ShizukuRebinder.isShizukuRunning()
        val shizukuReady = ShizukuRebinder.hasPermission()
        val batteryOk = AccessibilityHealth.isIgnoringBatteryOptimizations(this)
        val autostartIntent = AccessibilityHealth.buildXiaomiAutostartIntent(this)
        val isXiaomi = AccessibilityHealth.isXiaomiFamily() || autostartIntent != null
        val controlsName = getString(R.string.controls_name)

        val options = buildList {
            if (needsReconnect || currentAccessibilityState() != AccessibilityState.CONNECTED) {
                add(
                    DarkSheets.SheetOption(
                        id = "reconnect",
                        title = getString(R.string.keep_alive_reconnect_title),
                        subtitle = getString(R.string.keep_alive_reconnect_sub, controlsName),
                        badge = getString(R.string.badge_fix_now),
                        badgeColor = UiKit.AMBER,
                        badgeBg = 0x26f59e0b,
                    ),
                )
            }
            add(
                DarkSheets.SheetOption(
                    id = "standby",
                    title = getString(R.string.keep_alive_standby_title),
                    subtitle = getString(R.string.keep_alive_standby_sub),
                    badge = getString(
                        when {
                            standbyActive -> R.string.badge_active
                            standbyOn -> R.string.badge_enabled
                            else -> R.string.badge_recommended
                        },
                    ),
                    badgeColor = if (standbyOn) UiKit.GREEN else UiKit.CYAN,
                    badgeBg = if (standbyOn) 0x2622c55e else 0x2622d3ee,
                ),
            )
            add(
                DarkSheets.SheetOption(
                    id = "secure_heal",
                    title = getString(R.string.keep_alive_secure_heal_title),
                    subtitle = getString(
                        if (secureHealGranted) R.string.keep_alive_secure_heal_active_sub else R.string.keep_alive_secure_heal_sub,
                    ),
                    badge = getString(if (secureHealGranted) R.string.badge_active else R.string.badge_optional_adb),
                    badgeColor = if (secureHealGranted) UiKit.GREEN else UiKit.CYAN,
                    badgeBg = if (secureHealGranted) 0x2622c55e else 0x2622d3ee,
                ),
            )
            if (shizukuRunning || cfg.shizukuSelfHeal) {
                add(
                    DarkSheets.SheetOption(
                        id = "shizuku",
                        title = getString(R.string.keep_alive_shizuku_title),
                        subtitle = getString(R.string.keep_alive_shizuku_sub),
                        badge = getString(if (shizukuReady && cfg.shizukuSelfHeal) R.string.badge_active else R.string.badge_fix_now),
                        badgeColor = if (shizukuReady && cfg.shizukuSelfHeal) UiKit.GREEN else UiKit.CYAN,
                        badgeBg = if (shizukuReady && cfg.shizukuSelfHeal) 0x2622c55e else 0x2622d3ee,
                    ),
                )
            }
            add(
                DarkSheets.SheetOption(
                    id = "battery",
                    title = getString(R.string.keep_alive_battery_title),
                    subtitle = getString(R.string.keep_alive_battery_sub),
                    badge = getString(if (batteryOk) R.string.badge_enabled else R.string.badge_fix_now),
                    badgeColor = if (batteryOk) UiKit.GREEN else UiKit.AMBER,
                    badgeBg = if (batteryOk) 0x2622c55e else 0x26f59e0b,
                ),
            )
            add(
                DarkSheets.SheetOption(
                    id = "app_info",
                    title = getString(R.string.keep_alive_unused_title),
                    subtitle = getString(if (unusedOff) R.string.keep_alive_unused_ok_sub else R.string.keep_alive_unused_sub),
                    badge = getString(if (unusedOff) R.string.badge_enabled else R.string.badge_fix_now),
                    badgeColor = if (unusedOff) UiKit.GREEN else UiKit.AMBER,
                    badgeBg = if (unusedOff) 0x2622c55e else 0x26f59e0b,
                ),
            )
            if (isXiaomi) {
                add(
                    DarkSheets.SheetOption(
                        id = "autostart",
                        title = getString(R.string.keep_alive_autostart_title),
                        subtitle = getString(R.string.keep_alive_autostart_sub),
                        badge = "HyperOS",
                        badgeColor = UiKit.CYAN,
                        badgeBg = 0x2622d3ee,
                    ),
                )
                add(
                    DarkSheets.SheetOption(
                        id = "recents_lock",
                        title = getString(R.string.keep_alive_lock_title),
                        subtitle = getString(R.string.keep_alive_lock_sub),
                        badge = getString(R.string.badge_tip),
                        badgeColor = UiKit.CYAN,
                        badgeBg = 0x2622d3ee,
                    ),
                )
            }
        }

        val subtitle = getString(if (needsReconnect) R.string.keep_alive_killed_subtitle else R.string.keep_alive_subtitle)
        DarkSheets.showPickerSheet(
            context = this,
            title = getString(R.string.keep_alive_title),
            subtitle = subtitle,
            options = options,
            selectedId = null,
            searchable = false,
        ) { chosen ->
            when (chosen.id) {
                "reconnect" -> runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                "standby" -> {
                    val next = !store.load().alwaysReadyKeepAlive
                    store.setAlwaysReadyKeepAlive(next)
                    KeepAliveService.sync(this)
                    syncRecentsShield()
                    Toast.makeText(
                        this,
                        if (next) "Always-Ready Standby enabled" else "Always-Ready Standby paused",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
                "secure_heal" -> {
                    if (SecureSettingsRebinder.hasPermission(this)) {
                        if (needsReconnect) {
                            attemptAutoSelfHeal(startAfter = false)
                        } else {
                            Toast.makeText(this, "Instant Auto-Heal is already active", Toast.LENGTH_SHORT).show()
                        }
                    } else {
                        val cmd = SecureSettingsRebinder.adbGrantCommand(packageName)
                        val cm = getSystemService(ClipboardManager::class.java)
                        cm?.setPrimaryClip(ClipData.newPlainText("HandsOff ADB grant", cmd))
                        Toast.makeText(this, "Copied ADB command to clipboard", Toast.LENGTH_LONG).show()
                    }
                }
                "shizuku" -> {
                    if (!ShizukuRebinder.isShizukuRunning()) {
                        Toast.makeText(this, "Start Shizuku first to enable auto-reconnect", Toast.LENGTH_SHORT).show()
                    } else if (!ShizukuRebinder.hasPermission()) {
                        ShizukuRebinder.requestPermission()
                    } else {
                        val enable = !cfg.shizukuSelfHeal || needsReconnect
                        store.setShizukuSelfHeal(enable)
                        if (needsReconnect && enable) {
                            attemptAutoSelfHeal(startAfter = false)
                        } else {
                            Toast.makeText(
                                this,
                                if (enable) "Shizuku auto-reconnect enabled" else "Shizuku auto-reconnect disabled",
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                    }
                }
                "battery" -> runCatching { startActivity(AccessibilityHealth.buildBatteryUnrestrictedIntent(this)) }
                    .onFailure { openAppInfo() }
                "autostart" -> runCatching {
                    startActivity(autostartIntent ?: AccessibilityHealth.buildKeepAliveIntent(this))
                }.onFailure { openAppInfo() }
                "recents_lock", "app_info" -> openAppInfo()
            }
        }
    }

    private fun beginLiveSession() {
        when (val axState = currentAccessibilityState()) {
            AccessibilityState.CONNECTED -> Unit
            AccessibilityState.RECONNECTING -> {
                pendingStartAfterReconnect = true
                scheduleReconnectRecheckIfNeeded(axState)
                Toast.makeText(this, getString(R.string.home_reconnecting_accessibility), Toast.LENGTH_SHORT).show()
                return
            }
            AccessibilityState.KILLED_BY_SYSTEM -> {
                if (canAutoSelfHeal(store.load())) {
                    attemptAutoSelfHeal(startAfter = true)
                    return
                }
                showAccessibilityRecoverySheet()
                return
            }
            AccessibilityState.DISABLED -> {
                DarkSheets.showConfirmSheet(
                    context = this,
                    title = getString(R.string.setup_access_title),
                    message = getString(R.string.setup_access_body),
                    confirmLabel = getString(R.string.open_accessibility),
                ) {
                    triedAccessibility = true
                    showStage(Stage.ACCESS)
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
                return
            }
        }
        val cfg: ProviderConfig = store.load()
        val error = cfg.validateForMode(SessionMode.GEMINI_LIVE)
        if (error != null) {
            Toast.makeText(this, error, Toast.LENGTH_LONG).show()
            openProviderSettings()
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        startCaptureOrLaunch()
    }

    private fun requestScreenCapture() {
        val mgr = getSystemService(MediaProjectionManager::class.java)
        screenCaptureLauncher.launch(mgr.createScreenCaptureIntent())
    }

    private fun shortProviderName(type: ProviderType): String = when (type) {
        ProviderType.GEMINI -> "Gemini"
        ProviderType.OPENROUTER -> "OpenRouter"
        ProviderType.GROQ -> "Groq"
        ProviderType.OLLAMA -> "Ollama"
        ProviderType.OPENAI_COMPATIBLE -> "Custom"
    }

    private fun providerColor(type: ProviderType): Int = when (type) {
        ProviderType.GEMINI -> UiKit.CYAN
        ProviderType.OPENROUTER -> 0xffa78bfa.toInt()
        ProviderType.GROQ -> UiKit.AMBER
        ProviderType.OLLAMA -> UiKit.GREEN
        ProviderType.OPENAI_COMPATIBLE -> UiKit.ACCENT
    }
}
