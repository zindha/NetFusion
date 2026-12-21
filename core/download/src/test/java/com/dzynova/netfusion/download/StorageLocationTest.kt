package com.dzynova.netfusion.download

import org.junit.Assert.assertEquals
import org.junit.Test

class StorageLocationTest {

    @Test
    fun `primary storage tree ids get a readable folder label`() {
        assertEquals(
            "Internal storage/Download/NetFusion",
            treeLabelFromDocumentId("primary:Download/NetFusion"),
        )
        assertEquals("Internal storage", treeLabelFromDocumentId("primary:"))
    }

    @Test
    fun `removable volume ids keep their volume label`() {
        assertEquals(
            "Storage 1234-5678/Backups",
            treeLabelFromDocumentId("1234-5678:Backups"),
        )
    }

    @Test
    fun `opaque document ids fall back to the raw id`() {
        assertEquals("opaque-root", treeLabelFromDocumentId("opaque-root"))
    }
}
