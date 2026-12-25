// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.routines

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import com.balarakesh.handsoff.accessibility.CoordinateMapper
import com.balarakesh.handsoff.accessibility.UiTreeExtractor
import com.balarakesh.handsoff.agent.AgentAction
import com.balarakesh.handsoff.agent.AppLauncher
import com.balarakesh.handsoff.copilot.CopilotScreenReader
import com.balarakesh.handsoff.input.SafeTextEditor
import com.balarakesh.handsoff.input.SystemGuards
import com.balarakesh.handsoff.providers.ProviderConfig
import com.balarakesh.handsoff.providers.ProviderStore
import com.balarakesh.handsoff.providers.SessionMode
import com.balarakesh.handsoff.providers.VisionProviderFactory
import com.balarakesh.handsoff.service.ControlAccessibilityService
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * 4-Tier Demonstration Replayer:
 * - Tiers 1–3 (0 tokens, offline, < 1s): Exact ID → Fuzzy multi-attribute → Spatial proximity.
 * - Tier 4 (AI Self-Healing Fallback): Invoked ONLY when Tiers 1–3 fail (popup/ad/UI change);
 *   persists the healed selector back into SQLite so the next replay is 0-token offline again.
 */
object DemonstrationReplayer {
    private const val MAX_POLL_MS = 1_500L
    private const val POLL_INTERVAL_MS = 120L
    private const val MAX_NODES = 380

    data class RoutineContext(
        val routineName: String = "",
        val stepIndex: Int = 0,
        val totalSteps: Int = 1,
        val nextStepHint: String = "",
    )

    data class StepOutcome(
        val ok: Boolean,
        val detail: String,
        val healedStep: RoutineStep? = null,
    )

    suspend fun executeStep(
        context: Context,
        step: RoutineStep,
        routineCtx: RoutineContext = RoutineContext(),
    ): StepOutcome {
        val service = ControlAccessibilityService.instance
            ?: return StepOutcome(false, "Enable HandsOff Controls to replay UI steps")
        val selector = step.selector ?: UiSelector(
            packageName = step.arg2,
            text = if (step.type == RoutineStepType.TAP_UI) step.arg1 else "",
        )

        // Ensure target app window is foreground when recorded in a specific package.
        if (selector.packageName.isNotBlank() && SystemGuards.isBlockedPackage(selector.packageName)) {
            return StepOutcome(false, "Blocked protected app (${selector.packageName})")
        }

        val deadline = System.currentTimeMillis() + MAX_POLL_MS
        while (System.currentTimeMillis() <= deadline) {
            val root = service.currentRootNode()
            val pkg = root?.packageName?.toString().orEmpty()
            if (root != null && !SystemGuards.isBlockedPackage(pkg)) {
                val (candidates, nodes) = collectCandidates(service, root)
                val match = UiSelectorMatcher.matchBest(
                    selector = selector,
                    candidates = candidates,
                    requireEditable = step.type == RoutineStepType.TYPE_UI,
                    requireScrollable = step.type == RoutineStepType.SCROLL_UI,
                )
                if (match != null) {
                    val node = nodes[match.candidate.index]
                    val executed = performOnNode(service, pkg, step, node, match.candidate)
                    if (executed) {
                        val tierTag = when (match.tier) {
                            UiSelectorMatcher.MatchTier.TIER1_EXACT_ID -> "id"
                            UiSelectorMatcher.MatchTier.TIER2_FUZZY_ATTR -> "fuzzy"
                            UiSelectorMatcher.MatchTier.TIER3_SPATIAL -> "near"
                        }
                        return StepOutcome(true, "${step.describe(false)} [$tierTag]")
                    }
                }
            }
            delay(POLL_INTERVAL_MS)
        }

        // Scroll fallback via normalized swipe even without a matched scrollable node.
        if (step.type == RoutineStepType.SCROLL_UI) {
            val isUp = step.arg1.equals("up", true) || step.arg1.equals("backward", true)
            val swiped = dispatchSwipe(service, up = isUp)
            return StepOutcome(swiped, if (swiped) "Scrolled ${step.arg1} [gesture]" else "Scroll failed")
        }

        // Tier 4: AI Self-Healing Fallback (only when offline Tiers 1–3 fail!)
        return attemptSelfHealing(context, service, step, selector, routineCtx)
    }

