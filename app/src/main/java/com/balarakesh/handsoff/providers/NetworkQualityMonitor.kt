// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.providers

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Effective network speed tier used to adapt video frame size and idle streaming. */
enum class NetworkTier {
    FAST,
    MODERATE,
    SLOW,
}

/**
 * Lightweight, zero-extra-permission network quality monitor combining Android
 * ConnectivityManager capabilities, OkHttp WebSocket send-queue pressure, and
 * observed API round-trip EWMA latency.
 */
class NetworkQualityMonitor(
    private val context: Context? = null,
    initialTier: NetworkTier = NetworkTier.FAST,
) {
    private val tierRef = AtomicReference(initialTier)
    private val rttEwmaRef = AtomicLong(-1L)
    private val queueBytesRef = AtomicLong(0L)
    private val upstreamKbpsRef = AtomicInteger(0)
    private val unmeteredRef = AtomicBoolean(true)

    @SuppressLint("MissingPermission")
    fun refreshFromSystem() {
        val ctx = context ?: return
        runCatching {
            val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return@runCatching
            val activeNet = cm.activeNetwork
            val caps = if (activeNet != null) cm.getNetworkCapabilities(activeNet) else null
            if (caps == null) {
                upstreamKbpsRef.set(0)
                unmeteredRef.set(false)
                tierRef.set(NetworkTier.SLOW)
                return@runCatching
            }
            unmeteredRef.set(caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
            upstreamKbpsRef.set(caps.linkUpstreamBandwidthKbps.coerceAtLeast(0))
            recompute()
        }
    }

    fun recordRtt(rttMs: Long) {
        if (rttMs <= 0L) return
        while (true) {
            val prev = rttEwmaRef.get()
            val next = if (prev < 0L) rttMs else (prev * 7L + rttMs * 3L) / 10L
            if (rttEwmaRef.compareAndSet(prev, next)) break
        }
        recompute()
    }

    fun recordQueueBytes(queueBytes: Long) {
        queueBytesRef.set(queueBytes.coerceAtLeast(0L))
        recompute()
    }

    fun currentTier(): NetworkTier = tierRef.get()

    fun rttEwmaMs(): Long = rttEwmaRef.get()

    fun isSlowNetwork(): Boolean = tierRef.get() == NetworkTier.SLOW

    private fun recompute() {
        tierRef.set(
            classify(
                upstreamKbps = upstreamKbpsRef.get(),
                unmetered = unmeteredRef.get(),
                queueBytes = queueBytesRef.get(),
                rttEwmaMs = rttEwmaRef.get(),
            ),
        )
    }

    companion object {
        fun classify(
            upstreamKbps: Int,
            unmetered: Boolean,
            queueBytes: Long,
            rttEwmaMs: Long,
        ): NetworkTier = when {
            queueBytes >= 48_000L -> NetworkTier.SLOW
            rttEwmaMs >= 3_500L -> NetworkTier.SLOW
            upstreamKbps in 1..1_500 -> NetworkTier.SLOW
            queueBytes >= 24_000L -> NetworkTier.MODERATE
            rttEwmaMs >= 1_600L -> NetworkTier.MODERATE
            !unmetered && upstreamKbps in 1..6_000 -> NetworkTier.MODERATE
            else -> NetworkTier.FAST
        }
    }
}
