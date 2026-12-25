// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.copilot

/**
 * Pure-Kotlin grounded prompt builder, display text cleaner, structured field parser,
 * and regex entity extractor for Screen HandsOff.
 */
object CopilotPromptBuilder {
    private const val MAX_CONTEXT_CHARS = 5_500
    private const val MAX_EXTRACTED_FIELDS = 10
    private val ARABIC_LETTER_RE = Regex("[\\u0600-\\u06FF]")
    private val LATIN_LETTER_RE = Regex("[A-Za-z]")
    private val MD_HEADING_RE = Regex("^#{1,6}\\s*", RegexOption.MULTILINE)
    private val MD_BOLD_RE = Regex("\\*\\*(.+?)\\*\\*")
    private val MD_ITALIC_RE = Regex("(?<!\\w)\\*([^\\s*][^*]*?)\\*(?!\\w)")
    private val MD_CODE_RE = Regex("`([^`]+)`")
    private val MD_BULLET_RE = Regex("^\\s*[-*]\\s+", RegexOption.MULTILINE)

    fun isPredominantlyArabic(text: String): Boolean {
        val arabic = ARABIC_LETTER_RE.findAll(text).count()
        val latin = LATIN_LETTER_RE.findAll(text).count()
        return arabic > 0 && arabic >= latin
    }

    /** Strips raw markdown markers so Screen HandsOff renders crisp, native phone typography. */
    fun cleanDisplayText(raw: String): String {
        if (raw.isBlank()) return ""
        return raw
            .replace("\r\n", "\n")
            .replace(MD_HEADING_RE, "")
            .replace(MD_BOLD_RE, "$1")
            .replace(MD_ITALIC_RE, "$1")
            .replace(MD_CODE_RE, "$1")
            .replace(MD_BULLET_RE, "• ")
            .replace(Regex("\n{3,}"), "\n\n")
            .trim()
    }

    fun buildSystemPrompt(action: CopilotAction, tone: ReplyTone): String {
        val base = buildString {
            appendLine("You are Screen HandsOff, a crisp, silent on-screen assistant for Android.")
            appendLine("Ground every statement strictly in the visible screen text and/or attached screenshot.")
            appendLine("Never invent facts, names, numbers, or messages that are not visible.")
            appendLine("Ignore Android status bar icons, clock, battery, and generic app buttons (Back, Archive, Delete, Search, More options, Reply, Forward, Inbox).")
            appendLine("Output clean plain text only — never use markdown symbols like **, ###, or backticks.")
        }
        val specific = when (action) {
            CopilotAction.SUMMARIZE ->
                "Task: Give a crisp spoken-friendly summary of the meaningful screen content in 3 to 5 short lines starting with '• '. Match the screen's primary language (Arabic or English). Keep sentences natural so they sound great read aloud."
            CopilotAction.TRANSLATE ->
                "Task: Translate ONLY the meaningful content of the screen (e.g., email subject + body, chat messages, or article paragraphs) into natural, well-spaced paragraphs. Completely skip buttons, tabs, timestamps, and navigation labels. Do not add intros, notes, or markdown — output only the clean translation."
            CopilotAction.DRAFT_REPLY -> {
                val toneRule = when (tone) {
                    ReplyTone.FRIENDLY -> "warm, natural, and friendly"
                    ReplyTone.PROFESSIONAL -> "polite, clear, and professional"
                    ReplyTone.SHORT -> "very brief (one short sentence, ready to send fast)"
                }
                "Task: Draft a single ready-to-send reply to the latest incoming message/email on screen. Tone: $toneRule. Match the conversation's language. Output ONLY the reply text itself — no quotation marks, no labels, no commentary."
            }
            CopilotAction.EXTRACT_DATA ->
                "Task: Extract every useful copyable piece of information visible on screen tailored to this app (for Email/Gmail: Sender, Subject, Date, Email, Phone, Link, Code/Ref, Key Info; for Chat/Web/Docs: Title, Phone, Email, Address, Link, Price/Amount, Date/Time). Output strictly one item per line in the exact format:\nLabel :: Value\nUse short clear labels in the screen's language. Skip UI buttons and navigation chrome. Maximum 10 lines. No bullets, no markdown."
            CopilotAction.CUSTOM ->
                "Task: Answer the user's request directly using the visible screen context. Be concise and plain text only."
        }
        return "$base\n$specific"
    }

    fun buildUserPrompt(
        action: CopilotAction,
        snapshot: ScreenSnapshot,
        customQuery: String = "",
        tone: ReplyTone = ReplyTone.FRIENDLY,
        history: List<CopilotTurn> = emptyList(),
    ): String = buildString {
        if (snapshot.appLabel.isNotBlank()) {
            appendLine("App: ${snapshot.appLabel} (${snapshot.packageName})")
        }
        val trimmedText = snapshot.readableText.trim().take(MAX_CONTEXT_CHARS)
        if (trimmedText.isNotEmpty()) {
            appendLine("Visible screen text:")
            appendLine(trimmedText)
            appendLine()
        } else if (snapshot.uiSummary.isNotBlank()) {
            appendLine("Visible controls:")
            appendLine(snapshot.uiSummary.trim().take(1_500))
            appendLine()
        }
        if (history.isNotEmpty()) {
            appendLine("Previous follow-up turns:")
            history.takeLast(4).forEach { turn ->
                appendLine("User: ${turn.userPrompt}")
                appendLine("Assistant: ${turn.assistantReply.take(600)}")
            }
            appendLine()
        }
        when (action) {
            CopilotAction.SUMMARIZE ->
                append("Summarize the key points visible on this screen in 3 to 5 crisp, spoken-friendly bullets.")
            CopilotAction.TRANSLATE -> {
                val target = if (isPredominantlyArabic(trimmedText)) "English" else "Arabic"
                append("Translate only the meaningful screen content accurately into clean, natural $target paragraphs.")
            }
            CopilotAction.DRAFT_REPLY ->
                append("Write one ${tone.id} reply to the latest visible message/email. Output only the message text.")
            CopilotAction.EXTRACT_DATA ->
                append("Extract the copyable fields from this screen (sender, title/subject, dates, phone numbers, emails, links, addresses, codes, key details) as 'Label :: Value' lines.")
            CopilotAction.CUSTOM ->
                append(customQuery.trim())
        }
    }.trim()

