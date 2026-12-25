// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.wake

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Private on-device storage for Wake Word preferences, calibrated voiceprint embeddings,
 * and optional raw enrollment PCM clips (stored strictly under `filesDir/wake_profile/`).
 */
class WakeProfileStore(context: Context) {
    private val appCtx = context.applicationContext
    private val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val profileDir = File(appCtx.filesDir, "wake_profile")
    private val profileFile = File(profileDir, "profile.json")

    fun isWakeEnabled(): Boolean = prefs.getBoolean(KEY_ENABLED, false)

    fun setWakeEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun phraseName(): String =
        prefs.getString(KEY_PHRASE, DEFAULT_PHRASE).orEmpty().ifBlank { DEFAULT_PHRASE }

    fun setPhraseName(phrase: String) {
        prefs.edit().putString(KEY_PHRASE, phrase.trim().ifEmpty { DEFAULT_PHRASE }).apply()
    }

    fun sensitivity(): VoiceprintMatcher.WakeSensitivity =
        VoiceprintMatcher.WakeSensitivity.fromId(prefs.getString(KEY_SENSITIVITY, null))

    fun setSensitivity(sensitivity: VoiceprintMatcher.WakeSensitivity) {
        prefs.edit().putString(KEY_SENSITIVITY, sensitivity.id).apply()
    }

    fun isVoiceMatchOnly(): Boolean = prefs.getBoolean(KEY_VOICE_MATCH_ONLY, true)

