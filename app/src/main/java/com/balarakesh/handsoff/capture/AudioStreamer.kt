// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.capture

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Full-duplex PCM16LE audio streamer for Gemini Live Mode:
 * - Captures 16 kHz mono microphone PCM chunks
 * - Plays back 24 kHz mono assistant PCM audio with instant barge-in flush
 */
class AudioStreamer(
    private val scope: CoroutineScope,
    private val onMicChunk: (ByteArray) -> Unit,
) : AutoCloseable {
    companion object {
        const val IN_SAMPLE_RATE = 16_000
        const val OUT_SAMPLE_RATE = 24_000
        internal const val CHUNK_BYTES = 1280 // 40 ms of 16 kHz 16-bit mono PCM
        internal const val PLAYBACK_MUTE_MS = 250L
    }

    private var recorder: AudioRecord? = null
    private var aec: AcousticEchoCanceler? = null
    private var player: AudioTrack? = null
    private var captureJob: Job? = null
    @Volatile private var closed = false
    @Volatile var muted = false
    @Volatile private var lastPlaybackMs = 0L

    @SuppressLint("MissingPermission")
    fun start() {
        if (closed) return
        startPlayback()
        val minBuf = AudioRecord.getMinBufferSize(
            IN_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(CHUNK_BYTES * 4)

        val rec = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            IN_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuf,
        )
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            error("AudioRecord failed to initialize")
        }
        recorder = rec
        if (AcousticEchoCanceler.isAvailable()) {
            aec = runCatching { AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true } }.getOrNull()
        }
        rec.startRecording()

        captureJob = scope.launch(Dispatchers.IO) {
            val buf = ByteArray(CHUNK_BYTES)
            while (isActive && !closed) {
                val read = rec.read(buf, 0, buf.size)
                // HandsOff (fix): keep the mic closed while assistant audio is playing
                // (and 250ms after) so loudspeaker echo cannot self-interrupt it.
                // Once playback stops the mic reopens for the human voice.
                if (read > 0 && !muted && System.currentTimeMillis() - lastPlaybackMs > PLAYBACK_MUTE_MS) {
                    onMicChunk(buf.copyOf(read))
                }
            }
        }
    }

    private fun startPlayback() {
        val minOut = AudioTrack.getMinBufferSize(
            OUT_SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(9600)

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    // HandsOff (fix): MEDIA usage routes assistant voice to the loudspeaker
                    // (bottom speaker, like music), not the earpiece used for phone calls.
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(OUT_SAMPLE_RATE)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setBufferSizeInBytes(minOut * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        track.play()
        player = track
    }

    fun playPcm24k(pcm: ByteArray) {
        if (closed || pcm.isEmpty()) return
        lastPlaybackMs = System.currentTimeMillis()
        runCatching {
            player?.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING)
        }.onFailure { Log.w("HandsOff", "Audio playback write failed", it) }
    }

    /** Immediately drops queued assistant audio when the user interrupts (barge-in). */
    fun flushPlayback() {
        lastPlaybackMs = 0L
        runCatching {
            player?.pause()
            player?.flush()
            player?.play()
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        captureJob?.cancel()
        runCatching { aec?.release() }
        runCatching {
            recorder?.stop()
            recorder?.release()
        }
        runCatching {
            player?.pause()
            player?.flush()
            player?.stop()
            player?.release()
        }
        aec = null
        recorder = null
        player = null
    }
}
