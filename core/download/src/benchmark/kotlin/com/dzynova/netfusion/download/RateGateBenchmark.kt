package com.dzynova.netfusion.download

import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM-only probes for token-bucket rate gating on the relay and transfer paths.
 * These run on the desktop JVM and are NOT representative of on-device Android
 * throughput.
 */
class RateGateBenchmark {

    private fun measure(label: String, floorOpsPerSecond: Long, block: () -> Unit): Long {
        repeat(2_000) { block() }
        val runs = 20_000
        val start = System.nanoTime()
        repeat(runs) { block() }
        val elapsedNanos = System.nanoTime() - start
        val opsPerSecond = runs * 1_000_000_000L / elapsedNanos.coerceAtLeast(1)
        println("RateGateBenchmark $label: $opsPerSecond ops/s")
        assert(opsPerSecond >= floorOpsPerSecond) {
            "$label regressed: $opsPerSecond ops/s is below the $floorOpsPerSecond floor."
        }
        return opsPerSecond
    }

    @Test fun `unlimited gate stays fast`() {
        val gate = RateGate(0)
        measure("acquire(unlimited)", 500_000) {
            gate.acquireBlocking(1460)
        }
    }

    @Test fun `small chunks inside the burst budget stay fast`() {
        // 10 MB/s burst allows many 1460B reads before waiting; once the burst drains
        // the gate paces at 10 MB/s, so this reflects sustained gated throughput.
        val gate = RateGate(10L * 1024 * 1024)
        measure("acquire(1460B)", 1_000) {
            gate.acquireBlocking(1460)
        }
    }

    @Test fun `a wait is bounded and resumable`() {
        // A tiny rate with a large read must park the caller, and an interrupt must
        // release it promptly rather than waiting for the whole budget to accumulate.
        val gate = RateGate(1L)
        val start = System.nanoTime()
        val worker = Thread { gate.acquireBlocking(2 * 1024 * 1024) }
        worker.start()
        Thread.sleep(200)
        worker.interrupt()
        worker.join(5_000)
        val waited = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        assertTrue("interrupt must release a paced reader, still alive ${worker.isAlive}", !worker.isAlive)
        assertTrue("expected the interrupt to arrive after a short park, waited ${waited}ms", waited in 150..3_000)
    }

    @Test fun `a paced gate caps throughput near its rate`() {
        val gate = RateGate(2L * 1024 * 1024) // 2 MB/s
        val bytes = 4L * 1024 * 1024
        val start = System.nanoTime()
        gate.acquireBlocking(bytes.toInt())
        val waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        // 4MB at 2MB/s needs ~2s; allow scheduler slop on both sides.
        assertTrue("expected ~2000ms, waited ${waitedMs}ms", waitedMs in 1000..5000)
        assertEquals(2L * 1024 * 1024, gate.bytesPerSecond)
    }
}