    private suspend fun performOnNode(
        service: ControlAccessibilityService,
        pkg: String,
        step: RoutineStep,
        node: AccessibilityNodeInfo,
        candidate: UiSelectorMatcher.UiNodeCandidate,
    ): Boolean {
        val metrics = service.resources.displayMetrics
        return when (step.type) {
            RoutineStepType.TAP_UI -> {
                val clicked = runCatching {
                    val clickable = findClickableAncestor(node)
                    clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                }.getOrDefault(false)
                if (clicked) return true
                if (candidate.normX in 0..1000 && candidate.normY in 0..1000) {
                    val (px, py) = CoordinateMapper.norm1000ToScreen(
                        candidate.normX.toDouble(),
                        candidate.normY.toDouble(),
                        metrics.widthPixels,
                        metrics.heightPixels,
                    )
                    dispatchTap(service, px, py)
                } else {
                    false
                }
            }
            RoutineStepType.TYPE_UI -> {
                if (node.isPassword || SystemGuards.isSensitiveInputType(node.inputType)) return false
                runCatching { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
                runCatching { node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
                delay(120L)
                val target = ControlAccessibilityService.TargetWindow(
                    windowId = node.windowId,
                    appPackage = pkg,
                    inputType = node.inputType,
                )
                if (SafeTextEditor.typeText(service, target, step.arg1, pressEnter = false)) {
                    return true
                }
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, step.arg1)
                }
                runCatching { node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) }.getOrDefault(false)
            }
            RoutineStepType.SCROLL_UI -> {
                val isUp = step.arg1.equals("up", true) || step.arg1.equals("backward", true)
                val action = if (isUp) {
                    AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                } else {
                    AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                }
                val scrolled = runCatching { node.performAction(action) }.getOrDefault(false)
                scrolled || dispatchSwipe(service, up = isUp)
            }
            else -> false
        }
    }

    private suspend fun attemptSelfHealing(
        context: Context,
        service: ControlAccessibilityService,
        step: RoutineStep,
        selector: UiSelector,
        routineCtx: RoutineContext,
    ): StepOutcome {
        val cfg = runCatching { ProviderStore(context).load() }.getOrNull()
            ?: return StepOutcome(false, "Step not found (no AI provider)")
        val healCfg = resolveHealConfig(cfg)
            ?: return StepOutcome(false, "Step not found (${selector.displayLabel()})")

        val root = service.currentRootNode() ?: return StepOutcome(false, "No active window to heal")
        val pkg = root.packageName?.toString().orEmpty()
        if (SystemGuards.isBlockedPackage(pkg)) {
            return StepOutcome(false, "Self-healing skipped on protected app")
        }

        val metrics = service.resources.displayMetrics
        val elements = UiTreeExtractor.extract(root, metrics.widthPixels, metrics.heightPixels)
        val table = UiTreeExtractor.formatTable(elements, metrics.widthPixels, metrics.heightPixels)
        val jpeg = CopilotScreenReader.captureOneShotJpeg(service)

        val sysPrompt = buildString {
            appendLine("You are HandsOff Self-Healing Engine for Android routines.")
            appendLine("A recorded UI step failed because of an unexpected popup/ad or a renamed/moved button.")
            appendLine("Respond with valid JSON matching: {\"thought\":\"short\",\"actions\":[...]}.")
            appendLine("Return 1 action to dismiss an obstacle or perform the intended step.")
            appendLine("Prefer tap_element(id) or find_and_tap(label) or tap(x,y) on the 0..1000 grid or press_key(back).")
        }
        val userPrompt = buildString {
            if (routineCtx.routineName.isNotBlank()) {
                appendLine("Routine: ${routineCtx.routineName} (step ${routineCtx.stepIndex + 1}/${routineCtx.totalSteps})")
            }
            if (routineCtx.nextStepHint.isNotBlank()) {
                appendLine("Upcoming step: ${routineCtx.nextStepHint}")
            }
            appendLine("App: $pkg")
            appendLine("Expected step: ${step.describe(false)}")
            appendLine("Recorded selector: id=${selector.resourceId}, text=${selector.text}, desc=${selector.contentDesc}, parent=${selector.parentHint}, pos=(${selector.normX},${selector.normY})")
            appendLine("Current UI elements:")
            appendLine(table.take(3_000))
        }

        val plan = runCatching {
            VisionProviderFactory.createResilient(healCfg).planStep(sysPrompt, userPrompt, jpeg)
        }.onFailure { err ->
            Log.w("HandsOff", "Self-healing call failed", err)
        }.getOrNull() ?: return StepOutcome(false, "Self-healing failed (${selector.displayLabel()})")

        val recovery = plan.actions.firstOrNull()
            ?: return StepOutcome(false, "Self-healing returned no recovery action")

        var healedSelector: UiSelector? = null
        val ok = when (recovery) {
            is AgentAction.TapElement -> {
                val el = elements.firstOrNull { it.id == recovery.elementId }
                if (el != null) {
                    val (nx, ny) = CoordinateMapper.screenToNorm1000(el.centerX, el.centerY, metrics.widthPixels, metrics.heightPixels)
                    healedSelector = selector.copy(packageName = pkg, text = el.label, normX = nx, normY = ny)
                    dispatchTap(service, el.centerX.toFloat(), el.centerY.toFloat())
                } else {
                    false
                }
            }
            is AgentAction.FindAndTap -> {
                val el = AppLauncher.findBestElement(recovery.label, elements)
                if (el != null) {
                    val (nx, ny) = CoordinateMapper.screenToNorm1000(el.centerX, el.centerY, metrics.widthPixels, metrics.heightPixels)
                    healedSelector = selector.copy(packageName = pkg, text = el.label, normX = nx, normY = ny)
                    dispatchTap(service, el.centerX.toFloat(), el.centerY.toFloat())
                } else {
                    false
                }
            }
            is AgentAction.TapPoint -> {
                val (px, py) = CoordinateMapper.norm1000ToScreen(recovery.normX, recovery.normY, metrics.widthPixels, metrics.heightPixels)
                healedSelector = selector.copy(packageName = pkg, normX = recovery.normX.toInt(), normY = recovery.normY.toInt())
                dispatchTap(service, px, py)
            }
            is AgentAction.PressKey -> {
                if (recovery.key.equals("back", true)) {
                    service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                } else {
                    false
                }
            }
            is AgentAction.TypeText -> {
                val target = ControlAccessibilityService.TargetWindow(root.windowId, pkg)
                SafeTextEditor.typeText(service, target, recovery.text, recovery.pressEnter)
            }
            is AgentAction.Swipe -> {
                dispatchSwipe(service, up = recovery.toY > recovery.fromY)
            }
            else -> false
        }

        if (!ok) return StepOutcome(false, "Self-healing could not complete step")
        val healedStep = if (healedSelector != null && step.type == RoutineStepType.TAP_UI) {
            step.copy(arg1 = healedSelector.displayLabel(), arg2 = pkg, selector = healedSelector)
        } else {
            null
        }
        return StepOutcome(true, "${step.describe(false)} [AI healed]", healedStep = healedStep)
    }

    private fun resolveHealConfig(cfg: ProviderConfig): ProviderConfig? {
        if (cfg.validateForMode(SessionMode.SMART_VISION) == null) return cfg
        if (cfg.effectiveGeminiLiveKey().isNotBlank()) {
            return cfg.copy(
                providerType = com.balarakesh.handsoff.providers.ProviderType.GEMINI,
                baseUrl = com.balarakesh.handsoff.providers.ProviderType.GEMINI.defaultBaseUrl,
                visionModel = com.balarakesh.handsoff.providers.ProviderType.GEMINI.defaultVisionModel,
                apiKey = cfg.effectiveGeminiLiveKey(),
            )
        }
        return null
    }

    private fun collectCandidates(
        service: ControlAccessibilityService,
        root: AccessibilityNodeInfo,
    ): Pair<List<UiSelectorMatcher.UiNodeCandidate>, List<AccessibilityNodeInfo>> {
        val metrics = service.resources.displayMetrics
        val candidates = ArrayList<UiSelectorMatcher.UiNodeCandidate>(64)
        val nodes = ArrayList<AccessibilityNodeInfo>(64)
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0

        while (queue.isNotEmpty() && visited < MAX_NODES) {
            val node = queue.removeFirst()
            visited++
            if (!node.isVisibleToUser) continue
            if (node.isPassword || SystemGuards.isSensitiveInputType(node.inputType)) continue

            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            val (nx, ny) = if (bounds.width() > 2 && bounds.height() > 2 && metrics.widthPixels > 1 && metrics.heightPixels > 1) {
                CoordinateMapper.screenToNorm1000(bounds.centerX(), bounds.centerY(), metrics.widthPixels, metrics.heightPixels)
            } else {
                -1 to -1
            }
            val parent = runCatching { node.parent }.getOrNull()
            val parentHint = listOfNotNull(
                parent?.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() },
                parent?.text?.toString()?.trim()?.takeIf { it.isNotEmpty() },
                parent?.viewIdResourceName?.substringAfterLast('/')?.takeIf { it.isNotEmpty() },
            ).firstOrNull().orEmpty().take(48)

            val idx = nodes.size
            nodes += node
            candidates += UiSelectorMatcher.UiNodeCandidate(
                index = idx,
                resourceId = node.viewIdResourceName.orEmpty(),
                text = node.text?.toString()?.trim().orEmpty().take(64),
                contentDesc = node.contentDescription?.toString()?.trim().orEmpty().take(64),
                className = node.className?.toString().orEmpty(),
                parentHint = parentHint,
                normX = nx,
                normY = ny,
                clickable = node.isClickable || node.isCheckable,
                editable = node.isEditable,
                scrollable = node.isScrollable,
            )

            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        return candidates to nodes
    }

    private fun findClickableAncestor(node: AccessibilityNodeInfo): AccessibilityNodeInfo {
        var cur = node
        repeat(4) {
            if (cur.isClickable || cur.isCheckable) return cur
            val parent = runCatching { cur.parent }.getOrNull() ?: return cur
            cur = parent
        }
        return cur
    }

    private suspend fun dispatchTap(service: ControlAccessibilityService, x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 45L)
        return dispatchGestureAsync(service, stroke)
    }

    private suspend fun dispatchSwipe(service: ControlAccessibilityService, up: Boolean): Boolean {
        val m = service.resources.displayMetrics
        val cx = m.widthPixels * 0.5f
        val fromY = m.heightPixels * (if (up) 0.30f else 0.72f)
        val toY = m.heightPixels * (if (up) 0.72f else 0.28f)
        val path = Path().apply {
            moveTo(cx, fromY)
            lineTo(cx, toY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 260L)
        return dispatchGestureAsync(service, stroke)
    }

    private suspend fun dispatchGestureAsync(
        service: ControlAccessibilityService,
        stroke: GestureDescription.StrokeDescription,
    ): Boolean = withTimeoutOrNull(1_500L) {
        suspendCancellableCoroutine { cont ->
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            val callback = object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(description: GestureDescription?) {
                    if (cont.isActive) cont.resume(true)
                }
                override fun onCancelled(description: GestureDescription?) {
                    if (cont.isActive) cont.resume(false)
                }
            }
            Handler(Looper.getMainLooper()).post {
                val accepted = runCatching { service.dispatchGesture(gesture, callback, null) }.getOrDefault(false)
                if (!accepted && cont.isActive) cont.resume(false)
            }
        }
    } ?: false
}
