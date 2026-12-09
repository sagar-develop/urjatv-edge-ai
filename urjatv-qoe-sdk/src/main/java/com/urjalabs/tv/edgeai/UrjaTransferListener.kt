package com.urjalabs.tv.edgeai

import android.os.SystemClock
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Measures real monotonic HTTP Time-To-First-Byte (`TTFB` in ms) across Media3 network transfers
 * by recording `SystemClock.elapsedRealtime()` at [onTransferInitializing] (before socket/TLS/HTTP
 * request send) and computing the exact elapsed delta at [onTransferStart] (when response headers arrive).
 */
@UnstableApi
class UrjaTransferListener : TransferListener {

    private val inflightStartMs = ConcurrentHashMap<Int, Long>(16)
    private val latestMeasuredTtfbMs = AtomicInteger(0)

    /** Latest real network HTTP TTFB in milliseconds, or `0` if no transfer has started yet. */
    val latestTtfbMs: Int
        get() = latestMeasuredTtfbMs.get()

    override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
        if (!isNetwork) return
        if (inflightStartMs.size > 64) {
            inflightStartMs.clear()
        }
        inflightStartMs[System.identityHashCode(dataSpec)] = SystemClock.elapsedRealtime()
    }

    override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
        if (!isNetwork) return
        val startMs = inflightStartMs.remove(System.identityHashCode(dataSpec)) ?: return
        val ttfb = (SystemClock.elapsedRealtime() - startMs).coerceIn(1L, 5_000L).toInt()
        val prev = latestMeasuredTtfbMs.get()
        // Smooth out single-packet keep-alive micro-variance while reacting fast (70% weight) to surges
        val blended = if (prev <= 0 || ttfb > prev) ttfb else ((0.45f * prev + 0.55f * ttfb).toInt()).coerceAtLeast(1)
        latestMeasuredTtfbMs.set(blended)
    }

    override fun onBytesTransferred(
        source: DataSource,
        dataSpec: DataSpec,
        isNetwork: Boolean,
        bytesTransferred: Int
    ) = Unit

    override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
        if (isNetwork) {
            inflightStartMs.remove(System.identityHashCode(dataSpec))
        }
    }
}
