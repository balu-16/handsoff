// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.safety

import com.balarakesh.handsoff.input.SystemGuards
import java.text.Normalizer

/**
 * On-device multilingual safety gate (Arabic + English) enforced before every
 * agent action. Guarantees irreversible operations ask for explicit user
 * approval even when running free or local models.
 */
object OnDeviceSafetyGate {
    enum class Decision { ALLOW, CONFIRM, DENY }

    data class Verdict(
        val decision: Decision,
        val reason: String = "",
    )

    private val BACK_OUT_LABELS = Regex(
        "^(cancel|no|not now|close|back|dismiss|keep|إلغاء|الغاء|إغلاق|اغلاق|لا|رجوع)$",
        RegexOption.IGNORE_CASE,
    )

    private val RISKY_EN = Regex(
        "\\b(send|submit|post|publish|tweet|delete|remove|erase|trash|uninstall|format|" +
            "buy|purchase|pay|payment|checkout|place\\s+order|order\\s+now|transfer|wire|" +
            "password|passcode|credentials?|sign\\s*out|log\\s*out|unsubscribe|cancel\\s+subscription)\\b",
        RegexOption.IGNORE_CASE,
    )

    private val RISKY_AR = Regex(
        "(أرسل|ارسل|إرسال|ارسال|احذف|حذف|امسح|مسح|إزالة|ازالة|إلغاء التثبيت|الغاء التثبيت|" +
            "اشتر|شراء|ادفع|دفع|تحويل مالي|حوالة|تأكيد الطلب|تاكيد الطلب|كلمة المرور|كلمة السر|" +
            "تسجيل الخروج|إلغاء الاشتراك|الغاء الاشتراك|انشر|نشر)"
    )

    private val INVISIBLE_CHARS = Regex("[\\u00ad\\u200b-\\u200f\\u202a-\\u202e\\u2060-\\u206f\\ufeff]")

    fun normalize(text: String): String =
        INVISIBLE_CHARS.replace(Normalizer.normalize(text, Normalizer.Form.NFKC), "")
            .replace('_', ' ')
            .trim()

    fun isRiskyText(raw: String): Boolean {
        if (raw.isBlank()) return false
        val cleaned = normalize(raw)
        if (BACK_OUT_LABELS.matches(cleaned)) return false
        return RISKY_EN.containsMatchIn(cleaned) || RISKY_AR.containsMatchIn(cleaned)
    }

    fun evaluate(
        actionType: String,
        targetPackage: String?,
        targetLabel: String? = null,
        typedText: String? = null,
        confirmationsEnabled: Boolean = true,
    ): Verdict {
        if (targetPackage != null && SystemGuards.isBlockedPackage(targetPackage)) {
            return Verdict(Decision.DENY, "Blocked system security window: $targetPackage")
        }

        // Read-only / visual-only / direct navigation shortcuts never need confirmation.
        if (actionType in setOf(
                "say", "done", "wait", "highlight", "clear_ink", "show_answer",
                "press_back", "press_home", "open_app_drawer",
                "open_app", "list_installed_apps", "open_settings", "web_search", "open_url",
                "scroll_to_text", "search_in_app", "device_shortcut",
                "list_notifications", "dismiss_notification",
            )
        ) {
            return Verdict(Decision.ALLOW)
        }

        if (!confirmationsEnabled) return Verdict(Decision.ALLOW)

        if (actionType == "reply_notification") {
            return Verdict(Decision.CONFIRM, "Sending a direct notification reply")
        }

        if (!targetLabel.isNullOrBlank() && isRiskyText(targetLabel)) {
            return Verdict(Decision.CONFIRM, "Target control \"$targetLabel\" may trigger an irreversible action")
        }

        if (actionType == "type_text" && !typedText.isNullOrBlank()) {
            if (typedText.contains('\n')) {
                return Verdict(Decision.CONFIRM, "Text contains a newline which may submit a form or message")
            }
            if (isRiskyText(typedText) && typedText.lowercase().let {
                    it.contains("password") || it.contains("كلمة المرور") || it.contains("كلمة السر")
                }
            ) {
                return Verdict(Decision.CONFIRM, "Text appears to reference credentials")
            }
        }

        return Verdict(Decision.ALLOW)
    }
}
