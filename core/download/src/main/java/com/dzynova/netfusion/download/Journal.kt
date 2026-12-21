package com.dzynova.netfusion.download

import com.dzynova.netfusion.model.Chunk
import com.google.gson.Gson
import java.io.File
import java.io.IOException

/** Replay splits in index order so saved heads and tails form a disjoint byte partition. */
internal fun restoreChunkPlan(totalBytes: Long, chunkSize: Long, tails: List<Chunk>): List<Chunk> {
    val chunks = ChunkPlanner.plan(totalBytes, chunkSize).toMutableList()
    for (tail in tails.sortedBy { it.index }) {
        val parent = chunks.indexOfFirst { it.start < tail.start && it.endInclusive == tail.endInclusive }
        if (parent < 0 || chunks.any { it.index == tail.index } || tail.length <= 0L) {
            throw IOException("The saved chunk layout is invalid. Restart this download.")
        }
        chunks[parent] = chunks[parent].copy(endInclusive = tail.start - 1)
        chunks.add(tail)
    }
    return chunks
}

/**
 * Sidecar metadata that makes a killed process resumable. Chunks are recorded by index so
 * a restart never has to infer what was already written from file length alone.
 */
data class DownloadJournal(
    var version: Int = 1,
    var url: String = "",
    var etag: String? = null,
    var lastModified: String? = null,
    var totalBytes: Long = 0L,
    var chunkSize: Long = 0L,
    var completed: MutableList<Int> = mutableListOf(),
    /** Pending content URI (MediaStore item or chosen-folder document) holding partial output. */
    var outputUri: String? = null,
    /**
     * Tail chunks carved off in-flight chunks by straggler splits. The base plan is
     * deterministic from [totalBytes] + [chunkSize]; tails extend it, and their indices
     * continue after the base plan's last index.
     */
    var tails: MutableList<Chunk> = mutableListOf(),
)

class JournalStore(private val dir: File) {

    private val gson = Gson()

    fun load(id: String): DownloadJournal? {
        val file = fileFor(id)
        if (!file.exists()) return null
        return runCatching { gson.fromJson(file.readText(), DownloadJournal::class.java) }
            .getOrNull()
            ?.takeIf { it.totalBytes > 0L && it.chunkSize > 0L }
    }

    fun save(id: String, journal: DownloadJournal) {
        runCatching {
            dir.mkdirs()
            val target = fileFor(id)
            val tmp = File(dir, "${id}.nfmeta.tmp")
            tmp.writeText(gson.toJson(journal))
            if (target.exists() && !target.delete()) {
                target.writeText(gson.toJson(journal))
                tmp.delete()
                return
            }
            if (!tmp.renameTo(target)) {
                target.writeText(gson.toJson(journal))
                tmp.delete()
            }
        }
    }

    fun delete(id: String) {
        fileFor(id).delete()
        File(dir, "${id}.nfmeta.tmp").delete()
    }

    private fun fileFor(id: String) = File(dir, "$id.nfmeta")
}
