// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.copilot

/**
 * Pure models shared across HandsOff's Spotlight Command Bar and 1-Tap Screen Copilot.
 */
enum class CopilotAction(val id: String) {
    SUMMARIZE("summarize"),
    TRANSLATE("translate"),
    DRAFT_REPLY("draft_reply"),
    EXTRACT_DATA("extract_data"),
    CUSTOM("custom"),
}

enum class ReplyTone(val id: String) {
    FRIENDLY("friendly"),
    PROFESSIONAL("professional"),
    SHORT("short"),
}

enum class EntityType(val id: String) {
    PHONE("phone"),
    EMAIL("email"),
    URL("url"),
    DATE_TIME("date_time"),
}

data class ExtractedEntity(
    val type: EntityType,
    val value: String,
)

data class ExtractedField(
    val label: String,
    val value: String,
    val isUrl: Boolean = false,
)

data class ScreenSnapshot(
    val packageName: String = "",
    val appLabel: String = "",
    val readableText: String = "",
    val uiSummary: String = "",
    val hasEditableField: Boolean = false,
    val blockedBySafety: Boolean = false,
    val capturedAtMs: Long = 0L,
    val preCapturedJpeg: ByteArray? = null,
) {
    fun hasScreenContext(): Boolean =
        !blockedBySafety && (readableText.isNotBlank() || uiSummary.isNotBlank() || (preCapturedJpeg != null && preCapturedJpeg.isNotEmpty()))

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ScreenSnapshot) return false
        return packageName == other.packageName &&
            appLabel == other.appLabel &&
            readableText == other.readableText &&
            uiSummary == other.uiSummary &&
            hasEditableField == other.hasEditableField &&
            blockedBySafety == other.blockedBySafety &&
            capturedAtMs == other.capturedAtMs &&
            preCapturedJpeg.contentEquals(other.preCapturedJpeg)
    }

    override fun hashCode(): Int {
        var result = packageName.hashCode()
        result = 31 * result + appLabel.hashCode()
        result = 31 * result + readableText.hashCode()
        result = 31 * result + uiSummary.hashCode()
        result = 31 * result + hasEditableField.hashCode()
        result = 31 * result + blockedBySafety.hashCode()
        result = 31 * result + capturedAtMs.hashCode()
        result = 31 * result + (preCapturedJpeg?.contentHashCode() ?: 0)
        return result
    }
}

data class CopilotTurn(
    val userPrompt: String,
    val assistantReply: String,
)

data class CopilotResult(
    val action: CopilotAction,
    val title: String,
    val body: String,
    val insertableText: String? = null,
    val entities: List<ExtractedEntity> = emptyList(),
    val usedVision: Boolean = false,
    val latencyMs: Long = 0L,
)
