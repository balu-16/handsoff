// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.agent

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import com.balarakesh.handsoff.accessibility.CoordinateMapper
import com.balarakesh.handsoff.accessibility.UiElement
import com.balarakesh.handsoff.accessibility.UiTreeExtractor
import com.balarakesh.handsoff.capture.FrameCapturer
import com.balarakesh.handsoff.capture.ScreenCapturer
import com.balarakesh.handsoff.input.GestureDispatcher
import com.balarakesh.handsoff.input.SafeTextEditor
import com.balarakesh.handsoff.memory.FactSource
import com.balarakesh.handsoff.memory.MemoryEngine
import com.balarakesh.handsoff.memory.MemoryText
import com.balarakesh.handsoff.notifications.HandsOffNotificationListener
import com.balarakesh.handsoff.overlay.OverlayManager
import com.balarakesh.handsoff.providers.NetworkQualityMonitor
import com.balarakesh.handsoff.providers.ProviderConfig
import com.balarakesh.handsoff.providers.SpeedProfile
import com.balarakesh.handsoff.providers.VisionProvider
import com.balarakesh.handsoff.routines.RoutineDatabase
import com.balarakesh.handsoff.routines.RoutineExecutor
import com.balarakesh.handsoff.routines.RoutineMatcher
import com.balarakesh.handsoff.routines.SavedRoutine
import com.balarakesh.handsoff.safety.OnDeviceSafetyGate
import com.balarakesh.handsoff.scheduler.LockPolicy
import com.balarakesh.handsoff.scheduler.ScheduleCalculator
import com.balarakesh.handsoff.scheduler.ScheduleType
import com.balarakesh.handsoff.scheduler.ScheduledTask
import com.balarakesh.handsoff.scheduler.ScheduledTaskDatabase
import com.balarakesh.handsoff.scheduler.TaskScheduler
import com.balarakesh.handsoff.service.ControlAccessibilityService
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * On-device Android Agent Brain.
 * Coordinates ScreenCapturer + UiTreeExtractor + AppLauncher + LoopDetector +
 * OnDeviceSafetyGate + GestureDispatcher + SafeTextEditor for both Smart Vision
 * Mode (multi-provider) and Gemini Live Mode (real-time tool calls).
 */
