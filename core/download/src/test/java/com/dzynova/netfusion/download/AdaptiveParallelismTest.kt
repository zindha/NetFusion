package com.dzynova.netfusion.download

import org.junit.Assert.assertEquals
import org.junit.Test

class AdaptiveParallelismTest {
    @Test fun `additional files are kept only when throughput improves`() {
        val adaptive = AdaptiveParallelism()
        assertEquals(1, adaptive.limit(3))
        repeat(2) { adaptive.sample(3, 1, 100, 0) }
        assertEquals(2, adaptive.limit(3))
        repeat(2) { adaptive.sample(3, 2, 160, 0) }
        assertEquals(3, adaptive.limit(3))
        repeat(2) { adaptive.sample(3, 3, 162, 0) }
        assertEquals(2, adaptive.limit(3))
        repeat(4) { adaptive.sample(3, 2, 160, 0) }
        assertEquals(2, adaptive.limit(3))
    }

    @Test fun `repeated network failures reduce admissions and configured limit always wins`() {
        val adaptive = AdaptiveParallelism()
        repeat(2) { adaptive.sample(5, 1, 100, 0) }
        assertEquals(2, adaptive.limit(5))
        adaptive.sample(5, 2, 160, 2)
        assertEquals(1, adaptive.limit(5))
        repeat(5) { adaptive.sample(5, 1, 100, 0) }
        repeat(2) { adaptive.sample(5, 1, 100, 0) }
        assertEquals(2, adaptive.limit(5))
        assertEquals(1, adaptive.limit(1))
    }

    @Test fun `stalled and underfilled slots do not trigger expansion`() {
        val adaptive = AdaptiveParallelism()
        repeat(5) { adaptive.sample(5, 1, 0, 0) }
        assertEquals(1, adaptive.limit(5))
        repeat(2) { adaptive.sample(5, 1, 100, 0) }
        repeat(4) { adaptive.sample(5, 1, 200, 0) }
        assertEquals(2, adaptive.limit(5))
    }

    @Test fun `trial ends when files finish and the queue empties`() {
        val adaptive = AdaptiveParallelism()
        repeat(2) { adaptive.sample(3, 1, 100, 0) }
        adaptive.sample(3, 1, 160, 0, queued = false)
        assertEquals(1, adaptive.limit(3))
    }
}
