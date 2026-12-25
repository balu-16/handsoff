// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.accessibility

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import com.balarakesh.handsoff.input.SystemGuards

/**
 * Compact representation of an interactive/visible UI node on screen.
 * Password and sensitive fields are never exposed.
 */
data class UiElement(
    val id: Int,
    val role: String,
    val label: String,
    val centerX: Int,
    val centerY: Int,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val clickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    val focused: Boolean,
)

/**
 * Pure coordinate mapper converting normalized 0..1000 grids (used by Gemini
 * and vision models) into physical screen coordinates.
 */
object CoordinateMapper {
    const val GRID_SIZE = 1000

    fun norm1000ToScreen(normX: Double, normY: Double, screenWidth: Int, screenHeight: Int): Pair<Float, Float> {
        require(screenWidth > 0 && screenHeight > 0) { "Screen dimensions must be positive" }
        val cx = normX.coerceIn(0.0, GRID_SIZE.toDouble())
        val cy = normY.coerceIn(0.0, GRID_SIZE.toDouble())
        val px = ((cx / GRID_SIZE.toDouble()) * (screenWidth - 1)).toFloat()
        val py = ((cy / GRID_SIZE.toDouble()) * (screenHeight - 1)).toFloat()
        return px to py
    }

    fun screenToNorm1000(px: Int, py: Int, screenWidth: Int, screenHeight: Int): Pair<Int, Int> {
        if (screenWidth <= 1 || screenHeight <= 1) return 0 to 0
        val nx = ((px.toDouble() / (screenWidth - 1)) * GRID_SIZE).toInt().coerceIn(0, GRID_SIZE)
        val ny = ((py.toDouble() / (screenHeight - 1)) * GRID_SIZE).toInt().coerceIn(0, GRID_SIZE)
        return nx to ny
    }
}

/**
 * Walks an Android AccessibilityNodeInfo hierarchy and produces a numbered,
 * password-redacted element table (#1..#N) so vision models can target exact UI controls.
 */
object UiTreeExtractor {
    const val MAX_ELEMENTS = 60
    private const val MAX_VISITED_NODES = 400
    private val SEARCH_HINTS = listOf("search", "بحث", "ابحث", "url_bar", "query")
    private val VISUAL_HEAVY_KEYWORDS = listOf(
        "camera", "gallery", "photos", "youtube", "tiktok", "musically", "trill",
        "instagram", "netflix", "chrome", "firefox", "browser", "emmx", "maps",
        "webview", "game", "unity",
    )

    enum class TreeConfidence { HIGH, LOW }

    fun extract(root: AccessibilityNodeInfo?, screenWidth: Int, screenHeight: Int): List<UiElement> {
        if (root == null || screenWidth <= 0 || screenHeight <= 0) return emptyList()
        val out = mutableListOf<UiElement>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        var nextId = 1
        val rawCap = MAX_ELEMENTS * 2

        while (queue.isNotEmpty() && visited < MAX_VISITED_NODES && out.size < rawCap) {
            val node = queue.removeFirst()
            visited++

            if (!node.isVisibleToUser) continue
            // Never read or descend into password / sensitive fields.
            if (node.isPassword || SystemGuards.isSensitiveInputType(node.inputType)) continue

            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            val validBounds = bounds.width() > 4 && bounds.height() > 4 &&
                bounds.right > 0 && bounds.bottom > 0 &&
                bounds.left < screenWidth && bounds.top < screenHeight

            val rawLabel = extractLabel(node)
            val interactive = node.isClickable || node.isEditable || node.isScrollable || node.isCheckable

            if (validBounds && (interactive || rawLabel.isNotBlank())) {
                val role = shortRole(node.className?.toString().orEmpty())
                val clippedLeft = bounds.left.coerceIn(0, screenWidth - 1)
                val clippedTop = bounds.top.coerceIn(0, screenHeight - 1)
                val clippedRight = bounds.right.coerceIn(clippedLeft, screenWidth)
                val clippedBottom = bounds.bottom.coerceIn(clippedTop, screenHeight)
                val cx = (clippedLeft + clippedRight) / 2
                val cy = (clippedTop + clippedBottom) / 2

                // Deduplicate identical center+label items from nested containers.
                val duplicate = out.any {
                    it.label == rawLabel &&
                        kotlin.math.abs(it.centerX - cx) < 12 &&
                        kotlin.math.abs(it.centerY - cy) < 12
                }
                if (!duplicate && (interactive || rawLabel.length >= 2)) {
                    out += UiElement(
                        id = nextId++,
                        role = role,
                        label = rawLabel.take(80),
                        centerX = cx,
                        centerY = cy,
                        left = clippedLeft,
                        top = clippedTop,
                        right = clippedRight,
                        bottom = clippedBottom,
                        clickable = node.isClickable,
                        editable = node.isEditable,
                        scrollable = node.isScrollable,
                        focused = node.isFocused,
                    )
                }
            }

            for (i in 0 until node.childCount) {
                node.getChild(i)?.let(queue::addLast)
            }
        }
        return prioritize(out, MAX_ELEMENTS)
    }

