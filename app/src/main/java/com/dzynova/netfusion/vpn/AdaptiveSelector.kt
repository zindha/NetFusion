package com.dzynova.netfusion.vpn

/** Smooth weighted round robin over policy-approved Android network handles. */
internal class AdaptiveSelector(private val nowMs: () -> Long) {
    private class State {
        var costMs = UNKNOWN_MS
        var updated: Long? = null
        var credit = 0.0

        // Reserve selection opportunities even after repeated timeouts.
        fun weight(fastest: Double) = (fastest / costMs).coerceAtLeast(0.25)

        fun expire(now: Long) {
            val last = updated ?: return
            if (now - last >= 60_000L) {
                updated = null
                costMs = UNKNOWN_MS
            }
        }
    }

    private val states = linkedMapOf<Long, State>()
    private var adaptive = false

    /** A null duration denotes a connect timeout. Ignore late results for removed networks. */
    @Synchronized
    fun record(handle: Long, durationMs: Long?) {
        if (!adaptive) return
        val state = states[handle] ?: return
        val now = nowMs()
        state.expire(now)
        val sample = durationMs?.coerceIn(10L, 2_000L)?.toDouble() ?: 2_000.0
        state.costMs = if (state.updated == null) sample else state.costMs * 0.75 + sample * 0.25
        state.updated = now
    }

    @Synchronized
    fun choose(eligible: List<Long>, enabled: Boolean): Long? {
        if (adaptive != enabled) {
            states.clear()
            adaptive = enabled
        }
        if (states.size != eligible.size || eligible.any { it !in states }) {
            states.keys.retainAll(eligible)
            eligible.forEach { states.getOrPut(it) { State() }.credit = 0.0 }
        }
        if (eligible.isEmpty()) return null
        val now = nowMs()
        states.values.forEach { it.expire(now) }
        val fastest = states.values.minOf { it.costMs }
        // Normalize to a mean of one. Equal weights then use exact whole-number credits,
        // avoiding floating-point tie breaks that could repeat a link on even rotation.
        val mean = states.values.sumOf { it.weight(fastest) } / states.size
        for (state in states.values) {
            state.credit += state.weight(fastest) / mean
        }
        val winner = states.maxBy { it.value.credit }
        winner.value.credit -= states.size.toDouble()
        return winner.key
    }

    private companion object {
        const val UNKNOWN_MS = 250.0
    }
}