class AgentOrchestrator(
    private val service: ControlAccessibilityService,
    private val screenBounds: Rect,
    private val capturer: FrameCapturer,
    private val overlay: OverlayManager,
    private val gestures: GestureDispatcher,
    private val config: ProviderConfig,
    private val onSpeak: (String) -> Unit,
    private val onStatus: (String) -> Unit,
    private val memory: MemoryEngine? = null,
    private val onPostActionFramePush: suspend (settledAtMs: Long) -> Unit = {},
    private val networkMonitor: NetworkQualityMonitor? = null,
    private val runtimeContextBlock: String = "",
) {
    data class ActionOutcome(
        val ok: Boolean,
        val detail: String,
        val terminal: Boolean = false,
        val mutatesScreen: Boolean = true,
    )

    private val main = Handler(Looper.getMainLooper())
    private val cancelled = AtomicBoolean(false)
    private val liveLoopDetector = LoopDetector()
    private val recentFastLock = Any()
    private var recentFastKey: String? = null
    private var recentFastDetail: String = ""
    private var recentFastAtMs: Long = 0L
    private val liveMemoryLock = Any()
    private var liveCurrentTask: String = ""
    private var liveActiveApp: String? = null
    private var liveLastOutcome: String = ""
    private val liveLearnedSteps = mutableListOf<String>()
    @Volatile private var latestElements: List<UiElement> = emptyList()
    @Volatile private var lastUiFingerprint: String = ""
    @Volatile private var lastSkillPackage: String = ""
    @Volatile private var lastMemoryHintPackage: String = ""

    fun latestUiFingerprint(): String = lastUiFingerprint

    /**
     * Tracks each finalized Gemini Live user utterance for automatic episode/playbook learning
     * and immediately stores explicit "remember that ..." / "افتكر إن ..." preferences.
     */
    fun onLiveUserUtterance(utterance: String) {
        val clean = utterance.trim()
        if (clean.length < 3) return
        flushLiveMemory()
        val mem = if (config.memoryEnabled) memory else null
        if (mem != null) {
            val rememberBody = MemoryText.parseRememberCommand(clean)
            if (rememberBody != null) {
                runCatching {
                    val saved = mem.addFact(rememberBody, source = FactSource.USER, pinned = true, category = "preference")
                    if (saved != null) announce("Remembered: ${saved.text}")
                }
                return
            }
        }
        synchronized(liveMemoryLock) {
            liveCurrentTask = clean
            liveActiveApp = null
            liveLastOutcome = ""
            liveLearnedSteps.clear()
        }
    }

    /** Persists the latest live-voice task and its successful tool chain as an episode/playbook. */
    fun flushLiveMemory() {
        val task: String
        val app: String?
        val outcome: String
        val steps: List<String>
        synchronized(liveMemoryLock) {
            if (liveCurrentTask.length < 3 || liveLearnedSteps.isEmpty()) {
                liveCurrentTask = ""
                liveLearnedSteps.clear()
                return
            }
            task = liveCurrentTask
            app = liveActiveApp
            outcome = liveLastOutcome.ifBlank { "Completed" }
            steps = liveLearnedSteps.toList()
            liveCurrentTask = ""
            liveActiveApp = null
            liveLastOutcome = ""
            liveLearnedSteps.clear()
        }
        recordMemory(
            task = task,
            outcome = outcome,
            appPackage = app,
            steps = steps,
            success = true,
            matchedPlaybookIds = emptyList(),
        )
    }

    private fun recordLiveStep(action: AgentAction, detail: String, activePkg: String?) {
        if (action is AgentAction.SaveMemory || action is AgentAction.RecallMemory || action is AgentAction.ForgetMemory) return
        val pkg = activePkg?.takeIf { it.isNotBlank() && it != "unknown" && it != service.packageName }
        synchronized(liveMemoryLock) {
            if (liveCurrentTask.isEmpty()) return
            if (pkg != null && !MemoryText.isSensitivePackage(pkg)) {
                liveActiveApp = pkg
            }
            if (liveLearnedSteps.size < 8) {
                liveLearnedSteps += summarizeStep(action, detail)
            }
            liveLastOutcome = detail.take(100)
        }
    }

    private fun recordFastPathExecution(action: AgentAction, detail: String, nowMs: Long = System.currentTimeMillis()) {
        val key = LiveTranscriptFastPath.canonicalKey(action) ?: return
        synchronized(recentFastLock) {
            recentFastKey = key
            recentFastDetail = detail
            recentFastAtMs = nowMs
        }
    }

    internal fun checkRecentFastPathHit(action: AgentAction, nowMs: Long = System.currentTimeMillis()): String? {
        val key = LiveTranscriptFastPath.canonicalKey(action) ?: return null
        return synchronized(recentFastLock) {
            if (recentFastKey == key && nowMs - recentFastAtMs < LiveTranscriptFastPath.COOLDOWN_MS) {
                recentFastDetail
            } else {
                null
            }
        }
    }

    suspend fun executeFastPathAction(action: AgentAction): ActionOutcome {
        val preRev = service.currentUiRevision()
        val prePkg = service.currentTarget()?.appPackage
        val outcome = executeAction(action)
        if (outcome.ok) {
            recordFastPathExecution(action, outcome.detail)
            recordLiveStep(action, outcome.detail, service.currentTarget()?.appPackage)
        }
        if (outcome.mutatesScreen) {
            val appSwitch = expectsAppSwitch(action)
            service.awaitUiSettle(
                sinceRevision = preRev,
                expectPackageChangeFrom = if (appSwitch) prePkg else null,
                minSettleMs = if (appSwitch) 45L else 55L,
                maxWaitMs = if (appSwitch) 360L else 280L,
            )
            onPostActionFramePush(System.currentTimeMillis())
        }
        return outcome
    }

    fun cancel() {
        cancelled.set(true)
        main.post { overlay.confirm.dismiss() }
    }

    fun isCancelled(): Boolean = cancelled.get()

    fun refreshUiElements(): List<UiElement> {
        val root = service.currentRootNode()
        val extracted = UiTreeExtractor.extract(root, screenBounds.width(), screenBounds.height())
        latestElements = extracted
        val pkg = service.currentTarget()?.appPackage ?: "unknown"
        lastUiFingerprint = LoopDetector.fingerprint(pkg, extracted)
        return extracted
    }

    suspend fun runSmartVisionTask(
        task: String,
        provider: VisionProvider,
        thinkingProvider: VisionProvider? = null,
    ): String {
        val rememberBody = MemoryText.parseRememberCommand(task)
        if (rememberBody != null && memory != null) {
            val saved = memory.addFact(rememberBody, source = FactSource.USER, pinned = false)
            val msg = if (saved != null) "Remembered: ${saved.text}" else "Skipped sensitive note for safety"
            announce(msg)
            if (config.speakReplies) onSpeak(msg)
            return msg
        }

        val instant = InstantCommands.match(task)
        if (instant != null) {
            onStatus("Instant command…")
            for (action in instant) {
                val res = executeAction(action)
                if (!res.ok) return res.detail
            }
            return "Done"
        }

        val initialApp = service.currentTarget()?.appPackage
        val recalled = if (config.memoryEnabled) memory?.recall(task, initialApp) else null
        val memoryBlock = recalled?.toFencedBlock().orEmpty()
        val matchedPlaybooks = recalled?.playbooks?.map { it.id }.orEmpty()

        val loopDetector = LoopDetector()
        val history = mutableListOf<String>()
        val learnedSteps = mutableListOf<String>()
        var lastApp = initialApp
        var consecutiveFailures = 0
        var lastLoopWarning: String? = null
        var lastActionCompletedMs = 0L

        for (step in 1..config.maxSteps) {
            if (cancelled.get()) {
                recordMemory(task, "Stopped", lastApp, learnedSteps, success = false, matchedPlaybooks)
                return "Stopped"
            }
            val useThinking = thinkingProvider != null && (consecutiveFailures >= 2 || lastLoopWarning != null)
            onStatus(if (useThinking) "Thinking deeply ($step/${config.maxSteps})…" else "Step $step/${config.maxSteps}…")

            val target = service.currentTarget()
            val pkg = target?.appPackage ?: "unknown"
            if (pkg != "unknown") lastApp = pkg
            val elements = refreshUiElements()
            val uiTable = UiTreeExtractor.formatTable(elements, screenBounds.width(), screenBounds.height())
            val preferTextFirst = config.speedProfile == SpeedProfile.DATA_SAVER ||
                (config.speedProfile == SpeedProfile.AUTO && networkMonitor?.isSlowNetwork() == true)
            val useTextFirst = preferTextFirst &&
                consecutiveFailures == 0 &&
                !useThinking &&
                UiTreeExtractor.assessConfidence(pkg, elements) == UiTreeExtractor.TreeConfidence.HIGH
            val screenshotBytes = if (useTextFirst) {
                null
            } else {
                val frame = if (step > 1 && lastActionCompletedMs > 0L) {
                    capturer.captureFreshFrame(afterMs = lastActionCompletedMs - 80L, timeoutMs = 420L) ?: waitForFrame()
                } else {
                    waitForFrame()
                }
                frame?.jpeg
            }
        val memBlockWithRuntime = buildString {
            if (runtimeContextBlock.isNotBlank()) {
                appendLine(runtimeContextBlock)
                appendLine()
            }
            if (memoryBlock.isNotBlank()) append(memoryBlock)
        }.trim()

            val prompt = PromptBuilder.buildTurnPrompt(
                task = task,
                step = step,
                maxSteps = config.maxSteps,
                activeApp = pkg,
                uiTable = uiTable,
                history = history,
                memoryBlock = memBlockWithRuntime,
                loopWarning = lastLoopWarning,
                appSkill = AppSkillsRegistry.skillFor(pkg),
                lowBandwidthHint = useTextFirst,
            )

            val activeProvider = if (useThinking) thinkingProvider!! else provider
            val plan = try {
                activeProvider.planStep(PromptBuilder.SMART_VISION_SYSTEM_PROMPT, prompt, screenshotBytes)
            } catch (e: Exception) {
                val msg = "Provider error: ${e.message ?: e.javaClass.simpleName}"
                recordMemory(task, msg, lastApp, learnedSteps, success = false, matchedPlaybooks)
                return msg
            }

            if (cancelled.get()) {
                recordMemory(task, "Stopped", lastApp, learnedSteps, success = false, matchedPlaybooks)
                return "Stopped"
            }
            if (plan.actions.isEmpty()) {
                val msg = plan.thought.ifBlank { "Model returned no actions" }
                recordMemory(task, msg, lastApp, learnedSteps, success = false, matchedPlaybooks)
                return msg
            }

            var turnHadFailure = false
            var lastActionSig = ""
            for (action in plan.actions) {
                if (cancelled.get()) {
                    recordMemory(task, "Stopped", lastApp, learnedSteps, success = false, matchedPlaybooks)
                    return "Stopped"
                }
                val preRev = service.currentUiRevision()
                val prePkg = service.currentTarget()?.appPackage
                val outcome = executeAction(action)
                lastActionSig = actionSignature(action)
                history += "${action.typeName} -> ${if (outcome.ok) "ok" else "failed"} (${outcome.detail})"
                if (outcome.ok && action !is AgentAction.Wait && action !is AgentAction.Done && action !is AgentAction.Say) {
                    learnedSteps += summarizeStep(action, outcome.detail)
                }
                if (outcome.terminal) {
                    recordMemory(task, outcome.detail, lastApp, learnedSteps, success = outcome.ok, matchedPlaybooks)
                    return outcome.detail
                }
                if (!outcome.ok) {
                    turnHadFailure = true
                    break
                }
                if (outcome.mutatesScreen) {
                    val appSwitch = expectsAppSwitch(action)
                    service.awaitUiSettle(
                        sinceRevision = preRev,
                        expectPackageChangeFrom = if (appSwitch) prePkg else null,
                        minSettleMs = 60L,
                        maxWaitMs = if (appSwitch) 750L else 240L,
                    )
                    lastActionCompletedMs = System.currentTimeMillis()
                } else {
                    delay(25L)
                }
            }
            consecutiveFailures = if (turnHadFailure) consecutiveFailures + 1 else 0
            val postElements = refreshUiElements()
            val postPkg = service.currentTarget()?.appPackage ?: pkg
            lastLoopWarning = loopDetector.observe(lastActionSig, postPkg, postElements).warning
        }
        val msg = "Reached max steps (${config.maxSteps})"
        recordMemory(task, msg, lastApp, learnedSteps, success = false, matchedPlaybooks)
        return msg
    }

    private fun summarizeStep(action: AgentAction, detail: String): String = when (action) {
        is AgentAction.OpenApp -> "open_app:${action.query.take(30)}"
        is AgentAction.OpenSettings -> "open_settings:${action.section.take(24)}"
        is AgentAction.FindAndTap -> "find_and_tap:${action.label.take(40)}"
        is AgentAction.TapAndType -> "tap_and_type:${action.label.take(24)}"
        is AgentAction.SearchInApp -> "search_in_app:${action.app.take(20)}"
        is AgentAction.ScrollToText -> "scroll_to_text:${action.label.take(24)}"
        is AgentAction.DeviceShortcut -> "device_shortcut:${action.kind}"
        is AgentAction.TapElement -> detail.take(60)
        is AgentAction.TypeText -> "type_text"
        is AgentAction.Swipe -> "swipe"
        is AgentAction.PressKey -> action.typeName
        else -> action.typeName
    }

    private fun actionSignature(action: AgentAction): String = when (action) {
        is AgentAction.OpenApp -> "open_app:${action.query}"
        is AgentAction.FindAndTap -> "find_and_tap:${action.label}"
        is AgentAction.TapAndType -> "tap_and_type:${action.label}"
        is AgentAction.SearchInApp -> "search_in_app:${action.app}:${action.query}"
        is AgentAction.ScrollToText -> "scroll_to_text:${action.label}:${action.direction}"
        is AgentAction.DeviceShortcut -> "device_shortcut:${action.kind}:${action.value}"
        is AgentAction.TapElement -> "tap_element:${action.elementId}"
        is AgentAction.TapPoint -> "tap:${action.normX.toInt() / 20},${action.normY.toInt() / 20}"
        is AgentAction.Swipe -> "swipe:${if (action.toY < action.fromY) "down" else if (action.toY > action.fromY) "up" else if (action.toX < action.fromX) "left" else "right"}"
        else -> action.typeName
    }

    private fun recordMemory(
        task: String,
        outcome: String,
        appPackage: String?,
        steps: List<String>,
        success: Boolean,
        matchedPlaybookIds: List<String>,
    ) {
        val mem = if (config.memoryEnabled) memory else null
        if (mem == null) return
        runCatching {
            mem.recordTask(
                task = task,
                outcome = outcome,
                appPackage = appPackage,
                steps = steps,
                success = success,
                matchedPlaybookIds = matchedPlaybookIds,
            )
        }
    }

    suspend fun executeLiveToolCall(name: String, args: JSONObject): JSONObject {
        val action = ActionParser.parseToolCall(name, args)
            ?: return JSONObject().put("ok", false).put("error", "Unsupported tool or invalid args: $name")
        val fastHit = checkRecentFastPathHit(action)
        if (fastHit != null) {
            val refreshed = refreshUiElements()
            val activePkg = service.currentTarget()?.appPackage ?: "unknown"
            val uiSummary = UiTreeExtractor.formatTable(refreshed.take(30), screenBounds.width(), screenBounds.height())
            return JSONObject()
                .put("ok", true)
                .put("detail", "Already completed via live fast-path: $fastHit")
                .put("fast_path_dedup", true)
                .put("active_app", activePkg)
                .put("screen_changed", true)
                .put("ui_elements", uiSummary)
        }
        val preRev = service.currentUiRevision()
        val prePkg = service.currentTarget()?.appPackage
        val outcome = executeAction(action)
        if (outcome.mutatesScreen) {
            val appSwitch = expectsAppSwitch(action)
            service.awaitUiSettle(
                sinceRevision = preRev,
                expectPackageChangeFrom = if (appSwitch) prePkg else null,
                minSettleMs = if (appSwitch) 110L else 55L,
                maxWaitMs = if (appSwitch) 460L else 280L,
            )
            onPostActionFramePush(System.currentTimeMillis())
        } else {
            delay(20L)
        }
        val refreshed = refreshUiElements()
        val activePkg = service.currentTarget()?.appPackage ?: "unknown"
        if (outcome.ok && outcome.mutatesScreen) {
            recordLiveStep(action, outcome.detail, activePkg)
        }
        val obs = if (outcome.mutatesScreen) {
            liveLoopDetector.observe(actionSignature(action), activePkg, refreshed)
        } else {
            LoopDetector.Observation(screenChanged = true, unchangedStreak = 0, repeatedActionStreak = 0)
        }
        val uiSummary = UiTreeExtractor.formatTable(refreshed.take(30), screenBounds.width(), screenBounds.height())
        val skillHint = if (activePkg != lastSkillPackage) {
            lastSkillPackage = activePkg
            AppSkillsRegistry.skillFor(activePkg)
        } else {
            null
        }
        val mem = if (config.memoryEnabled) memory else null
        val memoryHint = if (mem != null && activePkg != lastMemoryHintPackage && activePkg != "unknown") {
            lastMemoryHintPackage = activePkg
            runCatching { mem.recallForApp(activePkg) }.getOrDefault("")
        } else {
            ""
        }
        val screenState = if (refreshed.size <= 2) "loading_or_minimal_ui" else "ready"
        return JSONObject()
            .put("ok", outcome.ok)
            .put("detail", outcome.detail)
            .put("active_app", activePkg)
            .put("screen_changed", obs.screenChanged)
            .put("visible_elements_count", refreshed.size)
            .put("screen_state", screenState)
            .apply {
                if (refreshed.size <= 2) {
                    put("grounding_note", "Screen is still loading or minimal; do NOT guess or describe unseen content.")
                }
                if (!skillHint.isNullOrBlank()) put("app_skill", skillHint)
                if (memoryHint.isNotBlank()) put("memory_hint", memoryHint)
                if (!obs.warning.isNullOrBlank()) put("loop_warning", obs.warning)
            }
            .put("ui_elements", uiSummary)
    }

    private fun expectsAppSwitch(action: AgentAction): Boolean =
        action is AgentAction.OpenApp ||
            action is AgentAction.OpenSettings ||
            action is AgentAction.WebSearch ||
            action is AgentAction.OpenUrl ||
            action is AgentAction.SearchInApp ||
            (action is AgentAction.DeviceShortcut && action.kind.lowercase() in setOf("set_timer", "set_alarm", "open_dialer")) ||
            (action is AgentAction.PressKey && action.key.equals("home", ignoreCase = true))

    suspend fun executeAction(action: AgentAction): ActionOutcome {
        if (cancelled.get()) return ActionOutcome(false, "Cancelled", mutatesScreen = false)
        val target = service.currentTarget()

        // Resolve FindAndTap element before safety evaluation so risky labels still require user confirmation.
        val matchedFindElement = if (action is AgentAction.FindAndTap) {
            val fresh = if (latestElements.isEmpty()) refreshUiElements() else latestElements
            AppLauncher.findBestElement(action.label, fresh)
                ?: AppLauncher.findBestElement(action.label, refreshUiElements())
        } else null

        val labelForSafety = when (action) {
            is AgentAction.FindAndTap -> matchedFindElement?.label ?: action.label
            is AgentAction.TapElement -> latestElements.firstOrNull { it.id == action.elementId }?.label
            is AgentAction.TapPoint -> findElementNearNormalized(action.normX, action.normY)?.label
            else -> null
        }
        val typedText = (action as? AgentAction.TypeText)?.text

        val verdict = OnDeviceSafetyGate.evaluate(
            actionType = action.typeName,
            targetPackage = target?.appPackage,
            targetLabel = labelForSafety,
            typedText = typedText,
            confirmationsEnabled = config.confirmationsEnabled,
        )

        when (verdict.decision) {
            OnDeviceSafetyGate.Decision.DENY -> {
                announce("Blocked: ${verdict.reason}")
                return ActionOutcome(false, "Denied: ${verdict.reason}", mutatesScreen = false)
            }
            OnDeviceSafetyGate.Decision.CONFIRM -> {
                val summary = describeAction(action, labelForSafety)
                val approved = overlay.confirm.ask(summary, verdict.reason)
                if (!approved || cancelled.get()) {
                    announce("Cancelled by user")
                    return ActionOutcome(false, "User declined confirmation", mutatesScreen = false)
                }
            }
            OnDeviceSafetyGate.Decision.ALLOW -> Unit
        }

        return when (action) {
            is AgentAction.OpenApp -> {
                val preferredPkg = if (config.memoryEnabled) {
                    runCatching { memory?.preferredPackageFor(action.query) }.getOrNull()
                } else null
                val (ok, detail) = AppLauncher.openApp(service, action.query, preferredPackage = preferredPkg)
                ActionOutcome(ok, detail, mutatesScreen = ok)
            }
            is AgentAction.SaveMemory -> {
                val mem = if (config.memoryEnabled) memory else null
                if (mem == null) {
                    return ActionOutcome(false, "On-device memory is disabled in settings", mutatesScreen = false)
                }
                var savedFact = false
                var savedPref = false
                if (action.preferredAlias.isNotBlank() && action.preferredPackage.isNotBlank()) {
                    savedPref = mem.recordPreferredApp(action.preferredAlias, action.preferredPackage) != null
                }
                if (action.fact.isNotBlank()) {
                    savedFact = mem.addFact(
                        rawText = action.fact,
                        source = FactSource.LEARNED,
                        pinned = action.pinned,
                        category = action.category,
                    ) != null
                }
                if (!savedFact && !savedPref) {
                    ActionOutcome(false, "Skipped sensitive or invalid memory item for safety", mutatesScreen = false)
                } else {
                    announce("Memory updated")
                    val summary = buildString {
                        if (savedFact) append("Saved memory (${action.category})")
                        if (savedFact && savedPref) append(" + ")
                        if (savedPref) append("preferred app ${action.preferredAlias} -> ${action.preferredPackage}")
                    }
                    ActionOutcome(true, summary, mutatesScreen = false)
                }
            }
            is AgentAction.RecallMemory -> {
                val mem = if (config.memoryEnabled) memory else null
                if (mem == null) {
                    return ActionOutcome(false, "On-device memory is disabled in settings", mutatesScreen = false)
                }
                val found = mem.searchMemory(action.query)
                val text = if (found.isEmpty) "No matching memories stored yet." else found.toFencedBlock()
                ActionOutcome(true, text, mutatesScreen = false)
            }
            is AgentAction.ForgetMemory -> {
                val mem = if (config.memoryEnabled) memory else null
                if (mem == null) {
                    return ActionOutcome(false, "On-device memory is disabled in settings", mutatesScreen = false)
                }
                val removed = mem.forgetMatching(action.query)
                val msg = if (removed > 0) "Removed $removed memory item(s)" else "No matching memory found to forget"
                ActionOutcome(true, msg, mutatesScreen = false)
            }
            is AgentAction.ScheduleTask -> {
                val db = ScheduledTaskDatabase(service)
                val type = ScheduleType.fromId(action.scheduleType)
                val parsedTime = ScheduleCalculator.parseTimeOfDay(action.timeOfDay)
                val hour = parsedTime?.first ?: 8
                val minute = parsedTime?.second ?: 0
                val now = System.currentTimeMillis()
                val triggerOverride = if (type == ScheduleType.ONCE && action.delayMinutes > 0) {
                    now + action.delayMinutes * 60_000L
                } else {
                    0L
                }
                val base = ScheduledTask(
                    title = action.title,
                    prompt = action.prompt,
                    scheduleType = type,
                    triggerAtMs = triggerOverride,
                    intervalMinutes = action.intervalMinutes.coerceIn(
                        ScheduledTask.MIN_INTERVAL_MINUTES,
                        ScheduledTask.MAX_INTERVAL_MINUTES,
                    ),
                    hourOfDay = hour,
                    minuteOfHour = minute,
                    daysMask = ScheduleCalculator.parseDaysMask(action.daysOfWeek),
                    lockPolicy = LockPolicy.fromId(action.lockPolicy),
                    requireWifi = action.requireWifi,
                    minBatteryPct = action.minBatteryPct.coerceIn(0, 100),
                )
                val nextMs = ScheduleCalculator.computeNextTriggerMs(base, now)
                val saved = base.copy(triggerAtMs = nextMs)
                db.upsert(saved)
                TaskScheduler.scheduleTask(service, saved)
                val badge = ScheduleCalculator.formatScheduleBadge(saved, isArabic = false)
                val eta = ScheduleCalculator.formatCountdown(saved.triggerAtMs, now, isArabic = false)
                val exact = if (TaskScheduler.canScheduleExactAlarms(service)) "exact" else "inexact"
                announce("Scheduled: ${saved.title}")
                ActionOutcome(
                    true,
                    "Scheduled '${saved.title}' ($badge, $eta, lock=${saved.lockPolicy.id}, $exact)",
                    mutatesScreen = false,
                )
            }
            is AgentAction.ListScheduledTasks -> {
                val db = ScheduledTaskDatabase(service)
                val tasks = db.listAll()
                if (tasks.isEmpty()) {
                    ActionOutcome(true, "No scheduled tasks saved yet.", mutatesScreen = false)
                } else {
                    val now = System.currentTimeMillis()
                    val summary = tasks.joinToString("\n") { t ->
                        val badge = ScheduleCalculator.formatScheduleBadge(t, isArabic = false)
                        val eta = if (t.enabled) ScheduleCalculator.formatCountdown(t.triggerAtMs, now, isArabic = false) else "paused"
                        "- ${t.title} [$badge · $eta · lock=${t.lockPolicy.id} · last=${t.lastStatus.id}]"
                    }
                    ActionOutcome(true, summary, mutatesScreen = false)
                }
            }
            is AgentAction.CancelScheduledTask -> {
                val db = ScheduledTaskDatabase(service)
                val q = action.query.trim().lowercase()
                val matches = db.listAll().filter {
                    it.id.equals(q, ignoreCase = true) ||
                        it.title.lowercase().contains(q) ||
                        it.prompt.lowercase().contains(q)
                }
                matches.forEach {
                    TaskScheduler.cancelTask(service, it.id)
                    db.delete(it.id)
                }
                val msg = if (matches.isNotEmpty()) {
                    "Cancelled ${matches.size} scheduled task(s)"
                } else {
                    "No matching scheduled task found for '${action.query}'"
                }
                ActionOutcome(true, msg, mutatesScreen = false)
            }
            is AgentAction.RunRoutine -> {
                val db = RoutineDatabase(service)
                val match = RoutineMatcher.findMatch(action.query, db.listAll())
                if (match == null) {
                    ActionOutcome(false, "No saved routine matching '${action.query}'", mutatesScreen = false)
                } else {
                    val report = RoutineExecutor.executeSync(service, match)
                    announce("Routine: ${match.name}")
                    ActionOutcome(report.ok, report.summary, mutatesScreen = report.ok)
                }
            }
            is AgentAction.SaveRoutine -> {
                val db = RoutineDatabase(service)
                val saved = SavedRoutine(
                    name = action.name,
                    triggerPhrases = action.triggerPhrases,
                    steps = action.steps,
                )
                db.upsert(saved)
                announce("Saved routine: ${saved.name}")
                ActionOutcome(true, "Saved routine '${saved.name}' (${saved.steps.size} steps)", mutatesScreen = false)
            }
            is AgentAction.ListRoutines -> {
                val list = RoutineDatabase(service).listAll()
                if (list.isEmpty()) {
                    ActionOutcome(true, "No saved routines yet.", mutatesScreen = false)
                } else {
                    val text = list.joinToString("\n") { r -> "- ${r.emoji} ${r.name} (${r.steps.size} steps, run ${r.runCount}x)" }
                    ActionOutcome(true, text, mutatesScreen = false)
                }
            }
            is AgentAction.DeleteRoutine -> {
                val db = RoutineDatabase(service)
                val match = RoutineMatcher.findMatch(action.query, db.listAll())
                if (match != null && db.delete(match.id)) {
                    ActionOutcome(true, "Deleted routine '${match.name}'", mutatesScreen = false)
                } else {
                    ActionOutcome(false, "No saved routine matching '${action.query}'", mutatesScreen = false)
                }
            }
            is AgentAction.ListNotifications -> {
                if (!HandsOffNotificationListener.isEnabled(service)) {
                    return ActionOutcome(
                        false,
                        "Notification access is not enabled. Ask the user to enable it in Scheduled Tasks -> By Event.",
                        mutatesScreen = false,
                    )
                }
                val items = HandsOffNotificationListener.listActive(action.appFilter)
                if (items.isEmpty()) {
                    ActionOutcome(true, "No matching active notifications.", mutatesScreen = false)
                } else {
                    val summary = items.joinToString("\n") { n ->
                        val sender = n.conversationTitle.ifBlank { n.title }.ifBlank { n.appName }
                        "[${n.id}] ${n.appName} · $sender: ${n.text} (replyable=${n.canReply})"
                    }
                    ActionOutcome(true, summary, mutatesScreen = false)
                }
            }
            is AgentAction.ReplyNotification -> {
                if (!HandsOffNotificationListener.isEnabled(service)) {
                    return ActionOutcome(
                        false,
                        "Notification access is not enabled. Ask the user to enable it in Scheduled Tasks -> By Event.",
                        mutatesScreen = false,
                    )
                }
                val (ok, detail) = HandsOffNotificationListener.replyTo(service, action.target, action.message)
                if (ok) announce(detail)
                ActionOutcome(ok, detail, mutatesScreen = false)
            }
            is AgentAction.DismissNotification -> {
                if (!HandsOffNotificationListener.isEnabled(service)) {
                    return ActionOutcome(
                        false,
                        "Notification access is not enabled. Ask the user to enable it in Scheduled Tasks -> By Event.",
                        mutatesScreen = false,
                    )
                }
                val (ok, detail) = HandsOffNotificationListener.dismiss(action.target)
                ActionOutcome(ok, detail, mutatesScreen = false)
            }
            is AgentAction.ListApps -> {
                val list = AppLauncher.listInstalledAppsSummary(service, action.filter)
                ActionOutcome(true, list, mutatesScreen = false)
            }
            is AgentAction.OpenSettings -> {
                val (ok, detail) = AppLauncher.openSettings(service, action.section)
                ActionOutcome(ok, detail, mutatesScreen = ok)
            }
            is AgentAction.WebSearch -> {
                val (ok, detail) = AppLauncher.openWebSearch(service, action.query)
                ActionOutcome(ok, detail, mutatesScreen = ok)
            }
            is AgentAction.OpenUrl -> {
                val (ok, detail) = AppLauncher.openSafeUrl(service, action.url)
                ActionOutcome(ok, detail, mutatesScreen = ok)
            }
            is AgentAction.FindAndTap -> {
                val el = matchedFindElement
                    ?: return ActionOutcome(false, "No visible control matching \"${action.label}\"", mutatesScreen = false)
                val ok = gestures.tap(el.centerX.toFloat(), el.centerY.toFloat(), longPress = action.longPress)
                ActionOutcome(ok, if (ok) "Tapped \"${el.label}\" (#${el.id})" else "Tap failed")
            }
            is AgentAction.TapAndType -> executeTapAndType(action)
            is AgentAction.SearchInApp -> executeSearchInApp(action)
            is AgentAction.ScrollToText -> executeScrollToText(action)
            is AgentAction.RunSteps -> executeRunSteps(action)
            is AgentAction.DeviceShortcut -> {
                val (ok, detail) = AppLauncher.executeDeviceShortcut(service, action.kind, action.value, action.label)
                ActionOutcome(ok, detail, mutatesScreen = ok)
            }
            is AgentAction.TapElement -> {
                val el = latestElements.firstOrNull { it.id == action.elementId }
                    ?: return ActionOutcome(false, "Element #${action.elementId} not found", mutatesScreen = false)
                val ok = gestures.tap(el.centerX.toFloat(), el.centerY.toFloat(), longPress = false)
                ActionOutcome(ok, if (ok) "Tapped #${el.id} ${el.label}" else "Tap failed")
            }
            is AgentAction.TapPoint -> {
                val (px, py) = CoordinateMapper.norm1000ToScreen(
                    action.normX,
                    action.normY,
                    screenBounds.width(),
                    screenBounds.height(),
                )
                val ok = gestures.tap(px, py, longPress = action.longPress)
                ActionOutcome(ok, if (ok) "Tapped (${action.normX.toInt()},${action.normY.toInt()})" else "Tap failed")
            }
            is AgentAction.Swipe -> {
                val (sx, sy) = CoordinateMapper.norm1000ToScreen(action.fromX, action.fromY, screenBounds.width(), screenBounds.height())
                val (ex, ey) = CoordinateMapper.norm1000ToScreen(action.toX, action.toY, screenBounds.width(), screenBounds.height())
                val repeats = action.count.coerceIn(1, 10)
                var done = 0
                for (i in 0 until repeats) {
                    if (cancelled.get()) {
                        return ActionOutcome(false, "Cancelled after $done/$repeats scrolls", mutatesScreen = done > 0)
                    }
                    val preRev = service.currentUiRevision()
                    val ok = gestures.swipe(sx, sy, ex, ey, action.durationMs)
                    if (!ok) {
                        return ActionOutcome(done > 0, if (done > 0) "Scrolled $done/$repeats times" else "Swipe failed", mutatesScreen = done > 0)
                    }
                    done++
                    if (i < repeats - 1) {
                        // Let RecyclerView / feed settle cleanly between consecutive flings.
                        service.awaitUiSettle(sinceRevision = preRev, minSettleMs = 150L, maxWaitMs = 340L)
                    }
                }
                val detail = if (repeats > 1) "Scrolled $done/$repeats times" else "Swiped"
                ActionOutcome(true, detail, mutatesScreen = true)
            }
            is AgentAction.TypeText -> {
                val win = target ?: return ActionOutcome(false, "No editable target window", mutatesScreen = false)
                val ok = SafeTextEditor.typeText(service, win, action.text, pressEnter = action.pressEnter)
                ActionOutcome(ok, if (ok) "Typed text" else "No focused non-sensitive text field")
            }
            is AgentAction.PressKey -> handlePressKey(action.key, target)
            is AgentAction.Highlight -> {
                val (px, py) = CoordinateMapper.norm1000ToScreen(action.normX, action.normY, screenBounds.width(), screenBounds.height())
                main.post { overlay.highlight(px, py, label = action.label) }
                ActionOutcome(true, "Highlighted", mutatesScreen = false)
            }
            is AgentAction.ShowAnswer -> {
                main.post { overlay.showAnswer(action.title, action.text) }
                ActionOutcome(true, action.text, mutatesScreen = false)
            }
            is AgentAction.Wait -> {
                delay(action.ms)
                ActionOutcome(true, "Waited ${action.ms}ms", mutatesScreen = false)
            }
            is AgentAction.Say -> {
                announce(action.message)
                if (config.speakReplies) onSpeak(action.message)
                ActionOutcome(true, action.message, mutatesScreen = false)
            }
            is AgentAction.Done -> {
                announce(action.summary)
                if (config.speakReplies) onSpeak(action.summary)
                ActionOutcome(true, action.summary, terminal = true, mutatesScreen = false)
            }
        }
    }

    private suspend fun executeTapAndType(action: AgentAction.TapAndType): ActionOutcome {
        val currentTarget = service.currentTarget()
        val elements = latestElements.ifEmpty { refreshUiElements() }
        val genericHints = setOf("input", "search", "field", "text")
        val el = AppLauncher.findBestElement(action.label, elements)
            ?: AppLauncher.findBestElement(action.label, refreshUiElements())
            ?: (if (action.label.lowercase() in genericHints) {
                latestElements.firstOrNull { it.editable && it.focused }
                    ?: latestElements.firstOrNull { it.editable }
            } else null)
            ?: return ActionOutcome(false, "No visible control matching \"${action.label}\"", mutatesScreen = false)

        // Safety gate step 1: check target control before tapping.
        val tapVerdict = OnDeviceSafetyGate.evaluate(
            actionType = "find_and_tap",
            targetPackage = currentTarget?.appPackage,
            targetLabel = el.label,
            confirmationsEnabled = config.confirmationsEnabled,
        )
        if (!enforceVerdict(tapVerdict, "Tap \"${el.label}\"")) {
            return ActionOutcome(false, "Blocked or declined: ${tapVerdict.reason}", mutatesScreen = false)
        }

        val preRev = service.currentUiRevision()
        if (!gestures.tap(el.centerX.toFloat(), el.centerY.toFloat(), longPress = false)) {
            return ActionOutcome(false, "Failed to tap \"${el.label}\"")
        }
        service.awaitUiSettle(sinceRevision = preRev, minSettleMs = 80L, maxWaitMs = 280L)

        // Safety gate step 2: check text payload before typing.
        val postTarget = service.currentTarget()
            ?: return ActionOutcome(false, "No editable target window after tapping \"${el.label}\"")
        val typeVerdict = OnDeviceSafetyGate.evaluate(
            actionType = "type_text",
            targetPackage = postTarget.appPackage,
            typedText = action.text,
            confirmationsEnabled = config.confirmationsEnabled,
        )
        if (!enforceVerdict(typeVerdict, "Type \"${action.text.take(40)}\"")) {
            return ActionOutcome(false, "Blocked or declined: ${typeVerdict.reason}", mutatesScreen = false)
        }
        val typed = SafeTextEditor.typeText(service, postTarget, action.text, pressEnter = action.pressEnter)
        return ActionOutcome(
            typed,
            if (typed) "Tapped \"${el.label}\" and typed text" else "Could not type into \"${el.label}\"",
        )
    }

    private suspend fun executeSearchInApp(action: AgentAction.SearchInApp): ActionOutcome {
        if (action.app.isNotBlank()) {
            AppLauncher.buildAppSearchDeepLink(action.app, action.query)?.let { spec ->
                val (ok, detail) = AppLauncher.openDeepLink(service, spec)
                return ActionOutcome(ok, detail, mutatesScreen = ok)
            }
            val preRev = service.currentUiRevision()
            val prePkg = service.currentTarget()?.appPackage
            val (opened, openDetail) = AppLauncher.openApp(service, action.app)
            if (!opened) return ActionOutcome(false, openDetail, mutatesScreen = false)
            service.awaitUiSettle(
                sinceRevision = preRev,
                expectPackageChangeFrom = prePkg,
                minSettleMs = 150L,
                maxWaitMs = 950L,
            )
        }

        val elements = refreshUiElements()
        val searchCtrl = AppLauncher.findSearchControl(elements)
            ?: return ActionOutcome(
                false,
                if (action.app.isNotBlank()) "Opened ${action.app} but could not locate Search bar" else "Could not locate Search bar on screen",
            )

        val currentTarget = service.currentTarget()
        val typeVerdict = OnDeviceSafetyGate.evaluate(
            actionType = "type_text",
            targetPackage = currentTarget?.appPackage,
            typedText = action.query,
            confirmationsEnabled = config.confirmationsEnabled,
        )
        if (!enforceVerdict(typeVerdict, "Search \"${action.query.take(40)}\"")) {
            return ActionOutcome(false, "Blocked or declined: ${typeVerdict.reason}", mutatesScreen = false)
        }

        val tapRev = service.currentUiRevision()
        if (!gestures.tap(searchCtrl.centerX.toFloat(), searchCtrl.centerY.toFloat(), longPress = false)) {
            return ActionOutcome(false, "Failed to tap Search control")
        }
        service.awaitUiSettle(sinceRevision = tapRev, minSettleMs = 80L, maxWaitMs = 300L)

        var target = service.currentTarget()
            ?: return ActionOutcome(false, "Lost active window after tapping Search")
        if (SafeTextEditor.typeText(service, target, action.query, pressEnter = true)) {
            return ActionOutcome(true, "Searched for \"${action.query}\"")
        }
        // Tapping a Search icon often reveals a separate editable input; retry once on it.
        val refreshed = refreshUiElements()
        val editNode = refreshed.firstOrNull { it.editable && it.focused }
            ?: refreshed.firstOrNull { it.editable }
            ?: return ActionOutcome(false, "Tapped Search but no editable field appeared")
        val retryRev = service.currentUiRevision()
        gestures.tap(editNode.centerX.toFloat(), editNode.centerY.toFloat(), longPress = false)
        service.awaitUiSettle(sinceRevision = retryRev, minSettleMs = 70L, maxWaitMs = 260L)
        target = service.currentTarget()
            ?: return ActionOutcome(false, "Lost active window after focusing search input")
        val ok = SafeTextEditor.typeText(service, target, action.query, pressEnter = true)
        return ActionOutcome(ok, if (ok) "Searched for \"${action.query}\"" else "Could not submit search query")
    }

    private suspend fun executeScrollToText(action: AgentAction.ScrollToText): ActionOutcome {
        val (fx, fy, tx, ty) = when (action.direction.lowercase()) {
            "up" -> listOf(500.0, 260.0, 500.0, 740.0)
            "left" -> listOf(800.0, 500.0, 200.0, 500.0)
            "right" -> listOf(200.0, 500.0, 800.0, 500.0)
            else -> listOf(500.0, 740.0, 500.0, 260.0)
        }
        val (sx, sy) = CoordinateMapper.norm1000ToScreen(fx, fy, screenBounds.width(), screenBounds.height())
        val (ex, ey) = CoordinateMapper.norm1000ToScreen(tx, ty, screenBounds.width(), screenBounds.height())
        for (attempt in 0..action.maxSwipes) {
            if (cancelled.get()) return ActionOutcome(false, "Cancelled", mutatesScreen = false)
            val elements = refreshUiElements()
            val found = AppLauncher.findBestElement(action.label, elements)
            if (found != null) {
                return if (!action.tapWhenFound) {
                    ActionOutcome(true, "Found \"${found.label}\" (#${found.id})", mutatesScreen = false)
                } else {
                    executeAction(AgentAction.FindAndTap(found.label))
                }
            }
            if (attempt < action.maxSwipes) {
                val preRev = service.currentUiRevision()
                gestures.swipe(sx, sy, ex, ey, 200L)
                service.awaitUiSettle(sinceRevision = preRev, minSettleMs = 65L, maxWaitMs = 260L)
            }
        }
        return ActionOutcome(false, "Could not find \"${action.label}\" after ${action.maxSwipes} swipes")
    }

    private suspend fun executeRunSteps(action: AgentAction.RunSteps): ActionOutcome {
        val summary = mutableListOf<String>()
        var mutated = false
        for (step in action.steps.take(4)) {
            if (cancelled.get()) return ActionOutcome(false, "Cancelled", mutatesScreen = mutated)
            if (step is AgentAction.RunSteps) continue
            val preRev = service.currentUiRevision()
            val prePkg = service.currentTarget()?.appPackage
            val res = executeAction(step)
            summary += "${step.typeName}:${if (res.ok) "ok" else "fail"}"
            if (res.mutatesScreen) mutated = true
            if (res.terminal) {
                return ActionOutcome(res.ok, res.detail, terminal = true, mutatesScreen = mutated)
            }
            if (!res.ok) {
                return ActionOutcome(false, "${res.detail} [after ${summary.joinToString(", ")}]", mutatesScreen = mutated)
            }
            if (res.mutatesScreen) {
                val appSwitch = expectsAppSwitch(step)
                service.awaitUiSettle(
                    sinceRevision = preRev,
                    expectPackageChangeFrom = if (appSwitch) prePkg else null,
                    minSettleMs = 60L,
                    maxWaitMs = if (appSwitch) 750L else 240L,
                )
            }
        }
        return ActionOutcome(true, "Completed ${summary.joinToString(", ")}", mutatesScreen = mutated)
    }

    private suspend fun enforceVerdict(verdict: OnDeviceSafetyGate.Verdict, summary: String): Boolean =
        when (verdict.decision) {
            OnDeviceSafetyGate.Decision.DENY -> {
                announce("Blocked: ${verdict.reason}")
                false
            }
            OnDeviceSafetyGate.Decision.CONFIRM -> {
                val approved = overlay.confirm.ask(summary, verdict.reason)
                if (!approved || cancelled.get()) {
                    announce("Cancelled by user")
                    false
                } else {
                    true
                }
            }
            OnDeviceSafetyGate.Decision.ALLOW -> true
        }

    private fun handlePressKey(rawKey: String, target: ControlAccessibilityService.TargetWindow?): ActionOutcome {
        return when (rawKey.lowercase()) {
            "back", "esc", "escape" -> {
                val ok = service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                ActionOutcome(ok, "Pressed Back")
            }
            "home" -> {
                val ok = service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                ActionOutcome(ok, "Pressed Home")
            }
            "app_drawer", "spotlight" -> {
                val ok = runCatching {
                    val home = service.packageManager.resolveActivity(
                        Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
                        0,
                    )
                    val pkg = home?.activityInfo?.packageName ?: return@runCatching false
                    service.startActivity(
                        Intent(Intent.ACTION_ALL_APPS).setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                    true
                }.getOrDefault(false)
                ActionOutcome(ok, if (ok) "Opened app drawer" else "Could not open app drawer")
            }
            else -> {
                val win = target ?: return ActionOutcome(false, "No focused editor for key $rawKey", mutatesScreen = false)
                val ok = SafeTextEditor.pressKey(service, win, rawKey)
                ActionOutcome(ok, if (ok) "Pressed $rawKey" else "Key $rawKey not accepted")
            }
        }
    }

    private suspend fun waitForFrame(): ScreenCapturer.CapturedFrame? {
        repeat(20) {
            capturer.latestFrame()?.let { return it }
            delay(50L)
        }
        return capturer.latestFrame()
    }

    private fun findElementNearNormalized(normX: Double, normY: Double): UiElement? {
        val (px, py) = CoordinateMapper.norm1000ToScreen(normX, normY, screenBounds.width(), screenBounds.height())
        val x = px.toInt()
        val y = py.toInt()
        return latestElements.firstOrNull { x in it.left..it.right && y in it.top..it.bottom }
    }

    private fun describeAction(action: AgentAction, label: String?): String = when (action) {
        is AgentAction.FindAndTap -> "Tap \"${label?.ifBlank { action.label } ?: action.label}\""
        is AgentAction.TapElement -> "Tap ${label?.ifBlank { "#${action.elementId}" } ?: "#${action.elementId}"}"
        is AgentAction.TapPoint -> "Tap ${label ?: "(${action.normX.toInt()}, ${action.normY.toInt()})"}"
        is AgentAction.TypeText -> "Type \"${action.text.take(40)}\""
        is AgentAction.ListNotifications -> "Read active notifications"
        is AgentAction.ReplyNotification -> "Reply to '${action.target}': \"${action.message.take(60)}\""
        is AgentAction.DismissNotification -> "Dismiss notification '${action.target}'"
        else -> action.typeName
    }

    private fun announce(text: String) {
        main.post { overlay.announce(text) }
    }
}
