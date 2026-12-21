package com.dzynova.netfusion.download

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A single-stream transfer whose probe reported no (or a stale) size learns the real
 * size from the streaming response. The end-of-run check must compare against that
 * value, not the probe's.
 */
class SingleStreamSizeTest {

    @Test
    fun `reported length wins over the probe`() {
        assertEquals(2_048L, resolveExpectedBytes(probeTotal = 0L, reported = 2_048L))
        assertEquals(9_000L, resolveExpectedBytes(probeTotal = 4_096L, reported = 9_000L))
    }

    @Test
    fun `probe total is kept when the response reports nothing`() {
        assertEquals(4_096L, resolveExpectedBytes(probeTotal = 4_096L, reported = -1L))
        assertEquals(4_096L, resolveExpectedBytes(probeTotal = 4_096L, reported = 0L))
    }
}
