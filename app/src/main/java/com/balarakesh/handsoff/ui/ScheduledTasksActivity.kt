// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.ui

import android.app.Dialog
import android.app.TimePickerDialog
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognizerIntent
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.balarakesh.handsoff.R
import com.balarakesh.handsoff.notifications.HandsOffNotificationListener
import com.balarakesh.handsoff.routines.RoutineDatabase
import com.balarakesh.handsoff.scheduler.LockPolicy
import com.balarakesh.handsoff.scheduler.ScheduleCalculator
import com.balarakesh.handsoff.scheduler.ScheduleType
import com.balarakesh.handsoff.scheduler.ScheduledTask
import com.balarakesh.handsoff.scheduler.ScheduledTaskDatabase
import com.balarakesh.handsoff.scheduler.TaskAlarmReceiver
import com.balarakesh.handsoff.scheduler.TaskRunStatus
import com.balarakesh.handsoff.scheduler.TaskScheduler
import com.balarakesh.handsoff.service.AgentForegroundService
import com.balarakesh.handsoff.service.ControlAccessibilityService
import com.balarakesh.handsoff.service.KeepAliveService
import com.balarakesh.handsoff.triggers.EventTrigger
import com.balarakesh.handsoff.triggers.EventTriggerDatabase
import com.balarakesh.handsoff.triggers.EventTriggerEngine
import com.balarakesh.handsoff.triggers.TriggerActionKind
import com.balarakesh.handsoff.triggers.TriggerType
import java.util.Locale

/**
 * Pure OLED management dashboard for HandsOff's Autonomous Task Scheduler.
 * Displays Exact Alarm health, 1-tap quick recipes, active task cards with
 * 7-run status dots, and a full task creation dialog.
 */
class ScheduledTasksActivity : ComponentActivity() {
    private data class Recipe(
        val titleRes: Int,
        val prompt: String,
        val badgeRes: Int,
        val type: ScheduleType,
        val hour: Int,
        val minute: Int,
        val intervalMinutes: Int,
        val lockPolicy: LockPolicy,
        val requireWifi: Boolean,
        val quietStart: Int = -1,
        val quietEnd: Int = -1,
    )

    private data class TriggerRecipe(
        val titleRes: Int,
        val badgeRes: Int,
        val type: TriggerType,
        val matchValue: String,
        val prompt: String,
    )

    private lateinit var db: ScheduledTaskDatabase
    private lateinit var triggerDb: EventTriggerDatabase
    private lateinit var routineDb: RoutineDatabase
    private lateinit var exactBanner: LinearLayout
    private lateinit var tasksContainer: LinearLayout
    private lateinit var emptyState: TextView
    private lateinit var timeSection: LinearLayout
    private lateinit var eventsSection: LinearLayout
    private lateinit var tabTimeBtn: TextView
    private lateinit var tabEventsBtn: TextView
    private lateinit var notifBanner: LinearLayout
    private lateinit var notifActiveCard: LinearLayout
    private lateinit var triggersContainer: LinearLayout
    private lateinit var triggersEmptyState: TextView
    private var showingEventsTab = false
    private var activeSpeechField: EditText? = null

