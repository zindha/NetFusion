package com.dzynova.netfusion.download

import com.dzynova.netfusion.model.LinkIds
import kotlinx.coroutines.delay
import java.util.concurrent.locks.LockSupport

/**
 * Token bucket. One instance per capped link, plus one shared instance for the global cap.
 * Throttling happens inside the read loop so a cap means kilobytes per second, not
 * "one chunk per N seconds". The same bucket supports suspending callers (download
 * workers) and blocking callers (the VPN relay's dedicated flow threads).
 */
class RateGate(val bytesPerSecond: Long) {

    private val lock = Any()
    private val capacity = bytesPerSecond.toDouble().coerceAtLeast(0.0)
    private var tokens = capacity
    private var lastNanos = System.nanoTime()

    /** Returns 0 when [want] tokens were consumed, otherwise nanoseconds to wait. */
    private fun takeOrWait(want: Long): Long = synchronized(lock) {
        val now = System.nanoTime()
        val elapsed = (now - lastNanos) / 1_000_000_000.0
        lastNanos = now
        tokens = (tokens + elapsed * capacity).coerceAtMost(capacity)
        if (tokens >= want) {
            tokens -= want
            0L
        } else {
            val missing = want - tokens
            ((missing / capacity) * 1_000_000_000.0).toLong()
                .coerceIn(1_000_000L, 250_000_000L)
        }
    }

    suspend fun acquire(bytes: Int) {
        if (bytesPerSecond <= 0L) return
        // Pay in capacity-sized portions without discarding any of the byte charge.
        var remaining = bytes.coerceAtLeast(0).toLong()
        while (remaining > 0L) {
            val want = minOf(remaining, bytesPerSecond)
            val waitNanos = takeOrWait(want)
            if (waitNanos == 0L) {
                remaining -= want
            } else {
                // Round up so the bucket has definitely refilled after the delay.
                delay((waitNanos + 999_999L) / 1_000_000L)
            }
        }
    }

    /** Blocking variant for dedicated IO threads (the VPN relay). */
    fun acquireBlocking(bytes: Int) {
        if (bytesPerSecond <= 0L) return
        var remaining = bytes.coerceAtLeast(0).toLong()
        while (remaining > 0L) {
            val want = minOf(remaining, bytesPerSecond)
            val waitNanos = takeOrWait(want)
            if (waitNanos == 0L) {
                remaining -= want
            } else {
                LockSupport.parkNanos(waitNanos)
                if (Thread.currentThread().isInterrupted) return
            }
        }
    }
}

/**
 * Owns the shared token buckets for all NetFusion traffic. Downloads and the VPN relay
 * use the same instance, so a global or per-link cap covers both at once.
 */
class SpeedLimiter {
    private val lock = Any()
    private var global: Pair<Long, RateGate>? = null
    private val links = HashMap<String, Pair<Long, RateGate>>()

    fun globalGate(settings: AppSettings): RateGate? {
        val cap = settings.globalCapBytesPerSecond?.takeIf { it > 0L } ?: return null
        synchronized(lock) {
            global?.takeIf { it.first == cap }?.let { return it.second }
            return RateGate(cap).also { global = cap to it }
        }
    }

    fun linkGate(linkId: String, cap: Long): RateGate = synchronized(lock) {
        links[linkId]?.takeIf { it.first == cap }?.let { return it.second }
        RateGate(cap).also { links[linkId] = cap to it }
    }

    fun linkGates(settings: AppSettings): Map<String, RateGate> =
        listOf(LinkIds.WIFI, LinkIds.CELLULAR)
            .mapNotNull { id ->
                val cap = settings.capFor(id)?.takeIf { it > 0L } ?: return@mapNotNull null
                id to linkGate(id, cap)
            }
            .toMap()

    fun linkGateFor(linkId: String, settings: AppSettings): RateGate? {
        val cap = settings.capFor(linkId)?.takeIf { it > 0L } ?: return null
        return linkGate(linkId, cap)
    }

    /** Blocking throttle for one transfer chunk; used by the VPN relay. */
    fun acquireBlocking(settings: AppSettings, linkId: String, bytes: Int) {
        globalGate(settings)?.acquireBlocking(bytes)
        linkGateFor(linkId, settings)?.acquireBlocking(bytes)
    }
}
