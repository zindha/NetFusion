package com.dzynova.netfusion.download

/** Queue admission policy, owned by the scheduler coroutine. Active transfers are left alone. */
internal class AdaptiveParallelism {
    private var target = 1
    private var baseline: Double? = null
    private var samples = 0
    private var rateSum = 0.0
    private var cooldown = 0

    val testingExtraSlot: Boolean get() = baseline != null

    fun limit(configured: Int): Int = minOf(target, configured)

    fun sample(configured: Int, active: Int, rate: Long, failures: Int, queued: Boolean = true) {
        if (target > configured) {
            target = configured
            baseline = null
            clearSamples()
        }
        if (failures >= 2) {
            backOff()
            return
        }
        if (active != target) {
            if (!queued && testingExtraSlot) {
                // The trial ran out of work before it could be compared to the baseline.
                target--
                baseline = null
            }
            clearSamples()
            return
        }
        if (cooldown > 0) {
            cooldown--
            return
        }
        rateSum += rate
        if (++samples < 2) return
        val average = rateSum / samples
        clearSamples()
        val previous = baseline
        baseline = null
        when {
            previous != null && average < previous * 1.15 -> backOff()
            average == 0.0 && target > 1 -> backOff()
            queued && average > 0 && target < configured -> {
                baseline = average
                target++
            }
        }
    }

    private fun backOff() {
        target = (target - 1).coerceAtLeast(1)
        baseline = null
        cooldown = 5
        clearSamples()
    }

    private fun clearSamples() {
        samples = 0
        rateSum = 0.0
    }
}
