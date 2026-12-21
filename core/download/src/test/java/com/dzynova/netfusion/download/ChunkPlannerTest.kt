package com.dzynova.netfusion.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChunkPlannerTest {

    @Test
    fun `plan covers the file exactly`() {
        val total = 20L * 1024 * 1024 + 137
        val chunks = ChunkPlanner.plan(total, 4L * 1024 * 1024)

        assertEquals(total, ChunkPlanner.bytesCovered(chunks))
        assertEquals(0L, chunks.first().start)
        assertEquals(total - 1, chunks.last().endInclusive)
    }

    @Test
    fun `chunks are contiguous and do not overlap`() {
        val chunks = ChunkPlanner.plan(100_000_003L, 1_000_000L)
        chunks.zipWithNext().forEach { (a, b) ->
            assertEquals(a.endInclusive + 1, b.start)
        }
        chunks.forEachIndexed { index, chunk -> assertEquals(index, chunk.index) }
    }

    @Test
    fun `exact multiple produces no empty tail chunk`() {
        val total = 8L * 1024 * 1024
        val chunks = ChunkPlanner.plan(total, 4L * 1024 * 1024)
        assertEquals(2, chunks.size)
        assertEquals(total, ChunkPlanner.bytesCovered(chunks))
    }

    @Test
    fun `chunk size grows with file size`() {
        val small = ChunkPlanner.chunkSizeFor(4L * 1024 * 1024)
        val medium = ChunkPlanner.chunkSizeFor(100L * 1024 * 1024)
        val large = ChunkPlanner.chunkSizeFor(4L * 1024 * 1024 * 1024)

        assertTrue(small < medium)
        assertTrue(medium < large)
        assertTrue(large <= 8L * 1024 * 1024)
    }

    @Test
    fun `tiny chunk size is clamped`() {
        val chunks = ChunkPlanner.plan(10_000L, 1L)
        assertTrue(chunks.size <= 40)
        assertEquals(10_000L, ChunkPlanner.bytesCovered(chunks))
    }
}
