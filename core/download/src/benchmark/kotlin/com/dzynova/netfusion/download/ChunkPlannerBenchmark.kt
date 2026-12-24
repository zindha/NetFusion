package com.dzynova.netfusion.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM-only probes for download admission planning and rate gating. These run on
 * the desktop JVM and are NOT representative of on-device Android throughput.
 */
class ChunkPlannerBenchmark {

    private fun measure(label: String, floorOpsPerSecond: Long, block: () -> Unit): Long {
        repeat(2_000) { block() }
        val runs = 50_000
        val start = System.nanoTime()
        repeat(runs) { block() }
        val elapsedNanos = System.nanoTime() - start
        val opsPerSecond = runs * 1_000_000_000L / elapsedNanos.coerceAtLeast(1)
        println("ChunkPlannerBenchmark $label: $opsPerSecond ops/s")
        assert(opsPerSecond >= floorOpsPerSecond) {
            "$label regressed: $opsPerSecond ops/s is below the $floorOpsPerSecond floor."
        }
        return opsPerSecond
    }

    @Test fun `chunk sizing stays fast across file sizes`() {
        val sizes = listOf(1L, 1 shl 20, 100L * 1024 * 1024, 4L * 1024 * 1024 * 1024)
        measure("chunkSizeFor", 100_000) {
            sizes.forEach { ChunkPlanner.chunkSizeFor(it) }
        }
    }

    @Test fun `planning a large file stays fast`() {
        val total = 512L * 1024 * 1024
        measure("plan(512MB)", 5_000) {
            val chunks = ChunkPlanner.plan(total, 8 * 1024 * 1024)
            assertEquals(64, chunks.size)
        }
    }

    @Test fun `plans cover every byte exactly once`() {
        val chunks = ChunkPlanner.plan(1000, 256 * 1024)
        assertEquals(1, chunks.size)
        assertEquals(1000L, ChunkPlanner.bytesCovered(chunks))
        val multi = ChunkPlanner.plan(9L * 1024 * 1024, 4 * 1024 * 1024)
        assertTrue(multi.size > 1)
        assertEquals(9L * 1024 * 1024, ChunkPlanner.bytesCovered(multi))
    }
}
