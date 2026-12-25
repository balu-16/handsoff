// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.input

import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import com.balarakesh.handsoff.service.ControlAccessibilityService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Inserts text and sends basic editing keys through the active Accessibility IME
 * bridge on Android 13+ (API 33+), falling back cleanly to `ACTION_SET_TEXT` and
 * `ACTION_IME_ENTER` on Android 11–12 (API 30–32). Never touches the clipboard and
 * strictly refuses password or sensitive fields.
 */
object SafeTextEditor {
    suspend fun typeText(
        service: ControlAccessibilityService,
        target: ControlAccessibilityService.TargetWindow,
        text: String,
        pressEnter: Boolean = false,
    ): Boolean = withContext(Dispatchers.Main) {
        if (text.isEmpty() || SystemGuards.isBlockedPackage(target.appPackage)) return@withContext false
        val root = service.currentRootNode() ?: return@withContext false
        val focused = findEditableNode(root) ?: return@withContext false
        if (isFieldSensitive(focused)) return@withContext false

        if (service.commitImeText(target, text, pressEnter)) {
            return@withContext true
        }

        val inserted = setViaAccessibilityAction(focused, text)
        if (inserted && pressEnter) {
            focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }
        inserted
    }

    fun pressKey(
        service: ControlAccessibilityService,
        target: ControlAccessibilityService.TargetWindow,
        rawKey: String,
    ): Boolean {
        if (SystemGuards.isBlockedPackage(target.appPackage)) return false
        val key = rawKey.trim().lowercase()
        if (service.performImeKey(target, key)) return true

        val root = service.currentRootNode() ?: return false
        val focused = findEditableNode(root) ?: return false
        if (isFieldSensitive(focused)) return false

        return when (key) {
            "enter", "return", "submit", "search" ->
                focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            "backspace", "delete" -> {
                val updated = computeBackspacedText(
                    existing = focused.text?.toString().orEmpty(),
                    isShowingHint = focused.isShowingHintText,
                ) ?: return false
                setExactText(focused, updated)
            }
            "space" -> setViaAccessibilityAction(focused, " ")
            else -> false
        }
    }

    internal fun computeAppendedText(existing: String, isShowingHint: Boolean, addition: String): String =
        if (isShowingHint || existing.isEmpty()) addition else "$existing$addition"

    internal fun computeBackspacedText(existing: String, isShowingHint: Boolean): String? {
        if (isShowingHint || existing.isEmpty()) return null
        val trimCount = if (existing.length >= 2 && Character.isLowSurrogate(existing.last())) 2 else 1
        return existing.dropLast(trimCount)
    }

    private fun findEditableNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val inputFocus = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (inputFocus != null && inputFocus.isEditable) return inputFocus
        if (root.isEditable && root.isFocused) return root
        return null
    }

    private fun isFieldSensitive(node: AccessibilityNodeInfo): Boolean =
        node.isPassword || SystemGuards.isSensitiveInputType(node.inputType)

    private fun setViaAccessibilityAction(node: AccessibilityNodeInfo, text: String): Boolean {
        val combined = computeAppendedText(
            existing = node.text?.toString().orEmpty(),
            isShowingHint = node.isShowingHintText,
            addition = text,
        )
        return setExactText(node, combined)
    }

    private fun setExactText(node: AccessibilityNodeInfo, value: String): Boolean {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }
}
