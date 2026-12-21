package com.dzynova.netfusion.download

import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Token bucket. One instance per capped link, plus one shared instance for the global cap.
 * Throttling happens inside the read loop so a cap means kilobytes per second, not
 * "one chunk per N seconds".
 */
class RateGate(private val bytesPerSecond: Long) {

    private val mutex = Mutex()
    private val capacity = bytesPerSecond.toDouble().coerceAtLeast(0.0)
    private var tokens = capacity
    private var lastNanos = System.nanoTime()

    suspend fun acquire(bytes: Int) {
        if (bytesPerSecond <= 0L) return
        // Pay in capacity-sized portions without discarding any of the byte charge.
        var remaining = bytes.coerceAtLeast(0).toLong()
        mutex.withLock {
            while (remaining > 0L) {
                val want = minOf(remaining, bytesPerSecond)
                val now = System.nanoTime()
                val elapsed = (now - lastNanos) / 1_000_000_000.0
                lastNanos = now
                tokens = (tokens + elapsed * capacity).coerceAtMost(capacity)
                if (tokens >= want) {
                    tokens -= want
                    remaining -= want
                    continue
                }
                val missing = want - tokens
                val waitMs = ((missing / capacity) * 1000.0).toLong().coerceIn(1L, 250L)
                delay(waitMs)
            }
        }
    }
}
