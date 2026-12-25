// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.providers

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties.BLOCK_MODE_GCM
import android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE
import android.security.keystore.KeyProperties.KEY_ALGORITHM_AES
import android.security.keystore.KeyProperties.PURPOSE_DECRYPT
import android.security.keystore.KeyProperties.PURPOSE_ENCRYPT
import android.util.Base64
import com.balarakesh.handsoff.accessibility.AccessibilityHealth
import java.security.Key
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypts API keys at rest with AES-256-GCM inside AndroidKeyStore.
 * Keys are never logged, never backed up, and never sent to unauthorized hosts.
 */
class KeyVault(context: Context) {
    private val prefs = context.getSharedPreferences("handsoff_vault", Context.MODE_PRIVATE)
    private val alias = "handsoff.vault.key"

    private fun secretKey(): Key {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return ks.getKey(alias, null) ?: KeyGenerator.getInstance(KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(alias, PURPOSE_ENCRYPT or PURPOSE_DECRYPT)
                    .setBlockModes(BLOCK_MODE_GCM)
                    .setEncryptionPaddings(ENCRYPTION_PADDING_NONE)
                    .build(),
            )
            generateKey()
        }
    }

    fun putKey(name: String, value: String) {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) {
            prefs.edit().remove(name).apply()
            return
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val payload = cipher.iv + cipher.doFinal(trimmed.toByteArray(Charsets.UTF_8))
        prefs.edit().putString(name, Base64.encodeToString(payload, Base64.NO_WRAP)).apply()
    }

    fun getKey(name: String): String {
        val encoded = prefs.getString(name, null) ?: return ""
        return runCatching {
            val raw = Base64.decode(encoded, Base64.NO_WRAP)
            if (raw.size <= 12) return ""
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, raw.copyOf(12)))
            String(cipher.doFinal(raw, 12, raw.size - 12), Charsets.UTF_8)
        }.getOrDefault("")
    }

    fun clearAll() {
        prefs.edit().clear().apply()
    }
}

/** Persists non-secret provider preferences alongside encrypted keys in KeyVault. */
class ProviderStore(context: Context) {
    private val prefs = context.getSharedPreferences("handsoff_settings", Context.MODE_PRIVATE)
    private val vault = KeyVault(context)

    fun load(): ProviderConfig {
        val type = ProviderType.fromId(prefs.getString("provider_type", ProviderType.GEMINI.id))
        val modeId = prefs.getString("session_mode", SessionMode.GEMINI_LIVE.id)
        val mode = SessionMode.entries.firstOrNull { it.id == modeId } ?: SessionMode.GEMINI_LIVE
        val activeKey = vault.getKey("key_${type.id}")
        val geminiKey = vault.getKey("key_${ProviderType.GEMINI.id}")
        return ProviderConfig(
            mode = mode,
            providerType = type,
            baseUrl = prefs.getString("base_url_${type.id}", null) ?: type.defaultBaseUrl,
            visionModel = prefs.getString("model_${type.id}", null) ?: type.defaultVisionModel,
            thinkingModel = prefs.getString("thinking_model_${type.id}", null).orEmpty(),
            fallbackModels = prefs.getString("fallback_models_${type.id}", null).orEmpty()
                .split('\n').map { it.trim() }.filter { it.isNotEmpty() },
            geminiLiveModel = prefs.getString("gemini_live_model", null) ?: ProviderConfig.DEFAULT_GEMINI_LIVE_MODEL,
            apiKey = activeKey,
            geminiApiKey = geminiKey,
            confirmationsEnabled = prefs.getBoolean("confirmations_enabled", true),
            speakReplies = prefs.getBoolean("speak_replies", true),
            maxSteps = prefs.getInt("max_steps", 15).coerceIn(3, 40),
            memoryEnabled = prefs.getBoolean("memory_enabled", true),
            useAnswerCard = prefs.getBoolean("use_answer_card", false),
            stayInCurrentApp = prefs.getBoolean("stay_in_current_app", false),
            speedProfile = SpeedProfile.fromId(prefs.getString("speed_profile", SpeedProfile.AUTO.id)),
            alwaysReadyKeepAlive = prefs.getBoolean("always_ready_keep_alive", AccessibilityHealth.isXiaomiFamily()),
            shizukuSelfHeal = prefs.getBoolean("shizuku_self_heal", false),
            useZeroPromptCapture = prefs.getBoolean("use_zero_prompt_capture", true),
            assistLaunchesSpotlight = prefs.getBoolean("assist_launches_spotlight", false),
        )
    }

