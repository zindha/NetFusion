package com.dzynova.netfusion.net

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.flow.MutableStateFlow

class DirtyFlushTest {

    @Test
    fun `an add during persistence stays pending for the next flush`() {
        val dirty = MutableStateFlow(true)
        flushIfDirty(dirty) {
            // A concurrent add lands after this flush claimed the dirty state.
            dirty.value = true
        }
        assertTrue(dirty.value)
    }

    @Test
    fun `a clean ledger does not persist`() {
        val dirty = MutableStateFlow(false)
        var persisted = false
        flushIfDirty(dirty) { persisted = true }
        assertFalse(persisted)
    }
}
