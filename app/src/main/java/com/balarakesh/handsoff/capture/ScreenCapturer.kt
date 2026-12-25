// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.capture

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/**
 * Lightweight MediaProjection -> ImageReader -> JPEG screen capturer.
 * Works across all Android ABIs without WebRTC or native H.264 encoders.
 *
 * Optimizations:
 * - Adaptive 900p/Q58 default and 512p/Q42 low-bandwidth downscaling without restarting MediaProjection
 * - Zero-GC reusable Bitmap and ByteArrayOutputStream buffers
 * - 64-point luma signature check to skip compressing unchanged idle screens
 * - On-demand [captureFreshFrame] for guaranteed post-action screenshots
 */
class ScreenCapturer(
    private val context: Context,
    private val projectionData: Intent,
    private val screenWidth: Int,
    private val screenHeight: Int,
    private val densityDpi: Int,
    private val maxEdge: Int = DEFAULT_MAX_EDGE,
    private val jpegQuality: Int = DEFAULT_JPEG_QUALITY,
    private val onStopped: () -> Unit,
    // HandsOff: when true (blocked/banking app in front), no frame is stored or handed out.
    private val isBlocked: () -> Boolean = { false },
) : FrameCapturer {

    data class CapturedFrame(
        val jpeg: ByteArray,
        val width: Int,
        val height: Int,
        val timestampMs: Long,
        val visualHash: Long = 0L,
        val lowBandwidth: Boolean = false,
    )

    companion object {
        const val DEFAULT_MAX_EDGE = 900
        const val DEFAULT_JPEG_QUALITY = 58
        const val LOW_BANDWIDTH_MAX_EDGE = 512
        const val LOW_BANDWIDTH_JPEG_QUALITY = 42
        const val CHANGE_DIFF_THRESHOLD = 0.012f
        internal const val LUMA_GRID = 8

        fun scaledDimensions(width: Int, height: Int, maxEdge: Int = DEFAULT_MAX_EDGE): Pair<Int, Int> {
            val longest = maxOf(width, height).coerceAtLeast(1)
            if (longest <= maxEdge) return width to height
            val scale = maxEdge.toFloat() / longest.toFloat()
            val w = (width * scale).toInt().coerceAtLeast(2) and 0x7FFFFFFE
            val h = (height * scale).toInt().coerceAtLeast(2) and 0x7FFFFFFE
            return w to h
        }

        internal fun sampleLumaSignature(
            rgbaBytes: ByteArray,
            width: Int,
            height: Int,
            rowStride: Int,
            pixelStride: Int,
        ): IntArray {
            if (width <= 0 || height <= 0 || rowStride <= 0 || pixelStride < 3) return IntArray(0)
            val out = IntArray(LUMA_GRID * LUMA_GRID)
            var idx = 0
            for (gy in 0 until LUMA_GRID) {
                val y = (((gy + 0.5) / LUMA_GRID) * height).toInt().coerceIn(0, height - 1)
                val rowOffset = y * rowStride
                for (gx in 0 until LUMA_GRID) {
                    val x = (((gx + 0.5) / LUMA_GRID) * width).toInt().coerceIn(0, width - 1)
                    val offset = rowOffset + x * pixelStride
                    if (offset + 2 < rgbaBytes.size) {
                        val r = rgbaBytes[offset].toInt() and 0xFF
                        val g = rgbaBytes[offset + 1].toInt() and 0xFF
                        val b = rgbaBytes[offset + 2].toInt() and 0xFF
                        out[idx] = (r * 3 + g * 6 + b) / 10
                    }
                    idx++
                }
            }
            return out
        }

        internal fun lumaDiffRatio(prev: IntArray?, curr: IntArray): Float {
            if (prev == null || prev.size != curr.size || curr.isEmpty()) return 1.0f
            var sum = 0L
            for (i in curr.indices) {
                sum += abs(prev[i] - curr[i])
            }
            return sum.toFloat() / (curr.size * 255f)
        }

        internal fun lumaSignatureHash(samples: IntArray): Long {
            if (samples.isEmpty()) return 0L
            var hash = -0x340d631b7bdddcdbL // FNV-1a 64-bit offset basis
            val prime = 0x100000001b3L
            for (sample in samples) {
                hash = hash xor (sample.toLong() and 0xFFL)
                hash *= prime
            }
            return if (hash == 0L) 1L else hash
        }

        private fun sampleLumaFromBuffer(
            buffer: ByteBuffer,
            width: Int,
            height: Int,
            rowStride: Int,
            pixelStride: Int,
        ): IntArray {
            if (width <= 0 || height <= 0 || rowStride <= 0 || pixelStride < 3) return IntArray(0)
            val limit = buffer.limit()
            val out = IntArray(LUMA_GRID * LUMA_GRID)
            var idx = 0
            for (gy in 0 until LUMA_GRID) {
                val y = (((gy + 0.5) / LUMA_GRID) * height).toInt().coerceIn(0, height - 1)
                val rowOffset = y * rowStride
                for (gx in 0 until LUMA_GRID) {
                    val x = (((gx + 0.5) / LUMA_GRID) * width).toInt().coerceIn(0, width - 1)
                    val offset = rowOffset + x * pixelStride
                    if (offset + 2 < limit) {
                        val r = buffer.get(offset).toInt() and 0xFF
                        val g = buffer.get(offset + 1).toInt() and 0xFF
                        val b = buffer.get(offset + 2).toInt() and 0xFF
                        out[idx] = (r * 3 + g * 6 + b) / 10
                    }
                    idx++
                }
            }
            return out
        }
    }

    private val thread = HandlerThread("HandsOff-ScreenCapture").apply { start() }
    private val handler = Handler(thread.looper)
    private val encodeLock = Any()
    private val latest = AtomicReference<CapturedFrame?>(null)
    private val pendingFresh = AtomicReference<CompletableDeferred<CapturedFrame?>?>(null)
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var reader: ImageReader? = null

    private var reusableRaw: Bitmap? = null
    private var reusableCropped: Bitmap? = null
    private var reusableScaled: Bitmap? = null
    private var reusableCanvas: Canvas? = null
    private val filterPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val reusableBaos = ByteArrayOutputStream(24 * 1024)
    private var lastLumaSamples: IntArray? = null

    @Volatile private var closed = false
    @Volatile private var lastEncodeAtMs = 0L
    @Volatile private var lowBandwidth = false
    @Volatile private var forceNextEncode = false

    val captureWidth: Int
    val captureHeight: Int

    init {
        val (cw, ch) = scaledDimensions(screenWidth, screenHeight, maxEdge)
        captureWidth = cw
        captureHeight = ch
    }

    /** Switches capture resolution/quality in-place without restarting MediaProjection. */
    override fun setLowBandwidth(enabled: Boolean) {
        if (lowBandwidth != enabled) {
            lowBandwidth = enabled
            forceNextEncode = true
        }
    }

    override fun start(minIntervalMs: Long) {
        val mgr = context.getSystemService(MediaProjectionManager::class.java)
            ?: error("MediaProjectionManager unavailable")
        val mp = mgr.getMediaProjection(android.app.Activity.RESULT_OK, projectionData)
            ?: error("MediaProjection grant rejected")
        projection = mp
        mp.registerCallback(
            object : MediaProjection.Callback() {
                override fun onStop() {
                    if (!closed) onStopped()
                }
            },
            handler,
        )

        val imgReader = ImageReader.newInstance(captureWidth, captureHeight, PixelFormat.RGBA_8888, 2)
        reader = imgReader
        imgReader.setOnImageAvailableListener(
            { r -> processImage(r, minIntervalMs, forced = forceNextEncode) },
            handler,
        )

        virtualDisplay = mp.createVirtualDisplay(
            "HandsOff-Screen",
            captureWidth,
            captureHeight,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imgReader.surface,
            null,
            handler,
        )
    }

    override fun latestFrame(): CapturedFrame? {
        // HandsOff: blocked-app frames never leave this capturer.
        if (isBlocked()) {
            latest.set(null)
            return null
        }
        return latest.get()
    }

    /**
     * Forces capture/encode of a frame newer than [afterMs], falling back to the latest
     * cached frame if the screen stays visually static within [timeoutMs].
     */
    override suspend fun captureFreshFrame(
        afterMs: Long,
        timeoutMs: Long,
    ): CapturedFrame? {
        // HandsOff: blocked-app gate (see latestFrame).
        if (isBlocked()) {
            latest.set(null)
            return null
        }
        if (closed) return latestFrame()
        latestFrame()?.let { existing ->
            if (existing.timestampMs >= afterMs) return existing
        }
        val deferred = CompletableDeferred<CapturedFrame?>()
        pendingFresh.getAndSet(deferred)?.complete(null)
        forceNextEncode = true
        handler.post {
            reader?.let { r -> processImage(r, minIntervalMs = 0L, forced = true) }
        }
        val fresh = withTimeoutOrNull(timeoutMs) { deferred.await() }
        pendingFresh.compareAndSet(deferred, null)
        // HandsOff (audit3): re-gate the awaited frame too (app may have switched mid-await).
        if (isBlocked()) {
            latest.set(null)
            return null
        }
        return fresh ?: latestFrame()
    }

    private fun processImage(r: ImageReader, minIntervalMs: Long, forced: Boolean) {
        synchronized(encodeLock) {
            if (closed) return
            // HandsOff: drop blocked-app images before encode/store.
            if (isBlocked()) {
                latest.set(null)
                pendingFresh.getAndSet(null)?.complete(null)
                return
            }
            val image = runCatching { r.acquireLatestImage() }.getOrNull() ?: return
            try {
                val now = System.currentTimeMillis()
                val shouldForce = forced || forceNextEncode || pendingFresh.get() != null
                if (!shouldForce && now - lastEncodeAtMs < minIntervalMs && latest.get() != null) return

                val plane = image.planes.firstOrNull() ?: return
                val buffer = plane.buffer ?: return
                val samples = sampleLumaFromBuffer(
                    buffer = buffer,
                    width = image.width,
                    height = image.height,
                    rowStride = plane.rowStride,
                    pixelStride = plane.pixelStride,
                )
                val diff = lumaDiffRatio(lastLumaSamples, samples)
                if (!shouldForce && latest.get() != null && diff < CHANGE_DIFF_THRESHOLD) {
                    return
                }

                forceNextEncode = false
                lastLumaSamples = samples
                lastEncodeAtMs = now
                buffer.rewind()

                val useLow = lowBandwidth
                val (jpeg, outW, outH) = encodeToJpeg(image, buffer, plane.pixelStride, plane.rowStride, useLow)
                    ?: return
                val frame = CapturedFrame(
                    jpeg = jpeg,
                    width = outW,
                    height = outH,
                    timestampMs = now,
                    visualHash = lumaSignatureHash(samples),
                    lowBandwidth = useLow,
                )
                // HandsOff (audit2): recheck immediately before storing the encoded frame.
                if (isBlocked()) {
                    latest.set(null)
                    pendingFresh.getAndSet(null)?.complete(null)
                    return
                }
                latest.set(frame)
                pendingFresh.getAndSet(null)?.complete(frame)
            } catch (e: Exception) {
                Log.w("HandsOff", "Frame encode error", e)
            } finally {
                image.close()
            }
        }
    }

    private fun encodeToJpeg(
        image: Image,
        buffer: ByteBuffer,
        pixelStride: Int,
        rowStride: Int,
        useLow: Boolean,
    ): Triple<ByteArray, Int, Int>? {
        val rowPadding = rowStride - pixelStride * image.width
        val paddedWidth = image.width + rowPadding / pixelStride
        val raw = ensureBitmap(reusableRaw, paddedWidth, image.height).also { reusableRaw = it }
        raw.copyPixelsFromBuffer(buffer)

        val source = if (paddedWidth != image.width) {
            val cropped = ensureBitmap(reusableCropped, image.width, image.height).also { reusableCropped = it }
            val canvas = ensureCanvas(cropped)
            val rect = Rect(0, 0, image.width, image.height)
            canvas.drawBitmap(raw, rect, rect, null)
            cropped
        } else {
            raw
        }

        val target: Bitmap
        val quality: Int
        if (useLow) {
            val (sw, sh) = scaledDimensions(image.width, image.height, LOW_BANDWIDTH_MAX_EDGE)
            if (sw < image.width || sh < image.height) {
                val scaled = ensureBitmap(reusableScaled, sw, sh).also { reusableScaled = it }
                val canvas = ensureCanvas(scaled)
                canvas.drawBitmap(
                    source,
                    Rect(0, 0, image.width, image.height),
                    Rect(0, 0, sw, sh),
                    filterPaint,
                )
                target = scaled
            } else {
                target = source
            }
            quality = LOW_BANDWIDTH_JPEG_QUALITY
        } else {
            target = source
            quality = jpegQuality
        }

        reusableBaos.reset()
        return if (target.compress(Bitmap.CompressFormat.JPEG, quality, reusableBaos)) {
            Triple(reusableBaos.toByteArray(), target.width, target.height)
        } else {
            null
        }
    }

    private fun ensureBitmap(current: Bitmap?, width: Int, height: Int): Bitmap {
        if (current != null && !current.isRecycled && current.width == width && current.height == height) {
            return current
        }
        current?.let { if (!it.isRecycled) it.recycle() }
        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    }

    private fun ensureCanvas(target: Bitmap): Canvas {
        val existing = reusableCanvas
        return if (existing != null) {
            existing.setBitmap(target)
            existing
        } else {
            Canvas(target).also { reusableCanvas = it }
        }
    }

    override fun close() {
        synchronized(encodeLock) {
            if (closed) return
            closed = true
            pendingFresh.getAndSet(null)?.complete(null)
            runCatching { virtualDisplay?.release() }
            runCatching { reader?.close() }
            runCatching { projection?.stop() }
            virtualDisplay = null
            reader = null
            projection = null
            reusableCanvas = null
            reusableRaw?.let { if (!it.isRecycled) it.recycle() }
            reusableCropped?.let { if (!it.isRecycled) it.recycle() }
            reusableScaled?.let { if (!it.isRecycled) it.recycle() }
            reusableRaw = null
            reusableCropped = null
            reusableScaled = null
            lastLumaSamples = null
        }
        thread.quitSafely()
    }
}
