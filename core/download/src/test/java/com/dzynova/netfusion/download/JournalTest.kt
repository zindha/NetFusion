package com.dzynova.netfusion.download

import com.dzynova.netfusion.model.Chunk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class JournalTest {

    @Test
    fun `restored nested splits cover every byte exactly once`() {
        val chunks = restoreChunkPlan(100, 100, listOf(Chunk(1, 60, 99), Chunk(2, 80, 99)))
        assertEquals(listOf(Chunk(0, 0, 59), Chunk(1, 60, 79), Chunk(2, 80, 99)), chunks)
        assertEquals(100L, chunks.sumOf { it.length })
        assertEquals(60L, chunks.filter { it.index == 0 }.sumOf { it.length })
    }

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `journal round trips`() {
        val dir = temporaryFolder.newFolder()
        val store = JournalStore(dir)
        val journal = DownloadJournal(
            url = "https://example.com/file.bin",
            etag = "\"abc\"",
            lastModified = "Tue, 01 Jan 2026 00:00:00 GMT",
            totalBytes = 123_456_789L,
            chunkSize = 8L * 1024 * 1024,
            completed = mutableListOf(0, 1, 7),
            tails = mutableListOf(
                Chunk(12, 90_000_000L, 100_000_000L),
                Chunk(13, 100_000_001L, 123_456_788L),
            ),
        )

        store.save("task-1", journal)
        val loaded = store.load("task-1")

        assertEquals(journal.url, loaded?.url)
        assertEquals(journal.etag, loaded?.etag)
        assertEquals(journal.totalBytes, loaded?.totalBytes)
        assertEquals(journal.chunkSize, loaded?.chunkSize)
        assertEquals(listOf(0, 1, 7), loaded?.completed)
        assertEquals(journal.tails, loaded?.tails)
    }

    @Test
    fun `missing journal returns null`() {
        assertNull(JournalStore(temporaryFolder.newFolder()).load("nope"))
    }

    @Test
    fun `delete removes the journal`() {
        val dir = temporaryFolder.newFolder()
        val store = JournalStore(dir)
        store.save("task-2", DownloadJournal(totalBytes = 10, chunkSize = 10))
        store.delete("task-2")
        assertNull(store.load("task-2"))
    }

    @Test
    fun `unknown or zero sized journal is discarded`() {
        val dir = temporaryFolder.newFolder()
        val store = JournalStore(dir)
        store.save("bad", DownloadJournal(totalBytes = 0, chunkSize = 0))
        assertNull(store.load("bad"))
    }
}
