// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.ui

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognizerIntent
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.balarakesh.handsoff.R
import com.balarakesh.handsoff.routines.RoutineDatabase
import com.balarakesh.handsoff.routines.RoutineExecutor
import com.balarakesh.handsoff.routines.RoutinePlanGenerator
import com.balarakesh.handsoff.routines.RoutineRecorder
import com.balarakesh.handsoff.routines.RoutineShareCodec
import com.balarakesh.handsoff.routines.RoutineStep
import com.balarakesh.handsoff.routines.RoutineStepType
import com.balarakesh.handsoff.routines.SavedRoutine
import com.balarakesh.handsoff.service.ControlAccessibilityService
import android.widget.ProgressBar
import android.content.res.ColorStateList
import com.balarakesh.handsoff.scheduler.LockPolicy
import com.balarakesh.handsoff.scheduler.ScheduleCalculator
import com.balarakesh.handsoff.scheduler.ScheduleType
import com.balarakesh.handsoff.scheduler.ScheduledTask
import com.balarakesh.handsoff.scheduler.ScheduledTaskDatabase
import com.balarakesh.handsoff.scheduler.TaskScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Pure OLED screen for creating, running, and scheduling 0-token offline Saved Routines.
 */
class RoutinesActivity : ComponentActivity() {
    companion object {
        const val EXTRA_RECORDED_STEPS_JSON = "recorded_steps_json"
        const val EXTRA_IMPORT_RECIPE = "extra_import_recipe"
    }

    private lateinit var db: RoutineDatabase
    private lateinit var listContainer: LinearLayout
    private lateinit var emptyView: TextView
    private var pendingTestDraft: SavedRoutine? = null
    private var activeSpeechField: EditText? = null
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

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

