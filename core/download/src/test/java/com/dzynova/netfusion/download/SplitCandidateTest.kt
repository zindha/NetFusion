package com.dzynova.netfusion.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SplitCandidateTest {

    @Test
    fun `picks the in-flight chunk with the most bytes left`() {
        val inFlight = mapOf(
            3 to (1L * 1024 * 1024 to 8L * 1024 * 1024), // 7 MB left
            5 to (7L * 1024 * 1024 to 8L * 1024 * 1024), // 1 MB left
            2 to (0L to 6L * 1024 * 1024),               // 6 MB left
        )
        assertEquals(3, pickSplitCandidate(inFlight, alreadySplit = emptySet()))
    }

    @Test
    fun `skips chunks already split`() {
        val inFlight = mapOf(3 to (0L to 8L * 1024 * 1024))
        assertNull(pickSplitCandidate(inFlight, alreadySplit = setOf(3)))
    }

    @Test
    fun `skips chunks with too little left`() {
        val inFlight = mapOf(
            1 to (7L * 1024 * 1024 to 8L * 1024 * 1024), // 1 MB left
        )
        assertNull(pickSplitCandidate(inFlight, alreadySplit = emptySet()))
    }

    @Test
    fun `no in-flight work means no candidate`() {
        assertNull(pickSplitCandidate(emptyMap(), alreadySplit = emptySet()))
    }
}
