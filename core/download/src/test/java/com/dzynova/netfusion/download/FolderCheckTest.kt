package com.dzynova.netfusion.download

import java.io.File
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class FolderCheckTest {
    @Test fun `random writes survive reopening before cleanup and grant`() {
        val file = File.createTempFile("netfusion", ".tmp")
        try {
            var granted = false
            val result = checkFolder(
                create = { file },
                write = { it.outputStream().use { stream -> writeProbe(stream.channel) } },
                read = { it.inputStream() }, delete = { it.delete() },
                persist = { assertFalse(file.exists()); granted = true },
            )
            assertNull(result)
            assertTrue(granted)
        } finally { file.delete() }
    }

    @Test fun `failed writes or wrong readback still delete and never persist`() {
        for (throws in listOf(true, false)) {
            var deleted = false
            val result = checkFolder(
                create = { "probe" }, write = { if (throws) throw IOException() },
                read = { byteArrayOf(0, 0).inputStream() }, delete = { deleted = true; true },
                persist = { fail() },
            )
            assertTrue(deleted)
            assertEquals(FolderFailure.ACCESS, result)
        }
    }

    @Test fun `cleanup and persistent grant failures prevent acceptance`() {
        fun check(deleted: Boolean) = checkFolder(
            create = { "probe" }, write = {}, read = { byteArrayOf(1, 2).inputStream() },
            delete = { deleted }, persist = { assertTrue(deleted); throw SecurityException() },
        )
        assertEquals(FolderFailure.CLEANUP, check(false))
        assertEquals(FolderFailure.PERMISSION, check(true))
    }
}
