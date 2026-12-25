// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.wake

import android.content.Context
// HandsOff: sha256File/formatBytes moved here from the removed AppUpdateManager.
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Manages on-demand downloading and SHA-256 verification of the compact (~4.5 MB)
 * offline neural Wake Word & Voiceprint pack stored strictly under `filesDir/wake_models/`.
 */
object WakeModelManager {
    data class ModelSpec(
        val fileName: String,
        val url: String,
        val sha256: String,
        val sizeBytes: Long,
        val label: String,
    )

    const val SILERO_VAD_FILE = "silero_vad.onnx"
    const val MEL_SPECTROGRAM_FILE = "melspectrogram.onnx"
    const val EMBEDDING_MODEL_FILE = "embedding_model.onnx"

    val MODEL_SPECS: List<ModelSpec> = listOf(
        ModelSpec(
            fileName = SILERO_VAD_FILE,
            url = "https://raw.githubusercontent.com/snakers4/silero-vad/v5.1.2/src/silero_vad/data/silero_vad.onnx",
            sha256 = "2623a2953f6ff3d2c1e61740c6cdb7168133479b267dfef114a4a3cc5bdd788f",
            sizeBytes = 2_327_524L,
            label = "Silero VAD v5",
        ),
        ModelSpec(
            fileName = MEL_SPECTROGRAM_FILE,
            url = "https://github.com/dscripka/openWakeWord/releases/download/v0.5.1/melspectrogram.onnx",
            sha256 = "ba2b0e0f8b7b875369a2c89cb13360ff53bac436f2895cced9f479fa65eb176f",
            sizeBytes = 1_087_958L,
            label = "Mel-Spectrogram",
        ),
        ModelSpec(
            fileName = EMBEDDING_MODEL_FILE,
            url = "https://github.com/dscripka/openWakeWord/releases/download/v0.5.1/embedding_model.onnx",
            sha256 = "70d164290c1d095d1d4ee149bc5e00543250a7316b59f31d056cff7bd3075c1f",
            sizeBytes = 1_326_578L,
            label = "Google 96-D Speech Embedding",
        ),
    )

    val TOTAL_PACK_BYTES: Long = MODEL_SPECS.sumOf { it.sizeBytes }

    fun modelsDir(context: Context): File = File(context.applicationContext.filesDir, "wake_models")

    fun modelFile(context: Context, fileName: String): File = File(modelsDir(context), fileName)

    fun isPackReady(context: Context): Boolean = MODEL_SPECS.all { spec ->
        val f = modelFile(context, spec.fileName)
        f.exists() && f.isFile && f.length() == spec.sizeBytes
    }

    fun verifyPackIntegrity(context: Context): Boolean = MODEL_SPECS.all { spec ->
        val f = modelFile(context, spec.fileName)
        if (!f.exists() || !f.isFile || f.length() != spec.sizeBytes) return@all false
        val actual = runCatching { sha256File(f) }.getOrNull() ?: return@all false
        actual.equals(spec.sha256, ignoreCase = true)
    }

    fun clearModels(context: Context) {
        val dir = modelsDir(context)
        if (dir.exists()) {
            runCatching { dir.deleteRecursively() }
        }
    }

    fun isTrustedModelUrl(url: String): Boolean {
        if (url.isBlank() || url.any { it.isWhitespace() }) return false
        val parsed = url.toHttpUrlOrNull() ?: return false
        if (parsed.scheme != "https") return false
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return false
        val host = parsed.host.lowercase(Locale.ROOT)
        return host == "github.com" ||
            host.endsWith(".github.com") ||
            host.endsWith(".githubusercontent.com")
    }

    suspend fun ensureModelsDownloaded(
        context: Context,
        onProgress: (percent: Int, currentFile: String) -> Unit = { _, _ -> },
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val dir = modelsDir(context)
            if (!dir.exists() && !dir.mkdirs()) {
                throw IOException("Could not create wake models directory")
            }
            val client = OkHttpClient.Builder()
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .callTimeout(180, TimeUnit.SECONDS)
                .followRedirects(true)
                .build()

            var completedBytes = 0L
            for (spec in MODEL_SPECS) {
                val target = File(dir, spec.fileName)
                if (target.exists() && target.length() == spec.sizeBytes) {
                    val existingHash = runCatching { sha256File(target) }.getOrNull()
                    if (existingHash != null && existingHash.equals(spec.sha256, ignoreCase = true)) {
                        completedBytes += spec.sizeBytes
                        val pct = ((completedBytes * 100L) / TOTAL_PACK_BYTES).toInt().coerceIn(0, 100)
                        onProgress(pct, spec.label)
                        continue
                    }
                    target.delete()
                }

                if (!isTrustedModelUrl(spec.url)) {
                    throw IOException("Untrusted model URL for ${spec.fileName}")
                }
                val part = File(dir, "${spec.fileName}.part")
                if (part.exists()) part.delete()

                val req = Request.Builder()
                    .url(spec.url)
                    .header("User-Agent", "HandsOff-Android")
                    .get()
                    .build()

                try {
                    client.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) {
                            throw IOException("HTTP ${resp.code} downloading ${spec.label}")
                        }
                        if (!isTrustedModelUrl(resp.request.url.toString())) {
                            throw IOException("Untrusted redirect for ${spec.label}")
                        }
                        val body = resp.body ?: throw IOException("Empty response for ${spec.label}")
                        val md = MessageDigest.getInstance("SHA-256")
                        val buf = ByteArray(8192)
                        var fileDownloaded = 0L
                        var lastReportedPct = -1

                        body.byteStream().use { input ->
                            FileOutputStream(part).use { out ->
                                while (true) {
                                    val n = input.read(buf)
                                    if (n <= 0) break
                                    out.write(buf, 0, n)
                                    md.update(buf, 0, n)
                                    fileDownloaded += n
                                    val overall = ((completedBytes + fileDownloaded) * 100L / TOTAL_PACK_BYTES)
                                        .toInt()
                                        .coerceIn(0, 99)
                                    if (overall != lastReportedPct) {
                                        lastReportedPct = overall
                                        onProgress(overall, spec.label)
                                    }
                                }
                                out.flush()
                            }
                        }

                        val actualHash = md.digest().joinToString("") { "%02x".format(it) }
                        if (!actualHash.equals(spec.sha256, ignoreCase = true)) {
                            part.delete()
                            throw IOException("SHA-256 mismatch for ${spec.label}")
                        }
                        if (target.exists()) target.delete()
                        if (!part.renameTo(target)) {
                            part.copyTo(target, overwrite = true)
                            part.delete()
                        }
                        completedBytes += spec.sizeBytes
                    }
                } catch (e: Exception) {
                    if (part.exists()) part.delete()
                    throw e
                }
            }
            onProgress(100, "Ready")
            dir
        }
    }

    // HandsOff: moved from deleted AppUpdateManager (no updater remains).
    fun sha256File(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(8192)
        FileInputStream(file).use { input ->
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                md.update(buf, 0, read)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return ""
        return if (bytes >= 1024L * 1024L) {
            String.format(Locale.US, "%.2f MB", bytes.toDouble() / (1024.0 * 1024.0))
        } else {
            "${(bytes + 512L) / 1024L} KB"
        }
    }
}
