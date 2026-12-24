package com.dzynova.netfusion.net

import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * JVM-only probe for the dirty-flag guard around persistence. These run on the
 * desktop JVM and are NOT representative of on-device Android throughput.
 */
class TrafficLedgerBenchmark {

    private fun measure(label: String, floorOpsPerSecond: Long, block: () -> Unit): Long {
        repeat(2_000) { block() }
        val runs = 50_000
        val start = System.nanoTime()
        repeat(runs) { block() }
        val elapsedNanos = System.nanoTime() - start
        val opsPerSecond = runs * 1_000_000_000L / elapsedNanos.coerceAtLeast(1)
        println("TrafficLedgerBenchmark $label: $opsPerSecond ops/s")
        assert(opsPerSecond >= floorOpsPerSecond) {
            "$label regressed: $opsPerSecond ops/s is below the $floorOpsPerSecond floor."
        }
        return opsPerSecond
    }

    @Test fun `dirty guarded persistence stays fast`() {
        val dirty = MutableStateFlow(false)
        var writes = 0
        measure("flushIfDirty(clean)", 200_000) {
            flushIfDirty(dirty) { writes++ }
        }
        assertEquals(0, writes)
        dirty.value = true
        measure("flushIfDirty(dirty)", 200_000) {
            flushIfDirty(dirty) { writes++ }
        }
        assertEquals(1, writes)
    }

    @Test fun `a clean ledger does not persist`() {
        val dirty = MutableStateFlow(false)
        var persisted = false
        flushIfDirty(dirty) { persisted = true }
        assertFalse(persisted)
    }
}
