package com.dzynova.netfusion.download

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BoostControllerTest {

    private val controller = BoostController(
        addThresholdBps = 2L * 1024 * 1024,
        removeThresholdBps = 4L * 1024 * 1024,
        sustainMs = 10_000,
        removeSustainMs = 15_000,
    )

    @Test
    fun `no boost without a measurement`() {
        val t = 0L
        assertFalse(controller.evaluate(t, null))
        assertFalse(controller.isActive())
    }

    @Test
    fun `fast base link never boosts`() {
        val fast = 5L * 1024 * 1024
        assertFalse(controller.evaluate(0, fast))
        assertFalse(controller.evaluate(60_000, fast))
        assertFalse(controller.isActive())
    }

    @Test
    fun `slow base link boosts only after the sustain window`() {
        val slow = 1L * 1024 * 1024
        assertFalse(controller.evaluate(0, slow))
        assertFalse(controller.evaluate(5_000, slow))
        assertFalse(controller.isActive())
        assertTrue(controller.evaluate(10_000, slow))
        assertTrue(controller.isActive())
    }

    @Test
    fun `a recovery resets the low timer`() {
        val slow = 1L * 1024 * 1024
        val fast = 5L * 1024 * 1024
        assertFalse(controller.evaluate(0, slow))
        assertFalse(controller.evaluate(6_000, slow))
        assertFalse(controller.evaluate(7_000, fast))
        assertFalse(controller.evaluate(20_000, slow))
        assertFalse(controller.isActive())
    }

    @Test
    fun `boost holds inside the hysteresis band and stands down after recovery`() {
        val slow = 1L * 1024 * 1024
        val band = 3L * 1024 * 1024
        val fast = 5L * 1024 * 1024

        // Boost arms after the sustained low period.
        assertFalse(controller.evaluate(0, slow))
        assertTrue(controller.evaluate(10_000, slow))
        assertTrue(controller.isActive())
        // Between the thresholds: neither re-arm nor stand down.
        assertFalse(controller.evaluate(11_000, band))
        assertTrue(controller.isActive())
        // Above the remove threshold but inside the sustain window: still boosted.
        assertFalse(controller.evaluate(12_000, fast))
        assertTrue(controller.isActive())
        // Recovery sustained: stand down.
        assertFalse(controller.evaluate(27_000, fast))
        assertFalse(controller.isActive())
    }

    @Test
    fun `a dropped measurement holds the boosted state`() {
        val slow = 1L * 1024 * 1024
        assertFalse(controller.evaluate(0, slow))
        assertTrue(controller.evaluate(10_000, slow))
        // Base link vanished: the boost is exactly what is needed now.
        assertFalse(controller.evaluate(11_000, null))
        assertTrue(controller.isActive())
    }
}