    private val speechLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val spoken = res.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.trim()
        val target = activeSpeechField
        activeSpeechField = null
        if (!spoken.isNullOrEmpty() && target != null) {
            val cur = target.text?.toString().orEmpty().trim()
            val merged = if (cur.isEmpty()) spoken else "$cur $spoken"
            target.setText(merged)
            target.setSelection(merged.length)
        }
    }

    private val recipes by lazy {
        listOf(
            Recipe(
                titleRes = R.string.sched_recipe_weather_title,
                prompt = "Search Google for today's weather forecast and show a concise summary card",
                badgeRes = R.string.sched_recipe_weather_badge,
                type = ScheduleType.DAILY,
                hour = 8,
                minute = 0,
                intervalMinutes = 60,
                lockPolicy = LockPolicy.RUN_ON_UNLOCK,
                requireWifi = false,
            ),
            Recipe(
                titleRes = R.string.sched_recipe_hourly_title,
                prompt = "Check my phone battery level and top visible alert, then show a 1-line status card",
                badgeRes = R.string.sched_recipe_hourly_badge,
                type = ScheduleType.INTERVAL,
                hour = 8,
                minute = 0,
                intervalMinutes = 60,
                lockPolicy = LockPolicy.SKIP_IF_LOCKED,
                requireWifi = false,
                quietStart = 23,
                quietEnd = 7,
            ),
            Recipe(
                titleRes = R.string.sched_recipe_news_title,
                prompt = "Search Google for top tech news headlines today and summarize the 3 main points in an answer card",
                badgeRes = R.string.sched_recipe_news_badge,
                type = ScheduleType.DAILY,
                hour = 9,
                minute = 0,
                intervalMinutes = 60,
                lockPolicy = LockPolicy.NOTIFY_ONLY,
                requireWifi = true,
            ),
            Recipe(
                titleRes = R.string.sched_recipe_night_title,
                prompt = "Open Settings sound or display and remind me to rest my eyes with a short card",
                badgeRes = R.string.sched_recipe_night_badge,
                type = ScheduleType.DAILY,
                hour = 23,
                minute = 0,
                intervalMinutes = 60,
                lockPolicy = LockPolicy.NOTIFY_ONLY,
                requireWifi = false,
            ),
        )
    }

    private val triggerRecipes by lazy {
        listOf(
            TriggerRecipe(
                titleRes = R.string.trig_recipe_car_title,
                badgeRes = R.string.trig_recipe_car_badge,
                type = TriggerType.BLUETOOTH_CONNECTED,
                matchValue = "",
                prompt = "Read my latest incoming WhatsApp and SMS notifications briefly.",
            ),
            TriggerRecipe(
                titleRes = R.string.trig_recipe_wifi_title,
                badgeRes = R.string.trig_recipe_wifi_badge,
                type = TriggerType.WIFI_CONNECTED,
                matchValue = "",
                prompt = "Show a 1-line status card with my battery level and active notifications count.",
            ),
            TriggerRecipe(
                titleRes = R.string.trig_recipe_unplug_title,
                badgeRes = R.string.trig_recipe_unplug_badge,
                type = TriggerType.POWER_DISCONNECTED,
                matchValue = "",
                prompt = "Search Google for today's weather forecast and show a concise summary card.",
            ),
            TriggerRecipe(
                titleRes = R.string.trig_recipe_vip_title,
                badgeRes = R.string.trig_recipe_vip_badge,
                type = TriggerType.NOTIFICATION_MATCH,
                matchValue = "delivery",
                prompt = "Summarize this incoming alert concisely in a card: {event}",
            ),
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        db = ScheduledTaskDatabase(this)
        triggerDb = EventTriggerDatabase(this)
        routineDb = RoutineDatabase(this)

        val scroll = ScrollView(this).apply {
            setBackgroundColor(UiKit.BG)
            isFillViewport = true
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(content, MATCH_PARENT, WRAP_CONTENT)
        UiKit.applySystemBarPadding(scroll, content, horizDp = 20, topExtraDp = 12, bottomExtraDp = 28)

        // Header
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, UiKit.dp(this@ScheduledTasksActivity, 14))
        }
        header.addView(UiKit.backButton(this) { finish() })
        header.addView(
            UiKit.pageTitle(this, getString(R.string.sched_title)).apply {
                textSize = 21f
                setPadding(
                    UiKit.dp(this@ScheduledTasksActivity, 12),
                    0,
                    UiKit.dp(this@ScheduledTasksActivity, 8),
                    0,
                )
            },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f),
        )
        val addBtn = UiKit.pillButton(
            this,
            getString(R.string.sched_new_btn),
            primary = true,
        ).apply {
            textSize = 13.5f
            minHeight = UiKit.dp(this@ScheduledTasksActivity, 40)
            setPadding(
                UiKit.dp(this@ScheduledTasksActivity, 16),
                UiKit.dp(this@ScheduledTasksActivity, 6),
                UiKit.dp(this@ScheduledTasksActivity, 16),
                UiKit.dp(this@ScheduledTasksActivity, 6),
            )
            setOnClickListener {
                if (showingEventsTab) showCreateTriggerDialog() else showCreateTaskDialog()
            }
        }
        header.addView(addBtn)
        content.addView(header)

        content.addView(
            UiKit.caption(this, getString(R.string.sched_subtitle)).apply {
                setPadding(0, 0, 0, UiKit.dp(this@ScheduledTasksActivity, 12))
            },
        )

        // Segmented switcher: By Time | By Event
        val tabBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = UiKit.roundedBg(this@ScheduledTasksActivity, UiKit.SURFACE, 999, UiKit.BORDER)
            val p = UiKit.dp(this@ScheduledTasksActivity, 4)
            setPadding(p, p, p, p)
        }
        tabTimeBtn = TextView(this).apply {
            text = getString(R.string.sched_tab_time)
            textSize = 13.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, UiKit.dp(this@ScheduledTasksActivity, 9), 0, UiKit.dp(this@ScheduledTasksActivity, 9))
            setOnClickListener { switchTab(showEvents = false) }
        }
        tabEventsBtn = TextView(this).apply {
            text = getString(R.string.sched_tab_events)
            textSize = 13.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, UiKit.dp(this@ScheduledTasksActivity, 9), 0, UiKit.dp(this@ScheduledTasksActivity, 9))
            setOnClickListener { switchTab(showEvents = true) }
        }
        tabBar.addView(tabTimeBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        tabBar.addView(tabEventsBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        content.addView(
            tabBar,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                bottomMargin = UiKit.dp(this@ScheduledTasksActivity, 14)
            },
        )

        timeSection = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(timeSection, MATCH_PARENT, WRAP_CONTENT)

        // Exact Alarm Banner
        exactBanner = UiKit.card(this).apply {
            background = UiKit.roundedBg(this@ScheduledTasksActivity, 0x1ff59e0b, 14, 0x55f59e0b)
            visibility = View.GONE
        }
        val bannerTop = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val bannerText = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        bannerText.addView(
            UiKit.sectionTitle(this, getString(R.string.sched_exact_title)).apply {
                setTextColor(UiKit.AMBER)
            },
        )
        bannerText.addView(UiKit.caption(this, getString(R.string.sched_exact_sub)))
        bannerTop.addView(bannerText, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        val allowBtn = UiKit.pillButton(
            this,
            getString(R.string.sched_exact_btn),
            primary = false,
            fill = 0x33f59e0b,
            ink = UiKit.AMBER,
            strokeColor = 0x66f59e0b,
        ).apply {
            textSize = 12.5f
            minHeight = UiKit.dp(this@ScheduledTasksActivity, 36)
            setPadding(
                UiKit.dp(this@ScheduledTasksActivity, 14),
                UiKit.dp(this@ScheduledTasksActivity, 4),
                UiKit.dp(this@ScheduledTasksActivity, 14),
                UiKit.dp(this@ScheduledTasksActivity, 4),
            )
            setOnClickListener { openExactAlarmSettings() }
        }
        bannerTop.addView(
            allowBtn,
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                marginStart = UiKit.dp(this@ScheduledTasksActivity, 10)
            },
        )
        exactBanner.addView(bannerTop)
        timeSection.addView(exactBanner)

        // 1-Tap Quick Recipes
        timeSection.addView(
            UiKit.sectionTitle(this, getString(R.string.sched_recipes_title)).apply {
                setPadding(0, UiKit.dp(this@ScheduledTasksActivity, 4), 0, UiKit.dp(this@ScheduledTasksActivity, 6))
            },
        )
        val recipeScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(0, 0, 0, UiKit.dp(this@ScheduledTasksActivity, 14))
        }
        val recipeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        recipes.forEach { r ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = UiKit.roundedBg(this@ScheduledTasksActivity, UiKit.SURFACE, 14, UiKit.BORDER)
                setPadding(
                    UiKit.dp(this@ScheduledTasksActivity, 14),
                    UiKit.dp(this@ScheduledTasksActivity, 12),
                    UiKit.dp(this@ScheduledTasksActivity, 14),
                    UiKit.dp(this@ScheduledTasksActivity, 12),
                )
                setOnClickListener { addRecipeTask(r) }
            }
            card.addView(
                TextView(this).apply {
                    text = getString(r.titleRes)
                    setTextColor(UiKit.TEXT)
                    textSize = 14f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                },
            )
            card.addView(
                TextView(this).apply {
                    text = getString(r.badgeRes)
                    setTextColor(UiKit.CYAN)
                    textSize = 12f
                    setPadding(0, UiKit.dp(this@ScheduledTasksActivity, 4), 0, 0)
                },
            )
            recipeRow.addView(
                card,
                LinearLayout.LayoutParams(UiKit.dp(this@ScheduledTasksActivity, 180), WRAP_CONTENT).apply {
                    marginEnd = UiKit.dp(this@ScheduledTasksActivity, 10)
                },
            )
        }
        recipeScroll.addView(recipeRow)
        timeSection.addView(recipeScroll)

        // Task List Header
        timeSection.addView(
            UiKit.sectionTitle(this, getString(R.string.sched_your_tasks_title)).apply {
                setPadding(0, UiKit.dp(this@ScheduledTasksActivity, 2), 0, UiKit.dp(this@ScheduledTasksActivity, 8))
            },
        )
        tasksContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        timeSection.addView(tasksContainer, MATCH_PARENT, WRAP_CONTENT)

        emptyState = UiKit.caption(this, getString(R.string.sched_empty)).apply {
            gravity = Gravity.CENTER
            textSize = 14f
            setPadding(
                UiKit.dp(this@ScheduledTasksActivity, 20),
                UiKit.dp(this@ScheduledTasksActivity, 28),
                UiKit.dp(this@ScheduledTasksActivity, 20),
                UiKit.dp(this@ScheduledTasksActivity, 28),
            )
            background = UiKit.roundedBg(this@ScheduledTasksActivity, UiKit.SURFACE, 16, UiKit.BORDER)
        }
        timeSection.addView(emptyState, MATCH_PARENT, WRAP_CONTENT)

        // Event Triggers Section ("By Event" tab)
        eventsSection = buildEventsSection()
        eventsSection.visibility = View.GONE
        content.addView(eventsSection, MATCH_PARENT, WRAP_CONTENT)

        switchTab(showEvents = false)
        setContentView(scroll)
    }

    override fun onResume() {
        super.onResume()
        refreshUi()
        refreshEventsUi()
    }

    private fun isArabicLocale(): Boolean =
        resources.configuration.locales[0]?.language == "ar"

    private fun refreshUi() {
        exactBanner.visibility = if (TaskScheduler.canScheduleExactAlarms(this)) View.GONE else View.VISIBLE
        val tasks = db.listAll()
        tasksContainer.removeAllViews()
        emptyState.visibility = if (tasks.isEmpty()) View.VISIBLE else View.GONE
        val isAr = isArabicLocale()
        val now = System.currentTimeMillis()
        tasks.forEach { task ->
            tasksContainer.addView(buildTaskCard(task, now, isAr))
        }
    }

    private fun buildTaskCard(task: ScheduledTask, nowMs: Long, isAr: Boolean): View {
        val card = UiKit.card(this)
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(
            TextView(this).apply {
                text = task.title
                setTextColor(if (task.enabled) UiKit.TEXT else UiKit.MUTED)
                textSize = 15.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            },
        )
        val metaLine = buildString {
            append(ScheduleCalculator.formatScheduleBadge(task, isAr))
            if (task.enabled) {
                append(" · ")
                append(ScheduleCalculator.formatCountdown(task.triggerAtMs, nowMs, isAr))
            }
            if (task.requireWifi) append(" · Wi-Fi")
            if (task.requireCharging) append(" · ⚡")
            if (task.quietStartHour >= 0 && task.quietEndHour >= 0) {
                append(" · ")
                append(if (isAr) "هدوء ${task.quietStartHour}–${task.quietEndHour}" else "Quiet ${task.quietStartHour}–${task.quietEndHour}")
            }
        }
        titleCol.addView(
            TextView(this).apply {
                text = metaLine
                setTextColor(UiKit.CYAN)
                textSize = 12f
                setPadding(0, UiKit.dp(this@ScheduledTasksActivity, 2), 0, 0)
            },
        )
        topRow.addView(titleCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

        val sw = Switch(this).apply {
            isChecked = task.enabled
            thumbTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(UiKit.CYAN, 0xff9ca3af.toInt()),
            )
            trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(0x5522d3ee, UiKit.BORDER),
            )
            setOnCheckedChangeListener { _, checked ->
                val updated = if (checked) {
                    val next = ScheduleCalculator.computeNextTriggerMs(task.copy(enabled = true), System.currentTimeMillis())
                    task.copy(enabled = true, triggerAtMs = next, pendingUnlock = false)
                } else {
                    task.copy(enabled = false, pendingUnlock = false)
                }
                db.upsert(updated)
                if (checked) TaskScheduler.scheduleTask(this@ScheduledTasksActivity, updated)
                else TaskScheduler.cancelTask(this@ScheduledTasksActivity, updated.id)
                refreshUi()
            }
        }
        topRow.addView(sw)
        card.addView(topRow)

        card.addView(
            UiKit.caption(this, task.prompt).apply {
                maxLines = 2
                setPadding(0, UiKit.dp(this@ScheduledTasksActivity, 8), 0, UiKit.dp(this@ScheduledTasksActivity, 8))
            },
        )

        // 7-run status dot strip + lock policy badge
        val dotsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, UiKit.dp(this@ScheduledTasksActivity, 8))
        }
        val dots = TaskStatusDotsView(this)
        val runs = db.recentRuns(task.id, limit = 7).map { it.status }
        dots.setStatuses(runs)
        dotsRow.addView(dots)
        val policyText = when (task.lockPolicy) {
            LockPolicy.RUN_ON_UNLOCK -> getString(R.string.sched_lock_unlock)
            LockPolicy.NOTIFY_ONLY -> getString(R.string.sched_lock_notify)
            LockPolicy.SKIP_IF_LOCKED -> getString(R.string.sched_lock_skip)
        }
        val policyBadgeColor = when (task.lastStatus) {
            TaskRunStatus.SUCCESS -> UiKit.GREEN
            TaskRunStatus.FAILED -> UiKit.DANGER
            TaskRunStatus.PENDING_UNLOCK -> UiKit.AMBER
            else -> UiKit.MUTED
        }
        val spacer = View(this)
        dotsRow.addView(spacer, LinearLayout.LayoutParams(0, 1, 1f))
        dotsRow.addView(
            UiKit.badge(
                this,
                policyText,
                0x1a22d3ee,
                policyBadgeColor,
            ),
        )
        card.addView(dotsRow)

        if (task.lastSummary.isNotBlank()) {
            card.addView(
                TextView(this).apply {
                    text = "${task.lastStatus.id}: ${task.lastSummary}"
                    setTextColor(UiKit.MUTED)
                    textSize = 11.5f
                    maxLines = 2
                    setPadding(0, 0, 0, UiKit.dp(this@ScheduledTasksActivity, 8))
                },
            )
        }

        // Actions Row: Run Now + Delete
        val actionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val runBtn = UiKit.pillButton(
            this,
            getString(R.string.sched_action_run_now),
            primary = false,
            fill = 0x2622d3ee,
            ink = UiKit.CYAN,
            strokeColor = 0x4422d3ee,
        ).apply {
            textSize = 12.5f
            minHeight = UiKit.dp(this@ScheduledTasksActivity, 36)
            setOnClickListener { runTaskNow(task) }
        }
        actionsRow.addView(
            runBtn,
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                marginEnd = UiKit.dp(this@ScheduledTasksActivity, 6)
            },
        )
        val editBtn = UiKit.pillButton(
            this,
            getString(R.string.sched_edit_btn),
            primary = false,
            fill = UiKit.SURFACE_ALT,
            ink = UiKit.TEXT,
            strokeColor = UiKit.BORDER,
        ).apply {
            textSize = 12.5f
            minHeight = UiKit.dp(this@ScheduledTasksActivity, 36)
            setOnClickListener { showCreateTaskDialog(existing = task) }
        }
        actionsRow.addView(
            editBtn,
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                marginEnd = UiKit.dp(this@ScheduledTasksActivity, 6)
            },
        )
        val deleteBtn = UiKit.pillButton(
            this,
            getString(R.string.sched_delete_btn),
            primary = false,
            fill = UiKit.SURFACE_ALT,
            ink = UiKit.DANGER,
            strokeColor = 0x33ef4444,
        ).apply {
            textSize = 12.5f
            minHeight = UiKit.dp(this@ScheduledTasksActivity, 36)
            setOnClickListener {
                TaskScheduler.cancelTask(this@ScheduledTasksActivity, task.id)
                db.delete(task.id)
                refreshUi()
            }
        }
        actionsRow.addView(deleteBtn)
        card.addView(actionsRow)
        return card
    }

    private fun runTaskNow(task: ScheduledTask) {
        if (AgentForegroundService.active != null) {
            Toast.makeText(this, getString(R.string.sched_busy_toast), Toast.LENGTH_SHORT).show()
            return
        }
        val access = ControlAccessibilityService.instance
        if (access == null || !access.canTakeScreenshotNow()) {
            Toast.makeText(this, getString(R.string.sched_notif_needs_controls_body), Toast.LENGTH_LONG).show()
            return
        }
        val now = System.currentTimeMillis()
        db.markRunResult(task.id, TaskRunStatus.RUNNING, "Running…", now, now)
        val intent = AgentForegroundService.scheduledTaskIntent(this, task)
        ContextCompat.startForegroundService(this, intent)
        Toast.makeText(this, getString(R.string.sched_started_toast, task.title), Toast.LENGTH_SHORT).show()
        finish()
    }

    private fun addRecipeTask(recipe: Recipe) {
        val base = ScheduledTask(
            title = getString(recipe.titleRes),
            prompt = recipe.prompt,
            scheduleType = recipe.type,
            hourOfDay = recipe.hour,
            minuteOfHour = recipe.minute,
            intervalMinutes = recipe.intervalMinutes,
            lockPolicy = recipe.lockPolicy,
            requireWifi = recipe.requireWifi,
            quietStartHour = recipe.quietStart,
            quietEndHour = recipe.quietEnd,
        )
        val next = ScheduleCalculator.computeNextTriggerMs(base, System.currentTimeMillis())
        val saved = base.copy(triggerAtMs = next)
        db.upsert(saved)
        TaskScheduler.scheduleTask(this, saved)
        Toast.makeText(this, getString(R.string.sched_created_toast, saved.title), Toast.LENGTH_SHORT).show()
        refreshUi()
    }

    private fun launchVoiceDictation(target: EditText) {
        activeSpeechField = target
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, if (isArabicLocale()) "ar-EG" else "en-US")
            putExtra(RecognizerIntent.EXTRA_PROMPT, getString(R.string.sched_field_prompt))
        }
        runCatching { speechLauncher.launch(intent) }
            .onFailure {
                activeSpeechField = null
                Toast.makeText(this, getString(R.string.voice_dictate_unavailable), Toast.LENGTH_SHORT).show()
            }
    }

    private fun showCreateTaskDialog(existing: ScheduledTask? = null) {
        var selectedType = existing?.scheduleType ?: ScheduleType.DAILY
        var selectedLock = existing?.lockPolicy ?: LockPolicy.RUN_ON_UNLOCK
        var selectedHour = existing?.hourOfDay ?: 8
        var selectedMinute = existing?.minuteOfHour ?: 0
        var selectedIntervalMin = existing?.intervalMinutes ?: 60

        val dialog = Dialog(this).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setCanceledOnTouchOutside(true)
            window?.apply {
                setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                setGravity(Gravity.BOTTOM)
                setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
                setDimAmount(0.68f)
            }
        }

        val shell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(UiKit.SURFACE)
                val r = UiKit.dp(this@ScheduledTasksActivity, 24).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                setStroke(maxOf(1, UiKit.dp(this@ScheduledTasksActivity, 1)), UiKit.BORDER)
            }
            val hPad = UiKit.dp(this@ScheduledTasksActivity, 20)
            setPadding(hPad, UiKit.dp(this@ScheduledTasksActivity, 12), hPad, UiKit.dp(this@ScheduledTasksActivity, 22))
        }
        shell.addView(
            View(this).apply {
                background = UiKit.roundedBg(this@ScheduledTasksActivity, 0xff3b4252.toInt(), 999, 0)
            },
            LinearLayout.LayoutParams(UiKit.dp(this, 38), UiKit.dp(this, 4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = UiKit.dp(this@ScheduledTasksActivity, 12)
            },
        )
        shell.addView(
            TextView(this).apply {
                text = getString(if (existing != null) R.string.sched_edit_title else R.string.sched_new_btn)
                setTextColor(UiKit.TEXT)
                textSize = 18f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setPadding(0, 0, 0, UiKit.dp(this@ScheduledTasksActivity, 10))
            },
        )

        val container = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val errorBanner = UiKit.caption(this, "").apply {
            setTextColor(UiKit.AMBER)
            background = UiKit.roundedBg(this@ScheduledTasksActivity, 0x26f59e0b, 12, 0x55f59e0b)
            setPadding(UiKit.dp(this@ScheduledTasksActivity, 12), UiKit.dp(this@ScheduledTasksActivity, 8), UiKit.dp(this@ScheduledTasksActivity, 12), UiKit.dp(this@ScheduledTasksActivity, 8))
            visibility = View.GONE
        }
        container.addView(
            errorBanner,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                bottomMargin = UiKit.dp(this@ScheduledTasksActivity, 10)
            },
        )

        val titleField = UiKit.field(this, getString(R.string.sched_field_title)).apply {
            setText(existing?.title.orEmpty())
        }
        var promptFieldRef: EditText? = null
        val (promptComposer, promptField) = UiKit.voiceComposer(
            this,
            getString(R.string.sched_field_prompt),
            existing?.prompt.orEmpty(),
            getString(R.string.voice_dictate_cd),
        ) { promptFieldRef?.let { launchVoiceDictation(it) } }
        promptFieldRef = promptField
        container.addView(titleField)
        container.addView(promptComposer)

        lateinit var typeBtn: LinearLayout
        lateinit var timeBtn: LinearLayout
        lateinit var lockBtn: LinearLayout

        fun setRowText(row: LinearLayout, value: String) {
            row.findViewWithTag<TextView>("value")?.text = value
        }

        fun syncPickers() {
            setRowText(
                typeBtn,
                when (selectedType) {
                    ScheduleType.ONCE -> getString(R.string.sched_type_once)
                    ScheduleType.INTERVAL -> getString(R.string.sched_type_interval)
                    ScheduleType.DAILY -> getString(R.string.sched_type_daily)
                    ScheduleType.WEEKLY -> getString(R.string.sched_type_weekly)
                },
            )
            setRowText(
                timeBtn,
                if (selectedType == ScheduleType.INTERVAL) {
                    if (selectedIntervalMin == 60) getString(R.string.sched_every_1h)
                    else if (selectedIntervalMin % 60 == 0) "${selectedIntervalMin / 60}h"
                    else "${selectedIntervalMin}m"
                } else {
                    String.format(Locale.US, "%02d:%02d", selectedHour, selectedMinute)
                },
            )
            setRowText(
                lockBtn,
                when (selectedLock) {
                    LockPolicy.RUN_ON_UNLOCK -> getString(R.string.sched_lock_unlock)
                    LockPolicy.NOTIFY_ONLY -> getString(R.string.sched_lock_notify)
                    LockPolicy.SKIP_IF_LOCKED -> getString(R.string.sched_lock_skip)
                },
            )
        }

        typeBtn = UiKit.selectorRow(this, getString(R.string.sched_type_daily)) {
            val opts = listOf(
                DarkSheets.SheetOption("daily", getString(R.string.sched_type_daily), ""),
                DarkSheets.SheetOption("interval", getString(R.string.sched_type_interval), ""),
                DarkSheets.SheetOption("once", getString(R.string.sched_type_once), ""),
                DarkSheets.SheetOption("weekly", getString(R.string.sched_type_weekly), ""),
            )
            DarkSheets.showPickerSheet(this, getString(R.string.sched_pick_type), "", opts, selectedType.id, false) {
                selectedType = ScheduleType.fromId(it.id)
                syncPickers()
            }
        }

        timeBtn = UiKit.selectorRow(this, String.format(Locale.US, "%02d:%02d", selectedHour, selectedMinute)) {
            if (selectedType == ScheduleType.INTERVAL) {
                val opts = listOf(
                    DarkSheets.SheetOption("15", "15m", ""),
                    DarkSheets.SheetOption("30", "30m", ""),
                    DarkSheets.SheetOption("60", getString(R.string.sched_every_1h), ""),
                    DarkSheets.SheetOption("120", "2h", ""),
                    DarkSheets.SheetOption("180", "3h", ""),
                    DarkSheets.SheetOption("360", "6h", ""),
                )
                DarkSheets.showPickerSheet(this, getString(R.string.sched_pick_interval), "", opts, selectedIntervalMin.toString(), false) {
                    selectedIntervalMin = it.id.toIntOrNull() ?: 60
                    syncPickers()
                }
            } else {
                TimePickerDialog(this, { _, h, m ->
                    selectedHour = h
                    selectedMinute = m
                    syncPickers()
                }, selectedHour, selectedMinute, true).show()
            }
        }

        lockBtn = UiKit.selectorRow(this, getString(R.string.sched_lock_unlock)) {
            val opts = listOf(
                DarkSheets.SheetOption("run_on_unlock", getString(R.string.sched_lock_unlock), getString(R.string.sched_lock_unlock_sub)),
                DarkSheets.SheetOption("notify_only", getString(R.string.sched_lock_notify), getString(R.string.sched_lock_notify_sub)),
                DarkSheets.SheetOption("skip_if_locked", getString(R.string.sched_lock_skip), getString(R.string.sched_lock_skip_sub)),
            )
            DarkSheets.showPickerSheet(this, getString(R.string.sched_pick_lock), "", opts, selectedLock.id, false) {
                selectedLock = LockPolicy.fromId(it.id)
                syncPickers()
            }
        }

        container.addView(typeBtn)
        container.addView(timeBtn)
        container.addView(lockBtn)

        val wifiSwitch = Switch(this).apply {
            text = getString(R.string.sched_opt_wifi)
            setTextColor(UiKit.TEXT)
            isChecked = existing?.requireWifi ?: false
            setPadding(0, UiKit.dp(this@ScheduledTasksActivity, 8), 0, UiKit.dp(this@ScheduledTasksActivity, 4))
        }
        val chargingSwitch = Switch(this).apply {
            text = getString(R.string.sched_opt_charging)
            setTextColor(UiKit.TEXT)
            isChecked = existing?.requireCharging ?: false
            setPadding(0, UiKit.dp(this@ScheduledTasksActivity, 4), 0, UiKit.dp(this@ScheduledTasksActivity, 4))
        }
        val quietSwitch = Switch(this).apply {
            text = getString(R.string.sched_opt_quiet)
            setTextColor(UiKit.TEXT)
            isChecked = existing != null && existing.quietStartHour >= 0
            setPadding(0, UiKit.dp(this@ScheduledTasksActivity, 4), 0, UiKit.dp(this@ScheduledTasksActivity, 10))
        }
        container.addView(wifiSwitch)
        container.addView(chargingSwitch)
        container.addView(quietSwitch)
        syncPickers()

        val btnsRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val cancelBtn = UiKit.pillButton(this, getString(R.string.cancel), primary = false).apply {
            setOnClickListener { dialog.dismiss() }
        }
        val saveBtn = UiKit.pillButton(this, getString(R.string.save), primary = true).apply {
            setOnClickListener {
                val title = titleField.text?.toString().orEmpty().trim()
                val prompt = promptField.text?.toString().orEmpty().trim()
                // Validate inline WITHOUT closing the sheet so typed fields are never lost!
                if (title.isEmpty() || prompt.isEmpty()) {
                    errorBanner.text = getString(R.string.sched_required_fields)
                    errorBanner.visibility = View.VISIBLE
                    if (title.isEmpty()) titleField.requestFocus() else promptField.requestFocus()
                    return@setOnClickListener
                }
                val base = if (existing != null) {
                    existing.copy(
                        title = title,
                        prompt = prompt,
                        scheduleType = selectedType,
                        hourOfDay = selectedHour,
                        minuteOfHour = selectedMinute,
                        intervalMinutes = selectedIntervalMin,
                        lockPolicy = selectedLock,
                        requireWifi = wifiSwitch.isChecked,
                        requireCharging = chargingSwitch.isChecked,
                        quietStartHour = if (quietSwitch.isChecked) 23 else -1,
                        quietEndHour = if (quietSwitch.isChecked) 7 else -1,
                    )
                } else {
                    ScheduledTask(
                        title = title,
                        prompt = prompt,
                        scheduleType = selectedType,
                        hourOfDay = selectedHour,
                        minuteOfHour = selectedMinute,
                        intervalMinutes = selectedIntervalMin,
                        lockPolicy = selectedLock,
                        requireWifi = wifiSwitch.isChecked,
                        requireCharging = chargingSwitch.isChecked,
                        quietStartHour = if (quietSwitch.isChecked) 23 else -1,
                        quietEndHour = if (quietSwitch.isChecked) 7 else -1,
                    )
                }
                val next = ScheduleCalculator.computeNextTriggerMs(base, System.currentTimeMillis())
                val saved = base.copy(triggerAtMs = next)
                db.upsert(saved)
                if (saved.enabled) {
                    TaskScheduler.scheduleTask(this@ScheduledTasksActivity, saved)
                } else {
                    TaskScheduler.cancelTask(this@ScheduledTasksActivity, saved.id)
                }
                // Keep autonomous background readiness active even when app is closed.
                KeepAliveService.sync(this@ScheduledTasksActivity)
                Toast.makeText(
                    this@ScheduledTasksActivity,
                    getString(if (existing != null) R.string.sched_updated_toast else R.string.sched_created_toast, saved.title),
                    Toast.LENGTH_SHORT,
                ).show()
                dialog.dismiss()
                refreshUi()
            }
        }
        btnsRow.addView(cancelBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
            marginEnd = UiKit.dp(this@ScheduledTasksActivity, 8)
        })
        btnsRow.addView(saveBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        container.addView(btnsRow)

        val maxH = (resources.displayMetrics.heightPixels * 0.72f).toInt()
        val dialogScroll = object : ScrollView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST))
            }
        }.apply {
            isVerticalScrollBarEnabled = false
            addView(container, MATCH_PARENT, WRAP_CONTENT)
        }
        shell.addView(dialogScroll, MATCH_PARENT, WRAP_CONTENT)
        dialog.setContentView(shell, android.view.ViewGroup.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        dialog.show()
        dialog.window?.apply {
            setLayout(MATCH_PARENT, WRAP_CONTENT)
            setGravity(Gravity.BOTTOM)
        }
    }

    private fun openExactAlarmSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                startActivity(
                    Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM)
                        .setData(Uri.parse("package:$packageName")),
                )
            }
        }
    }

    private fun switchTab(showEvents: Boolean) {
        showingEventsTab = showEvents
        timeSection.visibility = if (showEvents) View.GONE else View.VISIBLE
        eventsSection.visibility = if (showEvents) View.VISIBLE else View.GONE
        if (showEvents) {
            tabTimeBtn.background = null
            tabTimeBtn.setTextColor(UiKit.MUTED)
            tabEventsBtn.background = UiKit.roundedBg(this, UiKit.SURFACE_ALT, 999, UiKit.BORDER)
            tabEventsBtn.setTextColor(UiKit.TEXT)
            refreshEventsUi()
        } else {
            tabEventsBtn.background = null
            tabEventsBtn.setTextColor(UiKit.MUTED)
            tabTimeBtn.background = UiKit.roundedBg(this, UiKit.SURFACE_ALT, 999, UiKit.BORDER)
            tabTimeBtn.setTextColor(UiKit.TEXT)
        }
    }

    private fun buildEventsSection(): LinearLayout {
        val section = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // Notification Access Banner (amber when disabled)
        notifBanner = UiKit.card(this).apply {
            background = UiKit.roundedBg(this@ScheduledTasksActivity, 0x1ff59e0b, 14, 0x55f59e0b)
            visibility = View.GONE
        }
        val bannerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val bannerText = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        bannerText.addView(
            UiKit.sectionTitle(this, getString(R.string.trig_notif_banner_title)).apply {
                setTextColor(UiKit.AMBER)
            },
        )
        bannerText.addView(UiKit.caption(this, getString(R.string.trig_notif_banner_sub)))
        bannerRow.addView(bannerText, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        val allowNotifBtn = UiKit.pillButton(
            this,
            getString(R.string.trig_notif_banner_btn),
            primary = false,
            fill = 0x33f59e0b,
            ink = UiKit.AMBER,
            strokeColor = 0x66f59e0b,
        ).apply {
            textSize = 12.5f
            minHeight = UiKit.dp(this@ScheduledTasksActivity, 36)
            setPadding(
                UiKit.dp(this@ScheduledTasksActivity, 14),
                UiKit.dp(this@ScheduledTasksActivity, 4),
                UiKit.dp(this@ScheduledTasksActivity, 14),
                UiKit.dp(this@ScheduledTasksActivity, 4),
            )
            setOnClickListener { HandsOffNotificationListener.openAccessSettings(this@ScheduledTasksActivity) }
        }
        bannerRow.addView(
            allowNotifBtn,
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                marginStart = UiKit.dp(this@ScheduledTasksActivity, 10)
            },
        )
        notifBanner.addView(bannerRow)
        section.addView(notifBanner)

        // Active status strip (green when enabled)
        notifActiveCard = UiKit.card(this).apply {
            background = UiKit.roundedBg(this@ScheduledTasksActivity, 0x1a22c55e, 14, 0x4422c55e)
            visibility = View.GONE
        }
        val activeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val activeText = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        activeText.addView(
            UiKit.sectionTitle(this, getString(R.string.trig_notif_active_title)).apply {
                setTextColor(UiKit.GREEN)
            },
        )
        activeText.addView(UiKit.caption(this, getString(R.string.trig_notif_active_sub)))
        activeRow.addView(activeText, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        activeRow.addView(
            UiKit.badge(this, getString(R.string.trig_notif_active_badge), 0x2622c55e, UiKit.GREEN),
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                marginStart = UiKit.dp(this@ScheduledTasksActivity, 10)
            },
        )
        notifActiveCard.addView(activeRow)
        section.addView(notifActiveCard)

        // 1-Tap Trigger Recipes
        section.addView(
            UiKit.sectionTitle(this, getString(R.string.trig_recipes_title)).apply {
                setPadding(0, UiKit.dp(this@ScheduledTasksActivity, 4), 0, UiKit.dp(this@ScheduledTasksActivity, 6))
            },
        )
        val recipeScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(0, 0, 0, UiKit.dp(this@ScheduledTasksActivity, 14))
        }
        val recipeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        triggerRecipes.forEach { recipe ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = UiKit.roundedBg(this@ScheduledTasksActivity, UiKit.SURFACE, 14, UiKit.BORDER)
                setPadding(
                    UiKit.dp(this@ScheduledTasksActivity, 14),
                    UiKit.dp(this@ScheduledTasksActivity, 12),
                    UiKit.dp(this@ScheduledTasksActivity, 14),
                    UiKit.dp(this@ScheduledTasksActivity, 12),
                )
                setOnClickListener { addTriggerRecipe(recipe) }
            }
            card.addView(
                TextView(this).apply {
                    text = getString(recipe.titleRes)
                    setTextColor(UiKit.TEXT)
                    textSize = 14f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                },
            )
            card.addView(
                TextView(this).apply {
                    text = getString(recipe.badgeRes)
                    setTextColor(UiKit.CYAN)
                    textSize = 12f
                    setPadding(0, UiKit.dp(this@ScheduledTasksActivity, 4), 0, 0)
                },
            )
            recipeRow.addView(
                card,
                LinearLayout.LayoutParams(UiKit.dp(this@ScheduledTasksActivity, 180), WRAP_CONTENT).apply {
                    marginEnd = UiKit.dp(this@ScheduledTasksActivity, 10)
                },
            )
        }
        recipeScroll.addView(recipeRow)
        section.addView(recipeScroll)

        section.addView(
            UiKit.sectionTitle(this, getString(R.string.trig_your_title)).apply {
                setPadding(0, UiKit.dp(this@ScheduledTasksActivity, 2), 0, UiKit.dp(this@ScheduledTasksActivity, 8))
            },
        )
        triggersContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        section.addView(triggersContainer, MATCH_PARENT, WRAP_CONTENT)

        triggersEmptyState = UiKit.caption(this, getString(R.string.trig_empty)).apply {
            gravity = Gravity.CENTER
            textSize = 14f
            setPadding(
                UiKit.dp(this@ScheduledTasksActivity, 20),
                UiKit.dp(this@ScheduledTasksActivity, 28),
                UiKit.dp(this@ScheduledTasksActivity, 20),
                UiKit.dp(this@ScheduledTasksActivity, 28),
            )
            background = UiKit.roundedBg(this@ScheduledTasksActivity, UiKit.SURFACE, 16, UiKit.BORDER)
        }
        section.addView(triggersEmptyState, MATCH_PARENT, WRAP_CONTENT)
        return section
    }

    private fun refreshEventsUi() {
        val notifOn = HandsOffNotificationListener.isEnabled(this)
        notifBanner.visibility = if (notifOn) View.GONE else View.VISIBLE
        notifActiveCard.visibility = if (notifOn) View.VISIBLE else View.GONE
        val triggers = triggerDb.listAll()
        triggersContainer.removeAllViews()
        triggersEmptyState.visibility = if (triggers.isEmpty()) View.VISIBLE else View.GONE
        triggers.forEach { trig ->
            triggersContainer.addView(buildTriggerCard(trig))
        }
    }

    private fun triggerTypeLabel(type: TriggerType): String = getString(
        when (type) {
            TriggerType.BLUETOOTH_CONNECTED -> R.string.trig_type_bt
            TriggerType.WIFI_CONNECTED -> R.string.trig_type_wifi
            TriggerType.POWER_CONNECTED -> R.string.trig_type_power_on
            TriggerType.POWER_DISCONNECTED -> R.string.trig_type_power_off
            TriggerType.NOTIFICATION_MATCH -> R.string.trig_type_notif
        },
    )

    private fun buildTriggerCard(trigger: EventTrigger): View {
        val card = UiKit.card(this)
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(
            TextView(this).apply {
                text = trigger.name
                setTextColor(if (trigger.enabled) UiKit.TEXT else UiKit.MUTED)
                textSize = 15.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            },
        )
        val meta = buildString {
            append(triggerTypeLabel(trigger.type))
            if (trigger.matchValue.isNotBlank()) append(" · \"${trigger.matchValue}\"")
            if (trigger.fireCount > 0) append(" · ${trigger.fireCount}x")
        }
        titleCol.addView(
            UiKit.caption(this, meta).apply {
                setTextColor(if (trigger.enabled) UiKit.CYAN else UiKit.MUTED)
                setPadding(0, UiKit.dp(this@ScheduledTasksActivity, 3), 0, 0)
            },
        )
        topRow.addView(titleCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        val toggle = Switch(this).apply {
            isChecked = trigger.enabled
            thumbTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(UiKit.CYAN, 0xff6b7280.toInt()),
            )
            trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(0x4422d3ee, 0x336b7280),
            )
            setOnCheckedChangeListener { _, checked ->
                triggerDb.setEnabled(trigger.id, checked)
                KeepAliveService.sync(this@ScheduledTasksActivity)
                refreshEventsUi()
            }
        }
        topRow.addView(toggle)
        card.addView(topRow)

        val actionSummary = when (trigger.actionKind) {
            TriggerActionKind.ROUTINE -> {
                val rName = routineDb.listAll().firstOrNull { it.id == trigger.routineId }?.name ?: trigger.routineId
                "⚡ $rName"
            }
            TriggerActionKind.AI_PROMPT -> trigger.prompt
        }
        card.addView(
            UiKit.caption(this, actionSummary).apply {
                maxLines = 2
                setPadding(0, UiKit.dp(this@ScheduledTasksActivity, 8), 0, UiKit.dp(this@ScheduledTasksActivity, 10))
            },
        )

        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val testBtn = UiKit.pillButton(
            this,
            getString(R.string.trig_test_btn),
            primary = false,
            fill = 0x1a22d3ee,
            ink = UiKit.CYAN,
            strokeColor = 0x4422d3ee,
        ).apply {
            textSize = 12.5f
            minHeight = UiKit.dp(this@ScheduledTasksActivity, 36)
            setPadding(UiKit.dp(this@ScheduledTasksActivity, 14), 0, UiKit.dp(this@ScheduledTasksActivity, 14), 0)
            setOnClickListener {
                EventTriggerEngine.testTrigger(this@ScheduledTasksActivity, trigger)
                Toast.makeText(this@ScheduledTasksActivity, getString(R.string.trig_test_toast, trigger.name), Toast.LENGTH_SHORT).show()
            }
        }
        val editBtn = UiKit.pillButton(this, getString(R.string.sched_edit_btn), primary = false).apply {
            textSize = 12.5f
            minHeight = UiKit.dp(this@ScheduledTasksActivity, 36)
            setPadding(UiKit.dp(this@ScheduledTasksActivity, 14), 0, UiKit.dp(this@ScheduledTasksActivity, 14), 0)
            setOnClickListener { showCreateTriggerDialog(trigger) }
        }
        val delBtn = UiKit.pillButton(
            this,
            getString(R.string.sched_delete_btn),
            primary = false,
            fill = 0x1aef4444,
            ink = UiKit.DANGER,
            strokeColor = 0x44ef4444,
        ).apply {
            textSize = 12.5f
            minHeight = UiKit.dp(this@ScheduledTasksActivity, 36)
            setPadding(UiKit.dp(this@ScheduledTasksActivity, 14), 0, UiKit.dp(this@ScheduledTasksActivity, 14), 0)
            setOnClickListener {
                triggerDb.delete(trigger.id)
                KeepAliveService.sync(this@ScheduledTasksActivity)
                Toast.makeText(this@ScheduledTasksActivity, getString(R.string.trig_deleted_toast, trigger.name), Toast.LENGTH_SHORT).show()
                refreshEventsUi()
            }
        }
        btnRow.addView(testBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            marginEnd = UiKit.dp(this@ScheduledTasksActivity, 8)
        })
        btnRow.addView(editBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            marginEnd = UiKit.dp(this@ScheduledTasksActivity, 8)
        })
        btnRow.addView(delBtn)
        card.addView(btnRow)
        return card
    }

    private fun addTriggerRecipe(recipe: TriggerRecipe) {
        val saved = EventTrigger(
            name = getString(recipe.titleRes),
            type = recipe.type,
            matchValue = recipe.matchValue,
            actionKind = TriggerActionKind.AI_PROMPT,
            prompt = recipe.prompt,
        )
        triggerDb.upsert(saved)
        KeepAliveService.sync(this)
        Toast.makeText(this, getString(R.string.trig_saved_toast, saved.name), Toast.LENGTH_SHORT).show()
        refreshEventsUi()
    }

    private fun showCreateTriggerDialog(existing: EventTrigger? = null) {
        var selectedType = existing?.type ?: TriggerType.BLUETOOTH_CONNECTED
        var selectedAction = existing?.actionKind ?: TriggerActionKind.AI_PROMPT
        val routines = routineDb.listAll()
        var selectedRoutineId = existing?.routineId?.ifBlank { routines.firstOrNull()?.id.orEmpty() }
            ?: routines.firstOrNull()?.id.orEmpty()

        val dialog = Dialog(this).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setCanceledOnTouchOutside(true)
            window?.apply {
                setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                setGravity(Gravity.BOTTOM)
                setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
                setDimAmount(0.68f)
            }
        }

        val shell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(UiKit.SURFACE)
                val r = UiKit.dp(this@ScheduledTasksActivity, 24).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                setStroke(maxOf(1, UiKit.dp(this@ScheduledTasksActivity, 1)), UiKit.BORDER)
            }
            val hPad = UiKit.dp(this@ScheduledTasksActivity, 20)
            setPadding(hPad, UiKit.dp(this@ScheduledTasksActivity, 12), hPad, UiKit.dp(this@ScheduledTasksActivity, 22))
        }
        shell.addView(
            View(this).apply {
                background = UiKit.roundedBg(this@ScheduledTasksActivity, 0xff3b4252.toInt(), 999, 0)
            },
            LinearLayout.LayoutParams(UiKit.dp(this, 38), UiKit.dp(this, 4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = UiKit.dp(this@ScheduledTasksActivity, 12)
            },
        )
        shell.addView(
            TextView(this).apply {
                text = getString(if (existing != null) R.string.trig_edit_title else R.string.trig_new_title)
                setTextColor(UiKit.TEXT)
                textSize = 18f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setPadding(0, 0, 0, UiKit.dp(this@ScheduledTasksActivity, 10))
            },
        )

        val container = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val errorBanner = UiKit.caption(this, "").apply {
            setTextColor(UiKit.AMBER)
            background = UiKit.roundedBg(this@ScheduledTasksActivity, 0x26f59e0b, 12, 0x55f59e0b)
            setPadding(UiKit.dp(this@ScheduledTasksActivity, 12), UiKit.dp(this@ScheduledTasksActivity, 8), UiKit.dp(this@ScheduledTasksActivity, 12), UiKit.dp(this@ScheduledTasksActivity, 8))
            visibility = View.GONE
        }
        container.addView(
            errorBanner,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                bottomMargin = UiKit.dp(this@ScheduledTasksActivity, 10)
            },
        )

        val nameField = UiKit.field(this, getString(R.string.trig_field_name)).apply {
            setText(existing?.name.orEmpty())
        }
        val matchField = UiKit.field(this, getString(R.string.trig_field_match)).apply {
            setText(existing?.matchValue.orEmpty())
        }
        var promptFieldRef: EditText? = null
        val (promptComposer, promptField) = UiKit.voiceComposer(
            this,
            getString(R.string.trig_field_prompt),
            existing?.prompt.orEmpty(),
            getString(R.string.voice_dictate_cd),
        ) { promptFieldRef?.let { launchVoiceDictation(it) } }
        promptFieldRef = promptField

        lateinit var typeRow: LinearLayout
        lateinit var actionRow: LinearLayout
        lateinit var routineRow: LinearLayout

        fun setRowText(row: LinearLayout, value: String) {
            row.findViewWithTag<TextView>("value")?.text = value
        }

        fun syncFields() {
            setRowText(typeRow, triggerTypeLabel(selectedType))
            val showMatch = selectedType != TriggerType.POWER_CONNECTED && selectedType != TriggerType.POWER_DISCONNECTED
            matchField.visibility = if (showMatch) View.VISIBLE else View.GONE
            setRowText(
                actionRow,
                getString(if (selectedAction == TriggerActionKind.ROUTINE) R.string.trig_action_routine else R.string.trig_action_ai),
            )
            if (selectedAction == TriggerActionKind.ROUTINE) {
                routineRow.visibility = View.VISIBLE
                promptComposer.visibility = View.GONE
                val rName = routines.firstOrNull { it.id == selectedRoutineId }?.name
                    ?: getString(R.string.trig_pick_routine)
                setRowText(routineRow, rName)
            } else {
                routineRow.visibility = View.GONE
                promptComposer.visibility = View.VISIBLE
            }
        }

        typeRow = UiKit.selectorRow(this, triggerTypeLabel(selectedType)) {
            val opts = TriggerType.entries.map { t ->
                DarkSheets.SheetOption(id = t.id, title = triggerTypeLabel(t))
            }
            DarkSheets.showPickerSheet(
                this,
                title = getString(R.string.trig_new_title),
                options = opts,
                selectedId = selectedType.id,
                searchable = false,
            ) { picked ->
                selectedType = TriggerType.fromId(picked.id)
                syncFields()
            }
        }
        actionRow = UiKit.selectorRow(this, "") {
            val opts = listOf(
                DarkSheets.SheetOption(id = TriggerActionKind.AI_PROMPT.id, title = getString(R.string.trig_action_ai)),
                DarkSheets.SheetOption(id = TriggerActionKind.ROUTINE.id, title = getString(R.string.trig_action_routine)),
            )
            DarkSheets.showPickerSheet(
                this,
                title = getString(R.string.trig_new_title),
                options = opts,
                selectedId = selectedAction.id,
                searchable = false,
            ) { picked ->
                selectedAction = TriggerActionKind.fromId(picked.id)
                syncFields()
            }
        }
        routineRow = UiKit.selectorRow(this, "") {
            if (routines.isEmpty()) {
                errorBanner.text = getString(R.string.trig_no_routines)
                errorBanner.visibility = View.VISIBLE
                return@selectorRow
            }
            val opts = routines.map { r ->
                DarkSheets.SheetOption(id = r.id, title = r.name, subtitle = "${r.steps.size} steps")
            }
            DarkSheets.showPickerSheet(
                this,
                title = getString(R.string.trig_pick_routine),
                options = opts,
                selectedId = selectedRoutineId,
            ) { picked ->
                selectedRoutineId = picked.id
                syncFields()
            }
        }

        container.addView(nameField)
        container.addView(typeRow)
        container.addView(matchField)
        container.addView(actionRow)
        container.addView(routineRow)
        container.addView(promptComposer)
        syncFields()

        val btnsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, UiKit.dp(this@ScheduledTasksActivity, 10), 0, 0)
        }
        val cancelBtn = UiKit.pillButton(this, getString(R.string.cancel), primary = false).apply {
            setOnClickListener { dialog.dismiss() }
        }
        val saveBtn = UiKit.pillButton(this, getString(R.string.save), primary = true).apply {
            setOnClickListener {
                val name = nameField.text?.toString().orEmpty().trim()
                val prompt = promptField.text?.toString().orEmpty().trim()
                val match = if (matchField.visibility == View.VISIBLE) matchField.text?.toString().orEmpty().trim() else ""
                if (name.isEmpty()) {
                    errorBanner.text = getString(R.string.trig_field_name)
                    errorBanner.visibility = View.VISIBLE
                    return@setOnClickListener
                }
                if (selectedAction == TriggerActionKind.ROUTINE && selectedRoutineId.isBlank()) {
                    errorBanner.text = getString(R.string.trig_no_routines)
                    errorBanner.visibility = View.VISIBLE
                    return@setOnClickListener
                }
                if (selectedAction == TriggerActionKind.AI_PROMPT && prompt.isEmpty()) {
                    errorBanner.text = getString(R.string.trig_field_prompt)
                    errorBanner.visibility = View.VISIBLE
                    return@setOnClickListener
                }
                val saved = if (existing != null) {
                    existing.copy(
                        name = name,
                        type = selectedType,
                        matchValue = match,
                        actionKind = selectedAction,
                        routineId = if (selectedAction == TriggerActionKind.ROUTINE) selectedRoutineId else "",
                        prompt = if (selectedAction == TriggerActionKind.AI_PROMPT) prompt else "",
                    )
                } else {
                    EventTrigger(
                        name = name,
                        type = selectedType,
                        matchValue = match,
                        actionKind = selectedAction,
                        routineId = if (selectedAction == TriggerActionKind.ROUTINE) selectedRoutineId else "",
                        prompt = if (selectedAction == TriggerActionKind.AI_PROMPT) prompt else "",
                    )
                }
                triggerDb.upsert(saved)
                KeepAliveService.sync(this@ScheduledTasksActivity)
                Toast.makeText(this@ScheduledTasksActivity, getString(R.string.trig_saved_toast, saved.name), Toast.LENGTH_SHORT).show()
                dialog.dismiss()
                refreshEventsUi()
            }
        }
        btnsRow.addView(cancelBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
            marginEnd = UiKit.dp(this@ScheduledTasksActivity, 8)
        })
        btnsRow.addView(saveBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        container.addView(btnsRow)

        val maxH = (resources.displayMetrics.heightPixels * 0.72f).toInt()
        val dialogScroll = object : ScrollView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST))
            }
        }.apply {
            isVerticalScrollBarEnabled = false
            addView(container, MATCH_PARENT, WRAP_CONTENT)
        }
        shell.addView(dialogScroll, MATCH_PARENT, WRAP_CONTENT)
        dialog.setContentView(shell, android.view.ViewGroup.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        dialog.show()
        dialog.window?.apply {
            setLayout(MATCH_PARENT, WRAP_CONTENT)
            setGravity(Gravity.BOTTOM)
        }
    }
}
