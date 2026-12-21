package com.dzynova.netfusion.download

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaStoreResumeTest {

    @Test
    fun `only same-sized reattached output may reuse journal`() {
        assertTrue(canResumeJournal(existing = true, outputResumed = true, sameGeometry = true))
        assertFalse(canResumeJournal(existing = true, outputResumed = false, sameGeometry = true))
        assertFalse(canResumeJournal(existing = true, outputResumed = true, sameGeometry = false))
        assertFalse(canResumeJournal(existing = false, outputResumed = true, sameGeometry = true))
    }
}