    private val starters by lazy {
        listOf(
            SavedRoutine(
                name = getString(R.string.routines_starter_work),
                emoji = "💼",
                triggerPhrases = listOf("work mode", "وضع الشغل"),
                steps = listOf(
                    RoutineStep(RoutineStepType.OPEN_SETTINGS, "wifi", delayMs = 350L),
                    RoutineStep(RoutineStepType.OPEN_APP, "WhatsApp", delayMs = 150L),
                ),
            ),
            SavedRoutine(
                name = getString(R.string.routines_starter_sleep),
                emoji = "🌙",
                triggerPhrases = listOf("sleep mode", "وضع النوم"),
                steps = listOf(
                    RoutineStep(RoutineStepType.DEVICE_SHORTCUT, "media_control", "mute", delayMs = 250L),
                    RoutineStep(RoutineStepType.OPEN_SETTINGS, "sound", delayMs = 150L),
                ),
            ),
            SavedRoutine(
                name = getString(R.string.routines_starter_drive),
                emoji = "🚗",
                triggerPhrases = listOf("drive mode", "وضع القيادة"),
                steps = listOf(
                    RoutineStep(RoutineStepType.DEVICE_SHORTCUT, "media_control", "volume_up", delayMs = 200L),
                    RoutineStep(RoutineStepType.OPEN_APP, "Maps", delayMs = 150L),
                ),
            ),
            SavedRoutine(
                name = getString(R.string.routines_starter_morning),
                emoji = "☀️",
                triggerPhrases = listOf("morning brief", "ملخص الصباح"),
                steps = listOf(
                    RoutineStep(RoutineStepType.WEB_SEARCH, "today weather forecast", delayMs = 300L),
                    RoutineStep(RoutineStepType.OPEN_APP, "YouTube", delayMs = 150L),
                ),
            ),
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        db = RoutineDatabase(this)

        val scroll = ScrollView(this).apply {
            setBackgroundColor(UiKit.BG)
            isFillViewport = true
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(content, MATCH_PARENT, WRAP_CONTENT)
        UiKit.applySystemBarPadding(scroll, content, horizDp = 20, topExtraDp = 12, bottomExtraDp = 28)

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, UiKit.dp(this@RoutinesActivity, 14))
        }
        header.addView(UiKit.backButton(this) { finish() })
        header.addView(
            UiKit.pageTitle(this, getString(R.string.routines_title)).apply {
                textSize = 21f
                setPadding(
                    UiKit.dp(this@RoutinesActivity, 12),
                    0,
                    UiKit.dp(this@RoutinesActivity, 8),
                    0,
                )
            },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f),
        )
        val importBtn = UiKit.pillButton(
            this,
            getString(R.string.routines_import_btn),
            primary = false,
            fill = 0x1a22d3ee,
            ink = UiKit.CYAN,
            strokeColor = 0x4422d3ee,
        ).apply {
            textSize = 12.5f
            minHeight = UiKit.dp(this@RoutinesActivity, 40)
            setPadding(UiKit.dp(this@RoutinesActivity, 12), UiKit.dp(this@RoutinesActivity, 6), UiKit.dp(this@RoutinesActivity, 12), UiKit.dp(this@RoutinesActivity, 6))
            setOnClickListener { showImportRecipeDialog() }
        }
        header.addView(
            importBtn,
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                marginEnd = UiKit.dp(this@RoutinesActivity, 6)
            },
        )
        val addBtn = UiKit.pillButton(this, getString(R.string.sched_new_btn), primary = true).apply {
            textSize = 13.5f
            minHeight = UiKit.dp(this@RoutinesActivity, 40)
            setPadding(
                UiKit.dp(this@RoutinesActivity, 16),
                UiKit.dp(this@RoutinesActivity, 6),
                UiKit.dp(this@RoutinesActivity, 16),
                UiKit.dp(this@RoutinesActivity, 6),
            )
            setOnClickListener { showAiRoutineBuilderDialog() }
        }
        header.addView(addBtn)
        content.addView(header)

        content.addView(
            UiKit.caption(this, getString(R.string.routines_subtitle)).apply {
                setPadding(0, 0, 0, UiKit.dp(this@RoutinesActivity, 12))
            },
        )

        // Show-Me-Once Record by Demonstration Card
        val recCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(0x1f22d3ee)
                cornerRadius = UiKit.dp(this@RoutinesActivity, 16).toFloat()
                setStroke(maxOf(1, UiKit.dp(this@RoutinesActivity, 1)), 0x6622d3ee)
            }
            setPadding(
                UiKit.dp(this@RoutinesActivity, 16),
                UiKit.dp(this@RoutinesActivity, 14),
                UiKit.dp(this@RoutinesActivity, 14),
                UiKit.dp(this@RoutinesActivity, 14),
            )
            setOnClickListener { startHandRecording() }
        }
        val recTextCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        recTextCol.addView(
            TextView(this).apply {
                text = getString(R.string.recorder_card_title)
                setTextColor(UiKit.TEXT)
                textSize = 15f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            },
        )
        recTextCol.addView(
            UiKit.caption(this, getString(R.string.recorder_card_sub)).apply {
                textSize = 12.5f
                setPadding(0, UiKit.dp(this@RoutinesActivity, 2), UiKit.dp(this@RoutinesActivity, 8), 0)
            },
        )
        recCard.addView(recTextCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        recCard.addView(UiKit.badge(this, getString(R.string.recorder_card_badge), 0x33ef4444, 0xfff87171.toInt()))
        content.addView(
            recCard,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                bottomMargin = UiKit.dp(this@RoutinesActivity, 16)
            },
        )

        content.addView(
            UiKit.sectionTitle(this, getString(R.string.routines_starters_title)).apply {
                setPadding(0, 0, 0, UiKit.dp(this@RoutinesActivity, 6))
            },
        )
        val starterScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(0, 0, 0, UiKit.dp(this@RoutinesActivity, 14))
        }
        val starterRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        starters.forEach { starter ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = UiKit.roundedBg(this@RoutinesActivity, UiKit.SURFACE, 14, UiKit.BORDER)
                setPadding(
                    UiKit.dp(this@RoutinesActivity, 14),
                    UiKit.dp(this@RoutinesActivity, 12),
                    UiKit.dp(this@RoutinesActivity, 14),
                    UiKit.dp(this@RoutinesActivity, 12),
                )
                setOnClickListener {
                    db.upsert(starter.copy(id = java.util.UUID.randomUUID().toString(), createdAt = System.currentTimeMillis()))
                    Toast.makeText(this@RoutinesActivity, getString(R.string.routines_saved_toast, starter.name), Toast.LENGTH_SHORT).show()
                    refreshList()
                }
            }
            card.addView(
                TextView(this).apply {
                    text = "${starter.emoji} ${starter.name}"
                    setTextColor(UiKit.TEXT)
                    textSize = 14f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                },
            )
            card.addView(
                TextView(this).apply {
                    text = getString(R.string.routines_steps_badge, starter.steps.size)
                    setTextColor(UiKit.CYAN)
                    textSize = 12f
                    setPadding(0, UiKit.dp(this@RoutinesActivity, 4), 0, 0)
                },
            )
            starterRow.addView(
                card,
                LinearLayout.LayoutParams(UiKit.dp(this@RoutinesActivity, 170), WRAP_CONTENT).apply {
                    marginEnd = UiKit.dp(this@RoutinesActivity, 10)
                },
            )
        }
        starterScroll.addView(starterRow)
        content.addView(starterScroll)

        content.addView(
            UiKit.sectionTitle(this, getString(R.string.routines_list_title)).apply {
                setPadding(0, 0, 0, UiKit.dp(this@RoutinesActivity, 8))
            },
        )
        listContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(listContainer, MATCH_PARENT, WRAP_CONTENT)

        emptyView = UiKit.caption(this, getString(R.string.routines_empty)).apply {
            gravity = Gravity.CENTER
            textSize = 14f
            background = UiKit.roundedBg(this@RoutinesActivity, UiKit.SURFACE, 16, UiKit.BORDER)
            setPadding(
                UiKit.dp(this@RoutinesActivity, 20),
                UiKit.dp(this@RoutinesActivity, 26),
                UiKit.dp(this@RoutinesActivity, 20),
                UiKit.dp(this@RoutinesActivity, 26),
            )
        }
        content.addView(emptyView, MATCH_PARENT, WRAP_CONTENT)

        setContentView(scroll)
        handleRecordedIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleRecordedIntent(intent)
    }

    private fun handleRecordedIntent(inIntent: Intent?) {
        val raw = inIntent?.getStringExtra(EXTRA_RECORDED_STEPS_JSON) ?: return
        inIntent.removeExtra(EXTRA_RECORDED_STEPS_JSON)
        val steps = RoutineStep.listFromJson(raw)
        if (steps.isEmpty()) {
            Toast.makeText(this, getString(R.string.recorder_empty_toast), Toast.LENGTH_SHORT).show()
            return
        }
        showReviewRecordedDialog(steps)
    }

    private fun startHandRecording() {
        val service = ControlAccessibilityService.instance
        if (service == null) {
            Toast.makeText(this, getString(R.string.recorder_needs_controls), Toast.LENGTH_LONG).show()
            runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            return
        }
        RoutineRecorder.start(service)
        Toast.makeText(this, getString(R.string.recorder_started_toast), Toast.LENGTH_SHORT).show()
        moveTaskToBack(true)
    }

    private fun showReviewRecordedDialog(initialSteps: List<RoutineStep>) {
        val working = initialSteps.toMutableList()
        val isAr = isArabicLocale()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiKit.SURFACE)
            setPadding(
                UiKit.dp(this@RoutinesActivity, 20),
                UiKit.dp(this@RoutinesActivity, 16),
                UiKit.dp(this@RoutinesActivity, 20),
                UiKit.dp(this@RoutinesActivity, 8),
            )
        }
        val nameField = UiKit.field(this, getString(R.string.routines_field_name))
        val triggerField = UiKit.field(this, getString(R.string.routines_field_trigger))
        val stepsWrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        fun renderSteps() {
            stepsWrap.removeAllViews()
            working.forEachIndexed { idx, step ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = UiKit.roundedBg(this@RoutinesActivity, UiKit.SURFACE_ALT, 12, UiKit.BORDER)
                    setPadding(
                        UiKit.dp(this@RoutinesActivity, 12),
                        UiKit.dp(this@RoutinesActivity, 8),
                        UiKit.dp(this@RoutinesActivity, 8),
                        UiKit.dp(this@RoutinesActivity, 8),
                    )
                }
                row.addView(
                    TextView(this).apply {
                        text = "${idx + 1}. ${step.describe(isAr)}"
                        setTextColor(UiKit.TEXT)
                        textSize = 13f
                    },
                    LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f),
                )
                row.addView(
                    TextView(this).apply {
                        text = "×"
                        setTextColor(UiKit.DANGER)
                        textSize = 17f
                        gravity = Gravity.CENTER
                        setPadding(UiKit.dp(this@RoutinesActivity, 8), 0, UiKit.dp(this@RoutinesActivity, 8), 0)
                        setOnClickListener {
                            working.removeAt(idx)
                            renderSteps()
                        }
                    },
                )
                stepsWrap.addView(
                    row,
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                        bottomMargin = UiKit.dp(this@RoutinesActivity, 6)
                    },
                )
            }
        }
        renderSteps()

        container.addView(nameField)
        container.addView(triggerField)
        container.addView(
            UiKit.caption(this, getString(R.string.recorder_review_sub)).apply {
                setPadding(0, UiKit.dp(this@RoutinesActivity, 8), 0, UiKit.dp(this@RoutinesActivity, 6))
            },
        )
        container.addView(stepsWrap)

        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(getString(R.string.recorder_review_title, working.size))
            .setView(ScrollView(this).apply { addView(container) })
            .setNegativeButton(getString(R.string.cancel), null)
            .setPositiveButton(getString(R.string.save)) { _, _ ->
                if (working.isEmpty()) {
                    Toast.makeText(this, getString(R.string.recorder_empty_toast), Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val defaultName = if (isAr) "روتين مسجّل" else "Recorded Routine"
                val name = nameField.text?.toString().orEmpty().trim().ifEmpty { defaultName }
                val trigger = triggerField.text?.toString().orEmpty().trim()
                db.upsert(
                    SavedRoutine(
                        name = name,
                        emoji = "🎯",
                        triggerPhrases = if (trigger.isNotEmpty()) listOf(trigger) else emptyList(),
                        steps = working.toList(),
                    ),
                )
                Toast.makeText(this, getString(R.string.routines_saved_toast, name), Toast.LENGTH_SHORT).show()
                refreshList()
            }
            .show()
    }

    override fun onResume() {
        super.onResume()
        refreshList()
        val draft = pendingTestDraft
        if (draft != null) {
            pendingTestDraft = null
            showAiRoutineBuilderDialog(initialDraft = draft)
        }
        val importPayload = intent?.getStringExtra(EXTRA_IMPORT_RECIPE)?.trim().orEmpty()
        if (importPayload.isNotEmpty()) {
            intent.removeExtra(EXTRA_IMPORT_RECIPE)
            showImportRecipeDialog(prefill = importPayload)
        }
    }

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
    }

    private fun isArabicLocale(): Boolean =
        resources.configuration.locales[0]?.language == "ar"

    private fun refreshList() {
        val items = db.listAll()
        listContainer.removeAllViews()
        emptyView.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        val isAr = isArabicLocale()
        items.forEach { routine -> listContainer.addView(buildRoutineCard(routine, isAr)) }
    }

    private fun buildRoutineCard(routine: SavedRoutine, isAr: Boolean): View {
        val card = UiKit.card(this)
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        top.addView(
            TextView(this).apply {
                text = "${routine.emoji} ${routine.name}"
                setTextColor(UiKit.TEXT)
                textSize = 16f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f),
        )
        top.addView(UiKit.badge(this, getString(R.string.routines_zero_token_badge), 0x2622c55e, UiKit.GREEN))
        card.addView(top)

        val stepsLine = routine.steps.joinToString("  →  ") { it.describe(isAr) }
        card.addView(
            UiKit.caption(this, stepsLine).apply {
                setPadding(0, UiKit.dp(this@RoutinesActivity, 6), 0, UiKit.dp(this@RoutinesActivity, 4))
            },
        )
        if (routine.triggerPhrases.isNotEmpty() || routine.runCount > 0) {
            val meta = buildString {
                if (routine.triggerPhrases.isNotEmpty()) {
                    append(if (isAr) "الكلمة: " else "Say: ")
                    append(routine.triggerPhrases.joinToString(" · "))
                }
                if (routine.runCount > 0) {
                    if (isNotEmpty()) append(" · ")
                    append(if (isAr) "شُغّل ${routine.runCount}×" else "Run ${routine.runCount}×")
                }
            }
            card.addView(
                TextView(this).apply {
                    text = meta
                    setTextColor(UiKit.CYAN)
                    textSize = 12f
                    setPadding(0, 0, 0, UiKit.dp(this@RoutinesActivity, 10))
                },
            )
        }

        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val runBtn = UiKit.pillButton(
            this,
            getString(R.string.routines_run_btn),
            primary = false,
            fill = 0x2622c55e,
            ink = UiKit.GREEN,
            strokeColor = 0x4422c55e,
        ).apply {
            textSize = 12.5f
            minHeight = UiKit.dp(this@RoutinesActivity, 36)
            setOnClickListener { runRoutine(routine) }
        }
        actions.addView(
            runBtn,
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                marginEnd = UiKit.dp(this@RoutinesActivity, 6)
            },
        )
        val schedBtn = UiKit.pillButton(
            this,
            getString(R.string.routines_schedule_btn),
            primary = false,
            fill = 0x2622d3ee,
            ink = UiKit.CYAN,
            strokeColor = 0x4422d3ee,
        ).apply {
            textSize = 12.5f
            minHeight = UiKit.dp(this@RoutinesActivity, 36)
            setOnClickListener { scheduleRoutineDaily(routine) }
        }
        actions.addView(
            schedBtn,
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                marginEnd = UiKit.dp(this@RoutinesActivity, 6)
            },
        )
        val shareBtn = UiKit.pillButton(
            this,
            getString(R.string.routines_share_btn),
            primary = false,
            fill = 0x1aa78bfa,
            ink = 0xffc4b5fd.toInt(),
            strokeColor = 0x44a78bfa,
        ).apply {
            textSize = 12.5f
            minHeight = UiKit.dp(this@RoutinesActivity, 36)
            setPadding(UiKit.dp(this@RoutinesActivity, 12), 0, UiKit.dp(this@RoutinesActivity, 12), 0)
            setOnClickListener { shareRoutine(routine) }
        }
        actions.addView(
            shareBtn,
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                marginEnd = UiKit.dp(this@RoutinesActivity, 6)
            },
        )
        val delBtn = UiKit.pillButton(
            this,
            getString(R.string.sched_delete_btn),
            primary = false,
            fill = UiKit.SURFACE_ALT,
            ink = UiKit.DANGER,
            strokeColor = 0x33ef4444,
        ).apply {
            textSize = 12.5f
            minHeight = UiKit.dp(this@RoutinesActivity, 36)
            setOnClickListener {
                db.delete(routine.id)
                refreshList()
            }
        }
        actions.addView(delBtn)
        card.addView(actions)
        return card
    }

    private fun runRoutine(routine: SavedRoutine) {
        uiScope.launch {
            val report = withContext(Dispatchers.IO) { RoutineExecutor.executeSync(applicationContext, routine) }
            Toast.makeText(this@RoutinesActivity, report.summary, Toast.LENGTH_SHORT).show()
            refreshList()
        }
    }

    private fun shareRoutine(routine: SavedRoutine) {
        val message = RoutineShareCodec.buildShareMessage(routine, isArabicLocale())
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, routine.name)
            putExtra(Intent.EXTRA_TEXT, message)
        }
        runCatching { startActivity(Intent.createChooser(shareIntent, getString(R.string.routines_share_btn))) }
    }

    private fun showImportRecipeDialog(prefill: String = "") {
        val isAr = isArabicLocale()
        var parsedDraft: SavedRoutine? = null
        val dialog = android.app.Dialog(this).apply {
            requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
            setCanceledOnTouchOutside(true)
            window?.apply {
                setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
                setGravity(Gravity.BOTTOM)
                setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
                setDimAmount(0.68f)
            }
        }
        val shell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(UiKit.SURFACE)
                val r = UiKit.dp(this@RoutinesActivity, 24).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                setStroke(maxOf(1, UiKit.dp(this@RoutinesActivity, 1)), UiKit.BORDER)
            }
            val hPad = UiKit.dp(this@RoutinesActivity, 20)
            setPadding(hPad, UiKit.dp(this@RoutinesActivity, 12), hPad, UiKit.dp(this@RoutinesActivity, 22))
        }
        shell.addView(
            View(this).apply { background = UiKit.roundedBg(this@RoutinesActivity, 0xff3b4252.toInt(), 999, 0) },
            LinearLayout.LayoutParams(UiKit.dp(this, 38), UiKit.dp(this, 4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = UiKit.dp(this@RoutinesActivity, 12)
            },
        )
        shell.addView(
            TextView(this).apply {
                text = getString(R.string.routines_import_title)
                setTextColor(UiKit.TEXT)
                textSize = 18f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setPadding(0, 0, 0, UiKit.dp(this@RoutinesActivity, 8))
            },
        )

        val inputField = UiKit.field(this, getString(R.string.routines_import_hint)).apply {
            isSingleLine = false
            minLines = 2
            maxLines = 4
            setText(prefill)
        }
        val errorView = UiKit.caption(this, "").apply {
            setTextColor(UiKit.AMBER)
            background = UiKit.roundedBg(this@RoutinesActivity, 0x26f59e0b, 12, 0x55f59e0b)
            setPadding(UiKit.dp(this@RoutinesActivity, 12), UiKit.dp(this@RoutinesActivity, 8), UiKit.dp(this@RoutinesActivity, 12), UiKit.dp(this@RoutinesActivity, 8))
            visibility = View.GONE
        }
        val previewBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = UiKit.roundedBg(this@RoutinesActivity, UiKit.SURFACE_ALT, 14, UiKit.BORDER)
            val p = UiKit.dp(this@RoutinesActivity, 12)
            setPadding(p, p, p, p)
            visibility = View.GONE
        }
        val previewTitle = TextView(this).apply {
            setTextColor(UiKit.TEXT)
            textSize = 15f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        }
        val previewSteps = UiKit.caption(this, "").apply {
            setPadding(0, UiKit.dp(this@RoutinesActivity, 6), 0, UiKit.dp(this@RoutinesActivity, 6))
        }
        val safetyNote = UiKit.caption(this, getString(R.string.routines_import_preview_note)).apply {
            setTextColor(UiKit.AMBER)
            textSize = 12f
        }
        previewBox.addView(previewTitle)
        previewBox.addView(previewSteps)
        previewBox.addView(safetyNote)

        val saveBtn = UiKit.pillButton(this, getString(R.string.save), primary = true).apply {
            isEnabled = false
            alpha = 0.5f
            setOnClickListener {
                val draft = parsedDraft ?: return@setOnClickListener
                db.upsert(draft)
                Toast.makeText(this@RoutinesActivity, getString(R.string.routines_imported_toast, draft.name), Toast.LENGTH_SHORT).show()
                dialog.dismiss()
                refreshList()
            }
        }

        fun parseNow(showError: Boolean) {
            val raw = inputField.text?.toString().orEmpty().trim()
            if (raw.isEmpty()) {
                parsedDraft = null
                previewBox.visibility = View.GONE
                errorView.visibility = View.GONE
                saveBtn.isEnabled = false
                saveBtn.alpha = 0.5f
                return
            }
            RoutineShareCodec.decode(raw).onSuccess { decoded ->
                parsedDraft = decoded
                errorView.visibility = View.GONE
                previewTitle.text = "${decoded.emoji} ${decoded.name} (${decoded.steps.size} steps)"
                previewSteps.text = decoded.steps.mapIndexed { i, s -> "${i + 1}. ${s.describe(isAr)}" }.joinToString("\n")
                previewBox.visibility = View.VISIBLE
                saveBtn.isEnabled = true
                saveBtn.alpha = 1f
            }.onFailure {
                parsedDraft = null
                previewBox.visibility = View.GONE
                saveBtn.isEnabled = false
                saveBtn.alpha = 0.5f
                if (showError) {
                    errorView.text = getString(R.string.routines_import_invalid)
                    errorView.visibility = View.VISIBLE
                }
            }
        }

        val parseBtn = UiKit.pillButton(this, "Preview", primary = false).apply {
            setOnClickListener { parseNow(showError = true) }
        }
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, UiKit.dp(this@RoutinesActivity, 10), 0, 0)
        }
        btnRow.addView(parseBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
            marginEnd = UiKit.dp(this@RoutinesActivity, 8)
        })
        btnRow.addView(saveBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

        shell.addView(inputField)
        shell.addView(errorView, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = UiKit.dp(this@RoutinesActivity, 8) })
        shell.addView(previewBox)
        shell.addView(btnRow)

        if (prefill.isNotBlank()) parseNow(showError = true)

        dialog.setContentView(shell, android.view.ViewGroup.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        dialog.show()
        dialog.window?.apply {
            setLayout(MATCH_PARENT, WRAP_CONTENT)
            setGravity(Gravity.BOTTOM)
        }
    }

    private fun scheduleRoutineDaily(routine: SavedRoutine) {
        val taskDb = ScheduledTaskDatabase(this)
        val base = ScheduledTask(
            title = "${routine.emoji} ${routine.name}",
            prompt = "routine:${routine.name}",
            scheduleType = ScheduleType.DAILY,
            hourOfDay = 8,
            minuteOfHour = 0,
            lockPolicy = LockPolicy.RUN_ON_UNLOCK,
        )
        val saved = base.copy(triggerAtMs = ScheduleCalculator.computeNextTriggerMs(base, System.currentTimeMillis()))
        taskDb.upsert(saved)
        TaskScheduler.scheduleTask(this, saved)
        Toast.makeText(this, getString(R.string.routines_scheduled_toast, routine.name), Toast.LENGTH_SHORT).show()
        startActivity(Intent(this, ScheduledTasksActivity::class.java))
    }

    private fun showAiRoutineBuilderDialog(initialDraft: SavedRoutine? = null) {
        val isAr = isArabicLocale()
        var currentDraft: SavedRoutine? = initialDraft
        val workingSteps = mutableListOf<RoutineStep>().apply {
            initialDraft?.steps?.let { addAll(it) }
        }

        val dialog = android.app.Dialog(this).apply {
            requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
            setCanceledOnTouchOutside(true)
            window?.apply {
                setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
                setGravity(Gravity.BOTTOM)
                setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
                setDimAmount(0.68f)
            }
        }

        val shell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(UiKit.SURFACE)
                val r = UiKit.dp(this@RoutinesActivity, 24).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                setStroke(maxOf(1, UiKit.dp(this@RoutinesActivity, 1)), UiKit.BORDER)
            }
            val hPad = UiKit.dp(this@RoutinesActivity, 20)
            setPadding(hPad, UiKit.dp(this@RoutinesActivity, 12), hPad, UiKit.dp(this@RoutinesActivity, 22))
        }
        shell.addView(
            View(this).apply {
                background = UiKit.roundedBg(this@RoutinesActivity, 0xff3b4252.toInt(), 999, 0)
            },
            LinearLayout.LayoutParams(UiKit.dp(this, 38), UiKit.dp(this, 4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = UiKit.dp(this@RoutinesActivity, 12)
            },
        )
        shell.addView(
            TextView(this).apply {
                text = getString(R.string.routines_ai_title)
                setTextColor(UiKit.TEXT)
                textSize = 18f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            },
        )
        shell.addView(
            UiKit.caption(this, getString(R.string.routines_ai_sub)).apply {
                setPadding(0, UiKit.dp(this@RoutinesActivity, 4), 0, UiKit.dp(this@RoutinesActivity, 10))
            },
        )

        var promptFieldRef: EditText? = null
        val (promptComposer, promptField) = UiKit.voiceComposer(
            this,
            getString(R.string.routines_ai_hint),
            "",
            getString(R.string.voice_dictate_cd),
        ) {
            val target = promptFieldRef ?: return@voiceComposer
            activeSpeechField = target
            val speechIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, if (isAr) "ar-EG" else "en-US")
                putExtra(RecognizerIntent.EXTRA_PROMPT, getString(R.string.routines_ai_hint))
            }
            runCatching { speechLauncher.launch(speechIntent) }
                .onFailure {
                    activeSpeechField = null
                    Toast.makeText(this@RoutinesActivity, getString(R.string.voice_dictate_unavailable), Toast.LENGTH_SHORT).show()
                }
        }
        promptFieldRef = promptField

        // One-tap example chips
        val exScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(0, 0, 0, UiKit.dp(this@RoutinesActivity, 8))
        }
        val exRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf(
            getString(R.string.routines_ai_ex1),
            getString(R.string.routines_ai_ex2),
            getString(R.string.routines_ai_ex3),
        ).forEach { example ->
            val chip = TextView(this).apply {
                text = example
                setTextColor(UiKit.CYAN)
                textSize = 12f
                background = UiKit.roundedBg(this@RoutinesActivity, 0x1a22d3ee, 999, 0x4422d3ee)
                setPadding(UiKit.dp(this@RoutinesActivity, 11), UiKit.dp(this@RoutinesActivity, 5), UiKit.dp(this@RoutinesActivity, 11), UiKit.dp(this@RoutinesActivity, 5))
                setOnClickListener {
                    promptField.setText(example)
                    promptField.setSelection(example.length)
                }
            }
            exRow.addView(chip, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                marginEnd = UiKit.dp(this@RoutinesActivity, 6)
            })
        }
        exScroll.addView(exRow)

        val genLoading = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(0, UiKit.dp(this@RoutinesActivity, 6), 0, UiKit.dp(this@RoutinesActivity, 4))
        }
        genLoading.addView(
            ProgressBar(this).apply {
                isIndeterminate = true
                indeterminateTintList = ColorStateList.valueOf(UiKit.CYAN)
            },
            LinearLayout.LayoutParams(UiKit.dp(this, 18), UiKit.dp(this, 18)).apply {
                marginEnd = UiKit.dp(this@RoutinesActivity, 8)
            },
        )
        genLoading.addView(UiKit.caption(this, getString(R.string.routines_ai_generating)))

        val errorView = UiKit.caption(this, "").apply {
            setTextColor(UiKit.AMBER)
            visibility = View.GONE
            setPadding(0, UiKit.dp(this@RoutinesActivity, 4), 0, UiKit.dp(this@RoutinesActivity, 4))
        }

        // Plan preview area (editable name, trigger, removable steps, Test Plan + Save)
        val previewBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (initialDraft != null) View.VISIBLE else View.GONE
            setPadding(0, UiKit.dp(this@RoutinesActivity, 10), 0, 0)
        }
        val nameField = UiKit.field(this, getString(R.string.routines_field_name)).apply {
            setText(initialDraft?.name.orEmpty())
        }
        val triggerField = UiKit.field(this, getString(R.string.routines_field_trigger)).apply {
            setText(initialDraft?.triggerPhrases?.firstOrNull().orEmpty())
        }
        val stepsList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        fun renderSteps() {
            stepsList.removeAllViews()
            workingSteps.forEachIndexed { idx, step ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = UiKit.roundedBg(this@RoutinesActivity, UiKit.SURFACE_ALT, 12, UiKit.BORDER)
                    setPadding(
                        UiKit.dp(this@RoutinesActivity, 12),
                        UiKit.dp(this@RoutinesActivity, 7),
                        UiKit.dp(this@RoutinesActivity, 6),
                        UiKit.dp(this@RoutinesActivity, 7),
                    )
                }
                row.addView(
                    TextView(this).apply {
                        text = "${idx + 1}. ${step.describe(isAr)}"
                        setTextColor(UiKit.TEXT)
                        textSize = 13f
                    },
                    LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f),
                )
                row.addView(
                    TextView(this).apply {
                        text = "×"
                        setTextColor(UiKit.DANGER)
                        textSize = 17f
                        setPadding(UiKit.dp(this@RoutinesActivity, 8), 0, UiKit.dp(this@RoutinesActivity, 8), 0)
                        setOnClickListener {
                            workingSteps.removeAt(idx)
                            renderSteps()
                        }
                    },
                )
                stepsList.addView(
                    row,
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                        bottomMargin = UiKit.dp(this@RoutinesActivity, 6)
                    },
                )
            }
        }
        if (initialDraft != null) renderSteps()

        fun buildCurrentDraft(): SavedRoutine? {
            if (workingSteps.isEmpty()) return null
            val defaultName = if (isAr) "روتين ذكي" else "AI Routine"
            val name = nameField.text?.toString().orEmpty().trim().ifEmpty { currentDraft?.name ?: defaultName }
            val trigger = triggerField.text?.toString().orEmpty().trim()
            return SavedRoutine(
                id = currentDraft?.id ?: java.util.UUID.randomUUID().toString(),
                name = name,
                emoji = currentDraft?.emoji ?: "✨",
                triggerPhrases = if (trigger.isNotEmpty()) listOf(trigger) else currentDraft?.triggerPhrases.orEmpty(),
                steps = workingSteps.toList(),
            )
        }

        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, UiKit.dp(this@RoutinesActivity, 6), 0, 0)
        }
        val testBtn = UiKit.pillButton(
            this,
            getString(R.string.routines_ai_test_btn),
            primary = false,
            fill = 0x2622c55e,
            ink = UiKit.GREEN,
            strokeColor = 0x5522c55e,
        ).apply {
            setOnClickListener {
                val draft = buildCurrentDraft() ?: return@setOnClickListener
                pendingTestDraft = draft
                dialog.dismiss()
                Toast.makeText(this@RoutinesActivity, getString(R.string.routines_ai_testing, draft.name), Toast.LENGTH_SHORT).show()
                moveTaskToBack(true)
                uiScope.launch {
                    val report = withContext(Dispatchers.IO) {
                        RoutineExecutor.executeSync(applicationContext, draft)
                    }
                    Toast.makeText(this@RoutinesActivity, report.summary, Toast.LENGTH_LONG).show()
                    startActivity(
                        Intent(this@RoutinesActivity, RoutinesActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    )
                }
            }
        }
        val saveBtn = UiKit.pillButton(this, getString(R.string.routines_ai_save_btn), primary = true).apply {
            setOnClickListener {
                val draft = buildCurrentDraft() ?: return@setOnClickListener
                pendingTestDraft = null
                db.upsert(draft)
                Toast.makeText(this@RoutinesActivity, getString(R.string.routines_saved_toast, draft.name), Toast.LENGTH_SHORT).show()
                dialog.dismiss()
                refreshList()
            }
        }
        actionRow.addView(testBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
            marginEnd = UiKit.dp(this@RoutinesActivity, 8)
        })
        actionRow.addView(saveBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

        previewBox.addView(nameField)
        previewBox.addView(triggerField)
        previewBox.addView(stepsList)
        previewBox.addView(actionRow)

        val genBtn = UiKit.pillButton(this, getString(R.string.routines_ai_generate), primary = true)
        genBtn.setOnClickListener {
            val req = promptField.text?.toString().orEmpty().trim()
            if (req.isEmpty()) return@setOnClickListener
            if (!RoutinePlanGenerator.hasUsableProvider(this)) {
                errorView.text = getString(R.string.routines_ai_no_key)
                errorView.visibility = View.VISIBLE
                return@setOnClickListener
            }
            errorView.visibility = View.GONE
            genBtn.isEnabled = false
            genLoading.visibility = View.VISIBLE
            uiScope.launch {
                val res = withContext(Dispatchers.IO) {
                    RoutinePlanGenerator.generate(applicationContext, req, isAr)
                }
                genBtn.isEnabled = true
                genLoading.visibility = View.GONE
                res.onSuccess { plan ->
                    currentDraft = plan
                    workingSteps.clear()
                    workingSteps.addAll(plan.steps)
                    nameField.setText(plan.name)
                    triggerField.setText(plan.triggerPhrases.firstOrNull().orEmpty())
                    renderSteps()
                    previewBox.visibility = View.VISIBLE
                }.onFailure { err ->
                    errorView.text = err.message ?: "Could not generate plan"
                    errorView.visibility = View.VISIBLE
                }
            }
        }

        val maxH = (resources.displayMetrics.heightPixels * 0.72f).toInt()
        val innerScroll = object : ScrollView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST))
            }
        }.apply { isVerticalScrollBarEnabled = false }
        val innerCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(exScroll)
            addView(promptComposer)
            addView(genBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = UiKit.dp(this@RoutinesActivity, 6)
            })
            addView(genLoading)
            addView(errorView)
            addView(previewBox)
        }
        innerScroll.addView(innerCol, MATCH_PARENT, WRAP_CONTENT)
        shell.addView(innerScroll, MATCH_PARENT, WRAP_CONTENT)

        dialog.setContentView(shell, android.view.ViewGroup.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        dialog.show()
        dialog.window?.apply {
            setLayout(MATCH_PARENT, WRAP_CONTENT)
            setGravity(Gravity.BOTTOM)
        }
    }
}
