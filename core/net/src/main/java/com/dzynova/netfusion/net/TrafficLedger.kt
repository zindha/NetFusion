package com.dzynova.netfusion.net

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Per-link byte accounting. Counted by the transfer engine (not TrafficStats, which
 * cannot attribute a socket to a link when two are active).
 */
internal fun flushIfDirty(dirty: MutableStateFlow<Boolean>, persist: () -> Unit) {
    if (dirty.compareAndSet(true, false)) {
        persist()
    }
}

data class LinkTraffic(val downBytesPerSecond: Long, val upBytesPerSecond: Long, val bytesToday: Long)

class TrafficSample internal constructor(
    private val timeMs: Long,
    private val generation: Long,
    private val totals: Map<String, Long>,
    private val uploads: Map<String, Long>,
) {
    fun ratesSince(previous: TrafficSample?): Map<String, LinkTraffic> = totals.mapValues { (id, total) ->
        if (previous == null || previous.generation != generation || timeMs <= previous.timeMs) {
            LinkTraffic(0, 0, total)
        } else {
            val elapsed = timeMs - previous.timeMs
            val up = (uploads[id] ?: 0L) - (previous.uploads[id] ?: 0L)
            val down = total - (previous.totals[id] ?: 0L) - up
            LinkTraffic(down * 1000 / elapsed, up * 1000 / elapsed, total)
        }
    }
}

class TrafficLedger(
    context: Context,
    private val epochDayNow: () -> Long = { LocalDate.now().toEpochDay() },
) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("netfusion_traffic", Context.MODE_PRIVATE)

    private val counters = ConcurrentHashMap<String, AtomicLong>()
    private val day = AtomicLong(0L)
    private val _today = MutableStateFlow<Map<String, Long>>(emptyMap())
    val today: StateFlow<Map<String, Long>> = _today.asStateFlow()

    private val dirty = MutableStateFlow(false)

    suspend fun awaitChanges() {
        dirty.first { it }
    }
    private val reservations = mutableMapOf<String, Long>()
    // Only deltas need direction; restored daily totals are the first sample's baseline.
    private val uploads = mutableMapOf<String, AtomicLong>()
    private var generation = 0L

    @Synchronized
    fun sample(timeMs: Long): TrafficSample {
        rollIfNeeded()
        return TrafficSample(timeMs, generation, counters.mapValues { it.value.get() }, uploads.mapValues { it.value.get() })
    }

    init {
        day.set(prefs.getLong(KEY_DAY, 0L))
        reloadFromPrefs()
        rollIfNeeded()
    }

    @Synchronized
    fun add(linkId: String, bytes: Long) {
        if (bytes <= 0) return
        rollIfNeeded()
        counters.getOrPut(linkId) { AtomicLong() }.addAndGet(bytes)
        if (!dirty.value) dirty.value = true
    }

    @Synchronized
    fun bytesToday(linkId: String): Long {
        rollIfNeeded()
        return counters[linkId]?.get() ?: 0L
    }

    /**
     * Atomically charges [bytes] to [linkId] only when the whole charge fits inside
     * [budget] (when non-null). Used by the VPN relay, where a datagram or TCP segment
     * must be forwarded whole or not at all.
     */
    @Synchronized
    fun tryCharge(linkId: String, bytes: Long, budget: Long?, upload: Boolean = false): Boolean {
        if (bytes <= 0L) return true
        rollIfNeeded()
        val used = counters[linkId]?.get() ?: 0L
        if (budget != null && used + bytes > budget) return false
        if (upload) uploads.getOrPut(linkId) { AtomicLong() }.addAndGet(bytes)
        counters.getOrPut(linkId) { AtomicLong() }.addAndGet(bytes)
        if (!dirty.value) dirty.value = true
        return true
    }

    /** Reserves body bytes across concurrent workers without holding a lock during I/O. */
    @Synchronized
    fun reserveRead(linkId: String, requested: Int, budget: Long?): ReadReservation {
        rollIfNeeded()
        val used = counters[linkId]?.get() ?: 0L
        val reserved = reservations[linkId] ?: 0L
        val available = budget?.let { (it - used - reserved).coerceAtLeast(0L) } ?: Long.MAX_VALUE
        val allowed = minOf(requested.coerceAtLeast(0).toLong(), available).toInt()
        reservations[linkId] = reserved + allowed
        return ReadReservation(linkId, day.get(), allowed)
    }

    inner class ReadReservation internal constructor(
        private val linkId: String,
        private val epochDay: Long,
        val bytes: Int,
    ) {
        private var completed = false

        fun complete(actualBytes: Int) = synchronized(this@TrafficLedger) {
            check(!completed)
            require(actualBytes in 0..bytes)
            completed = true
            rollIfNeeded()
            if (epochDay == day.get()) {
                reservations[linkId] = ((reservations[linkId] ?: 0L) - bytes).coerceAtLeast(0L)
            }
            add(linkId, actualBytes.toLong())
        }
    }

    /** Publish and persist only when a charge or date change has invalidated the snapshot. */
    @Synchronized
    fun flush() {
        rollIfNeeded()
        flushIfDirty(dirty) {
            val snapshot = counters.mapValues { it.value.get() }
            _today.value = snapshot
            val editor = prefs.edit()
            snapshot.forEach { (id, value) -> editor.putLong(key(id), value) }
            editor.apply()
        }
    }

    @Synchronized
    fun resetToday() {
        rollIfNeeded()
        clearCounters()
        prefs.edit().clear().putLong(KEY_DAY, day.get()).apply()
        dirty.value = false
        _today.value = emptyMap()
    }

    private fun clearCounters() {
        generation++
        uploads.clear()
        counters.clear()
    }

    private fun rollIfNeeded() {
        val todayEpoch = epochDayNow()
        if (day.get() != todayEpoch) {
            day.set(todayEpoch)
            clearCounters()
            reservations.clear()
            dirty.value = true
            prefs.edit().clear().putLong(KEY_DAY, todayEpoch).apply()
        }
    }

    private fun reloadFromPrefs() {
        val storedDay = prefs.getLong(KEY_DAY, 0L)
        if (storedDay != epochDayNow()) {
            _today.value = emptyMap()
            return
        }
        val values = mutableMapOf<String, Long>()
        prefs.all.forEach { (k, v) ->
            if (k.startsWith(PREFIX) && v is Long) {
                val id = k.removePrefix(PREFIX)
                counters.getOrPut(id) { AtomicLong() }.set(v)
                values[id] = v
            }
        }
        _today.value = values
    }

    private fun key(id: String) = PREFIX + id

    private companion object {
        const val KEY_DAY = "day"
        const val PREFIX = "bytes_today_"
    }
}
