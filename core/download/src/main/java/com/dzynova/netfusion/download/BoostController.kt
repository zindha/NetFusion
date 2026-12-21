package com.dzynova.netfusion.download

/**
 * Explicit state machine for the metered-lane boost gate.
 *
 * Two states, one transition function:
 *  - [BoostState.Base]    — the metered lane is standing down. Tracks how long the
 *                           base links have measured under [BoostController.addThresholdBps].
 *  - [BoostState.Boosted] — the metered lane has joined. Tracks how long the base
 *                           links have measured over [BoostController.removeThresholdBps].
 *
 * The gap between the two thresholds is deliberate hysteresis — without it the metered
 * lane flaps on every wobble of the base link. A state may only leave via its own
 * sustain window, so the previous timer is meaningless in the other state; modelling
 * that as two exclusive states (rather than two timers + a boolean) makes an illegal
 * "boosted and arming" combination unrepresentable.
 */
sealed class BoostState {
    /** Standing down; [lowSinceMs] is when the current under-threshold run began, or null. */
    data class Base(val lowSinceMs: Long? = null) : BoostState()

    /** Joined; [highSinceMs] is when the current over-remove-threshold run began, or null. */
    data class Boosted(val highSinceMs: Long? = null) : BoostState()
}

/**
 * Hysteresis gate for adding a metered lane mid-transfer. The boost link joins only
 * after the base links' measured speed stays under [addThresholdBps] for [sustainMs],
 * and stands down once it recovers past [removeThresholdBps] for [removeSustainMs].
 * Ported from the Plexo engine.
 *
 * The gate is a pure [BoostState] machine; this class owns the current state and
 * exposes the same evaluate/isActive surface the engine has always used.
 */
internal class BoostController(
    private val addThresholdBps: Long = 2L * 1024 * 1024,
    private val removeThresholdBps: Long = 4L * 1024 * 1024,
    private val sustainMs: Long = 10_000,
    private val removeSustainMs: Long = 15_000,
) {
    private var state: BoostState = BoostState.Base()

    /**
     * Feed the base links' measured throughput in bytes/s. Null means no measurement
     * has landed yet: never boost on a guess. While boosted, a null reading holds the
     * state — a vanished base link is exactly when the boost is needed.
     *
     * @return true if the metered lane should be carrying work after this evaluation.
     */
    @Synchronized
    fun evaluate(now: Long, baseBytesPerSecond: Long?): Boolean {
        if (baseBytesPerSecond == null) return false
        val (next, boosted) = transition(state, now, baseBytesPerSecond)
        state = next
        return boosted
    }

    fun isActive(): Boolean = state is BoostState.Boosted

    /**
     * The whole machine in one pure function: (current state, now, measurement) ->
     * (next state, should the lane carry work).
     */
    internal fun transition(
        state: BoostState,
        now: Long,
        baseBytesPerSecond: Long,
    ): Pair<BoostState, Boolean> = when (state) {
        is BoostState.Base -> {
            if (baseBytesPerSecond >= addThresholdBps) {
                // Fast enough on its own: reset the low run, stay standing down.
                BoostState.Base() to false
            } else {
                val lowSince = state.lowSinceMs ?: now
                if (now - lowSince < sustainMs) {
                    BoostState.Base(lowSince) to false
                } else {
                    // Sustained low: arm the metered lane.
                    BoostState.Boosted() to true
                }
            }
        }
        is BoostState.Boosted -> {
            if (baseBytesPerSecond <= removeThresholdBps) {
                // Inside the hysteresis band (or still slow): the lane has nothing to
                // recover from yet, so it carries no work this tick — but it holds the
                // boosted state and resets the recovery run.
                BoostState.Boosted() to false
            } else {
                val highSince = state.highSinceMs ?: now
                if (now - highSince < removeSustainMs) {
                    BoostState.Boosted(highSince) to false
                } else {
                    // Recovery sustained: stand the lane down.
                    BoostState.Base() to false
                }
            }
        }
    }
}

/** Minimum bytes left in an in-flight chunk before a straggler split is worth it. */
internal const val SPLIT_THRESHOLD_BYTES = 2L * 1024 * 1024

/**
 * Picks the in-flight chunk worth splitting when workers idle over an empty queue:
 * the one with the most bytes left, provided it has not been split already and still
 * has more than [SPLIT_THRESHOLD_BYTES] to go. [inFlight] maps index to
 * (bytes received, chunk length).
 */
internal fun pickSplitCandidate(
    inFlight: Map<Int, Pair<Long, Long>>,
    alreadySplit: Set<Int>,
): Int? = inFlight
    .filter { (index, progress) ->
        index !in alreadySplit && progress.second - progress.first > SPLIT_THRESHOLD_BYTES
    }
    .maxByOrNull { it.value.second - it.value.first }?.key