    /**
     * Ranks interactive/search/editable nodes ahead of passive text labels so critical
     * controls never get truncated past [limit], then restores visual top-to-bottom order.
     */
    internal fun prioritize(elements: List<UiElement>, limit: Int = MAX_ELEMENTS): List<UiElement> {
        if (elements.isEmpty() || limit <= 0) return emptyList()
        val filtered = elements.filter { el ->
            el.clickable || el.editable || el.scrollable || el.label.isNotBlank()
        }
        val ranked = filtered
            .sortedByDescending { priorityScore(it) }
            .take(limit)
            .sortedWith(compareBy<UiElement>({ it.top }, { it.left }))
        return ranked.mapIndexed { idx, el -> el.copy(id = idx + 1) }
    }

    private fun priorityScore(el: UiElement): Int {
        var score = 0
        if (el.focused && el.editable) score += 110
        if (el.editable) score += 85
        val lower = el.label.lowercase()
        if (SEARCH_HINTS.any { it in lower }) score += 70
        if (el.clickable) score += 50
        if (el.scrollable) score += 20
        if (el.label.trim().length >= 2) score += 12
        return score
    }

    /** Estimates whether the Accessibility tree alone is rich enough for low-bandwidth Text-First mode. */
    fun assessConfidence(activePackage: String?, elements: List<UiElement>): TreeConfidence {
        val pkg = activePackage?.trim()?.lowercase().orEmpty()
        if (pkg.isEmpty() || VISUAL_HEAVY_KEYWORDS.any { it in pkg }) {
            return TreeConfidence.LOW
        }
        var interactiveLabeled = 0
        var totalLabeled = 0
        for (el in elements) {
            if (el.label.trim().length >= 2) {
                totalLabeled++
                if (el.clickable || el.editable) interactiveLabeled++
            }
        }
        return if (interactiveLabeled >= 5 && totalLabeled >= 6) {
            TreeConfidence.HIGH
        } else {
            TreeConfidence.LOW
        }
    }

    fun formatTable(elements: List<UiElement>, screenWidth: Int, screenHeight: Int): String {
        if (elements.isEmpty()) return "(no accessible elements available)"
        return buildString {
            for (el in elements) {
                val (nx, ny) = CoordinateMapper.screenToNorm1000(el.centerX, el.centerY, screenWidth, screenHeight)
                val flags = buildList {
                    if (el.clickable) add("click")
                    if (el.editable) add("edit")
                    if (el.scrollable) add("scroll")
                    if (el.focused) add("focused")
                }.joinToString(",")
                val safeLabel = sanitizeLabel(el.label)
                append("#${el.id} ${el.role}")
                if (safeLabel.isNotEmpty()) append(" \"$safeLabel\"")
                append(" @($nx,$ny)")
                if (flags.isNotEmpty()) append(" [$flags]")
                append('\n')
            }
        }.trimEnd()
    }

    fun sanitizeLabel(raw: String): String =
        raw.replace(Regex("[\\r\\n\\t]+"), " ")
            .replace("\"", "'")
            .trim()
            .take(80)

    fun shortRole(className: String): String {
        val simple = className.substringAfterLast('.').ifBlank { "View" }
        return when {
            simple.contains("EditText", ignoreCase = true) -> "Input"
            simple.contains("Button", ignoreCase = true) -> "Button"
            simple.contains("CheckBox", ignoreCase = true) -> "Checkbox"
            simple.contains("Switch", ignoreCase = true) -> "Switch"
            simple.contains("Image", ignoreCase = true) -> "Image"
            simple.contains("Text", ignoreCase = true) -> "Text"
            simple.contains("Recycler", ignoreCase = true) || simple.contains("Scroll", ignoreCase = true) -> "List"
            else -> simple
        }
    }

    private fun extractLabel(node: AccessibilityNodeInfo): String {
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val text = if (node.isShowingHintText) "" else node.text?.toString()?.trim().orEmpty()
        val hint = node.hintText?.toString()?.trim().orEmpty()
        val resId = node.viewIdResourceName?.substringAfterLast('/')?.trim().orEmpty()
        return when {
            text.isNotEmpty() && desc.isNotEmpty() && !desc.equals(text, ignoreCase = true) -> "$text ($desc)"
            text.isNotEmpty() -> text
            desc.isNotEmpty() -> desc
            hint.isNotEmpty() -> hint
            resId.isNotEmpty() -> resId
            else -> ""
        }
    }
}