    fun save(config: ProviderConfig) {
        val type = config.providerType
        val trimmedKey = config.apiKey.trim()
        val editor = prefs.edit()
            .putString("session_mode", config.mode.id)
            .putString("provider_type", type.id)
            .putString("base_url_${type.id}", config.baseUrl.trim())
            .putString("model_${type.id}", config.visionModel.trim())
            .putString("thinking_model_${type.id}", config.thinkingModel.trim())
            .putString("fallback_models_${type.id}", config.fallbackModels.joinToString("\n") { it.trim() })
            .putString("gemini_live_model", config.geminiLiveModel.trim())
            .putBoolean("confirmations_enabled", config.confirmationsEnabled)
            .putBoolean("speak_replies", config.speakReplies)
            .putInt("max_steps", config.maxSteps.coerceIn(3, 40))
            .putBoolean("memory_enabled", config.memoryEnabled)
            .putBoolean("use_answer_card", config.useAnswerCard)
            .putBoolean("stay_in_current_app", config.stayInCurrentApp)
            .putString("speed_profile", config.speedProfile.id)
            .putBoolean("always_ready_keep_alive", config.alwaysReadyKeepAlive)
            .putBoolean("shizuku_self_heal", config.shizukuSelfHeal)
            .putBoolean("use_zero_prompt_capture", config.useZeroPromptCapture)
            .putBoolean("assist_launches_spotlight", config.assistLaunchesSpotlight)
        if (!type.requiresApiKey && config.baseUrl.trim().isNotEmpty()) {
            editor.putBoolean("configured_${type.id}", true)
        }
        editor.apply()

        vault.putKey("key_${type.id}", trimmedKey)
        if (type == ProviderType.GEMINI) {
            // Gemini Live Voice always shares the canonical Google AI Studio key by default.
            if (config.geminiApiKey.isNotBlank() && trimmedKey.isBlank()) {
                vault.putKey("key_${ProviderType.GEMINI.id}", config.geminiApiKey)
            }
        } else if (config.geminiApiKey.isNotBlank()) {
            vault.putKey("key_${ProviderType.GEMINI.id}", config.geminiApiKey)
        }
    }

    /** Switches the active provider immediately without overwriting other saved keys. */
    fun setActiveProvider(type: ProviderType) {
        prefs.edit().putString("provider_type", type.id).apply()
    }

    /** Removes a provider's stored API key and configured marker cleanly. */
    fun disconnect(type: ProviderType) {
        vault.putKey("key_${type.id}", "")
        prefs.edit()
            .remove("configured_${type.id}")
            .apply()
    }

    fun isConnected(type: ProviderType): Boolean =
        if (type.requiresApiKey) {
            vault.getKey("key_${type.id}").isNotBlank()
        } else {
            prefs.getBoolean("configured_${type.id}", false) || vault.getKey("key_${type.id}").isNotBlank()
        }

    fun connectedProviders(): List<ProviderType> =
        ProviderType.entries.filter { isConnected(it) }

    fun maskedKeyFor(type: ProviderType): String =
        ProviderConfig.maskKey(vault.getKey("key_${type.id}"))

    fun isSetupComplete(): Boolean = prefs.getBoolean("setup_complete", false)

    fun setSetupComplete(done: Boolean) {
        prefs.edit().putBoolean("setup_complete", done).apply()
    }

    fun setAlwaysReadyKeepAlive(enabled: Boolean) {
        prefs.edit().putBoolean("always_ready_keep_alive", enabled).apply()
    }

    fun setShizukuSelfHeal(enabled: Boolean) {
        prefs.edit().putBoolean("shizuku_self_heal", enabled).apply()
    }

    fun loadThinkingModelFor(type: ProviderType): String =
        prefs.getString("thinking_model_${type.id}", null).orEmpty()

    fun loadFallbacksFor(type: ProviderType): List<String> =
        prefs.getString("fallback_models_${type.id}", null).orEmpty()
            .split('\n').map { it.trim() }.filter { it.isNotEmpty() }

    fun loadKeyFor(type: ProviderType): String = vault.getKey("key_${type.id}")

    fun loadBaseUrlFor(type: ProviderType): String =
        prefs.getString("base_url_${type.id}", null) ?: type.defaultBaseUrl

    fun loadModelFor(type: ProviderType): String =
        prefs.getString("model_${type.id}", null) ?: type.defaultVisionModel
}