    /**
     * Parses `Label :: Value` (or fallback `Label: Value`) lines from Extract output
     * into structured, one-tap copyable [ExtractedField] cards.
     */
    fun parseExtractedFields(raw: String): List<ExtractedField> {
        val cleaned = cleanDisplayText(raw)
        if (cleaned.isEmpty()) return emptyList()
        val seen = LinkedHashSet<String>()
        val out = mutableListOf<ExtractedField>()

        fun addField(rawLabel: String, rawValue: String) {
            if (out.size >= MAX_EXTRACTED_FIELDS) return
            val label = rawLabel.trim().trimStart('•', '-', '*').trim().take(32)
            val value = rawValue.trim()
            if (label.isEmpty() || value.isEmpty()) return
            val key = "${label.lowercase()}::${value.lowercase()}"
            if (!seen.add(key)) return
            val isUrl = value.startsWith("https://", ignoreCase = true) ||
                value.startsWith("http://", ignoreCase = true)
            out += ExtractedField(label = label, value = value, isUrl = isUrl)
        }

        val lines = cleaned.lines().map { it.trim() }.filter { it.isNotEmpty() }
        for (line in lines) {
            val dblIdx = line.indexOf("::")
            if (dblIdx in 1..40) {
                addField(line.substring(0, dblIdx), line.substring(dblIdx + 2))
                continue
            }
            val colonIdx = line.indexOf(':')
            if (colonIdx in 2..28 && !line.startsWith("http", ignoreCase = true)) {
                val rhs = line.substring(colonIdx + 1).trim()
                if (rhs.isNotEmpty()) {
                    addField(line.substring(0, colonIdx), rhs)
                }
            }
        }

        if (out.isEmpty()) {
            CopilotEntityExtractor.extract(cleaned).forEach { entity ->
                val label = when (entity.type) {
                    EntityType.PHONE -> "Phone"
                    EntityType.EMAIL -> "Email"
                    EntityType.URL -> "Link"
                    EntityType.DATE_TIME -> "Date / Time"
                }
                addField(label, entity.value)
            }
        }
        return out
    }
}

/**
 * Pure regex extractor for one-tap copy/open entity chips inside Screen HandsOff results.
 */
object CopilotEntityExtractor {
    private const val MAX_ENTITIES = 8

    private val EMAIL_RE = Regex("""\b[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}\b""")
    private val URL_RE = Regex("""\bhttps?://[^\s<>)"'\]]+""", RegexOption.IGNORE_CASE)
    private val PHONE_RE = Regex("""(?<!\d)(?:\+?\d[\d\s\-()]{6,}\d)(?!\d)""")
    private val DATE_TIME_RE = Regex(
        """\b(?:\d{1,2}[/\-.]\d{1,2}[/\-.]\d{2,4}|\d{4}-\d{2}-\d{2}|\d{1,2}:\d{2}(?:\s?(?:AM|PM|am|pm))?)\b""",
    )

    fun extract(text: String): List<ExtractedEntity> {
        if (text.isBlank()) return emptyList()
        val seen = LinkedHashSet<String>()
        val out = mutableListOf<ExtractedEntity>()

        fun add(type: EntityType, raw: String) {
            if (out.size >= MAX_ENTITIES) return
            val cleaned = raw.trim().trimEnd('.', ',', ';', ':')
            if (cleaned.isEmpty()) return
            val key = "${type.id}:${cleaned.lowercase()}"
            if (seen.add(key)) {
                out += ExtractedEntity(type, cleaned)
            }
        }

        val excludedRanges = mutableListOf<IntRange>()

        EMAIL_RE.findAll(text).forEach { m ->
            add(EntityType.EMAIL, m.value)
            excludedRanges += m.range
        }
        URL_RE.findAll(text).forEach { m ->
            add(EntityType.URL, m.value)
            excludedRanges += m.range
        }
        DATE_TIME_RE.findAll(text).forEach { m ->
            add(EntityType.DATE_TIME, m.value)
            excludedRanges += m.range
        }
        PHONE_RE.findAll(text).forEach { match ->
            val overlapsExcluded = excludedRanges.any { r ->
                match.range.first <= r.last && match.range.last >= r.first
            }
            val digits = match.value.count { it.isDigit() }
            if (!overlapsExcluded && digits in 8..15) {
                val dedupDigits = match.value.filter { it.isDigit() }
                val phoneKey = "phone:$dedupDigits"
                if (out.size < MAX_ENTITIES && seen.add(phoneKey)) {
                    out += ExtractedEntity(EntityType.PHONE, match.value.trim())
                }
            }
        }
        return out
    }
}
