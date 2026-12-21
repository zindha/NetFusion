package com.dzynova.netfusion.net

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

class DirtyFlushTest {

    @Test
    fun `an add during persistence stays pending for the next flush`() {
        val dirty = AtomicBoolean(true)
        flushIfDirty(dirty) {
            // A concurrent add lands after this flush claimed the dirty state.
            dirty.set(true)
        }
        assertTrue(dirty.get())
    }

    @Test
    fun `a clean ledger does not persist`() {
        val dirty = AtomicBoolean(false)
        var persisted = false
        flushIfDirty(dirty) { persisted = true }
        assertFalse(persisted)
    }
}