    fun setVoiceMatchOnly(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_VOICE_MATCH_ONLY, enabled).apply()
    }

    fun isChimeEnabled(): Boolean = prefs.getBoolean(KEY_CHIME_ENABLED, true)

    fun setChimeEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_CHIME_ENABLED, enabled).apply()
    }

    fun hasEnrolledProfile(): Boolean = profileFile.exists() && profileFile.length() > 0L

    fun saveProfile(profile: VoiceprintMatcher.CalibratedProfile, pcmClips: List<ShortArray> = emptyList()) {
        if (!profileDir.exists()) profileDir.mkdirs()
        val json = JSONObject()
            .put("phraseName", profile.phraseName)
            .put("dtwThreshold", profile.dtwThreshold.toDouble())
            .put("phonemeDtwThreshold", profile.phonemeDtwThreshold.toDouble())
            .put("speakerThreshold", profile.speakerThreshold.toDouble())
            .put("consistencyScore", profile.consistencyScore.toDouble())
            .put("minFrames", profile.minFrames)
            .put("maxFrames", profile.maxFrames)
            .put("masterSpeakerCentroid", encodeFloatArray(profile.masterSpeakerCentroid))
            .put("templates", encodeTemplates(profile.templates))
            .put("negativeTemplates", encodeTemplates(profile.negativeTemplates.takeLast(MAX_NEGATIVES)))
        profileFile.writeText(json.toString())
        setPhraseName(profile.phraseName)

        // Retain raw enrollment clips locally so future model upgrades can re-embed cleanly.
        pcmClips.forEachIndexed { idx, clip ->
            runCatching {
                val bb = ByteBuffer.allocate(clip.size * 2).order(ByteOrder.LITTLE_ENDIAN)
                clip.forEach { bb.putShort(it) }
                File(profileDir, "sample_$idx.pcm").writeBytes(bb.array())
            }
        }
    }

    fun loadProfile(): VoiceprintMatcher.CalibratedProfile? {
        if (!hasEnrolledProfile()) return null
        return runCatching {
            val obj = JSONObject(profileFile.readText())
            val templates = decodeTemplates(obj.getJSONArray("templates"))
            val negatives = obj.optJSONArray("negativeTemplates")?.let(::decodeTemplates).orEmpty()
            val hasPhoneme = obj.has("phonemeDtwThreshold")
            if (!hasPhoneme && templates.size >= 3) {
                // Seamlessly upgrade legacy v1 profiles with speaker-removed phoneme calibration.
                val upgraded = VoiceprintMatcher.calibrate(
                    phraseName = obj.optString("phraseName", DEFAULT_PHRASE),
                    samples = templates,
                    existingNegatives = negatives,
                ).getOrNull()
                if (upgraded != null) {
                    saveProfile(upgraded)
                    return@runCatching upgraded
                }
            }
            VoiceprintMatcher.CalibratedProfile(
                phraseName = obj.optString("phraseName", DEFAULT_PHRASE),
                templates = templates,
                masterSpeakerCentroid = decodeFloatArray(obj.getJSONArray("masterSpeakerCentroid")),
                dtwThreshold = obj.optDouble("dtwThreshold", 0.22).toFloat(),
                speakerThreshold = obj.optDouble("speakerThreshold", 0.68).toFloat(),
                consistencyScore = obj.optDouble("consistencyScore", 80.0).toFloat(),
                minFrames = obj.optInt("minFrames", 1),
                maxFrames = obj.optInt("maxFrames", 16),
                phonemeDtwThreshold = obj.optDouble("phonemeDtwThreshold", 0.24).toFloat(),
                negativeTemplates = negatives,
            )
        }.getOrNull()
    }

    fun addNegativeTemplate(template: VoiceprintMatcher.EnrolledTemplate): Int {
        val current = loadProfile() ?: return 0
        val next = (current.negativeTemplates + template).takeLast(MAX_NEGATIVES)
        saveProfile(current.copy(negativeTemplates = next))
        return next.size
    }

    fun clearNegativeTemplates() {
        val current = loadProfile() ?: return
        saveProfile(current.copy(negativeTemplates = emptyList()))
    }

    private fun encodeTemplates(list: List<VoiceprintMatcher.EnrolledTemplate>): JSONArray = JSONArray().apply {
        list.forEach { t ->
            put(
                JSONObject()
                    .put("durationMs", t.durationMs)
                    .put("speakerCentroid", encodeFloatArray(t.speakerCentroid))
                    .put(
                        "frames",
                        JSONArray().apply {
                            t.frames.forEach { f -> put(encodeFloatArray(f)) }
                        },
                    ),
            )
        }
    }

    private fun decodeTemplates(arr: JSONArray): List<VoiceprintMatcher.EnrolledTemplate> {
        val out = ArrayList<VoiceprintMatcher.EnrolledTemplate>(arr.length())
        for (i in 0 until arr.length()) {
            val tObj = arr.getJSONObject(i)
            val framesArr = tObj.getJSONArray("frames")
            val frames = ArrayList<FloatArray>(framesArr.length())
            for (j in 0 until framesArr.length()) {
                frames += decodeFloatArray(framesArr.getJSONArray(j))
            }
            out += VoiceprintMatcher.EnrolledTemplate(
                frames = frames,
                speakerCentroid = decodeFloatArray(tObj.getJSONArray("speakerCentroid")),
                durationMs = tObj.optInt("durationMs", 1000),
            )
        }
        return out
    }

    fun clearProfile() {
        setWakeEnabled(false)
        if (profileDir.exists()) {
            runCatching { profileDir.deleteRecursively() }
        }
    }

    private fun encodeFloatArray(arr: FloatArray): JSONArray = JSONArray().apply {
        for (v in arr) {
            // Round to 5 decimals to keep profile.json tiny and readable.
            put(Math.round(v * 100000.0) / 100000.0)
        }
    }

    private fun decodeFloatArray(arr: JSONArray): FloatArray = FloatArray(arr.length()) { i ->
        arr.optDouble(i, 0.0).toFloat()
    }

    companion object {
        const val DEFAULT_PHRASE = "Hey HandsOff"
        const val MAX_NEGATIVES = 12
        private const val PREFS_NAME = "handsoff_wake_prefs"
        private const val KEY_ENABLED = "wake_enabled"
        private const val KEY_PHRASE = "wake_phrase"
        private const val KEY_SENSITIVITY = "wake_sensitivity"
        private const val KEY_VOICE_MATCH_ONLY = "voice_match_only"
        private const val KEY_CHIME_ENABLED = "wake_chime_enabled"
    }
}
