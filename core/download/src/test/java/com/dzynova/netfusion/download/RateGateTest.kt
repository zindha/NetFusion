package com.dzynova.netfusion.download

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Test

class RateGateTest {

    @Test
    fun `a read larger than the cap is eventually granted`() = runBlocking {
        // The second portion must wait for tokens instead of being discarded.
        val gate = RateGate(bytesPerSecond = 1_024L)

        val result = withTimeoutOrNull(2_000) {
            gate.acquire(bytes = 1_536)
        }

        assertNotNull("acquire hung on an oversized read", result)
    }

    @Test
    fun `a small read returns immediately when tokens are available`() = runBlocking {
        val gate = RateGate(bytesPerSecond = 1_000_000L)

        val result = withTimeoutOrNull(2_000) {
            gate.acquire(bytes = 1_000)
        }

        assertNotNull(result)
    }

    @Test
    fun `speed limiter returns the same gate for the same cap and replaces it when the cap changes`() {
        val limiter = SpeedLimiter()
        val settings = AppSettings(
            wifiCapBytesPerSecond = 64 * 1024,
            cellularCapBytesPerSecond = 32 * 1024,
        )
        assertSame(limiter.linkGate("wifi", 64 * 1024), limiter.linkGate("wifi", 64 * 1024))
        val firstGlobal = limiter.globalGate(settings.copy(globalCapBytesPerSecond = 128 * 1024))
        val secondGlobal = limiter.globalGate(settings.copy(globalCapBytesPerSecond = 128 * 1024))
        assertSame(firstGlobal, secondGlobal)
        val raisedGlobal = limiter.globalGate(settings.copy(globalCapBytesPerSecond = 256 * 1024))
        assertNotNull(raisedGlobal)
        assertNotSame(firstGlobal, raisedGlobal)
    }

}
