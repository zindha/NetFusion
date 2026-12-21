package com.dzynova.netfusion.download

import com.dzynova.netfusion.model.Chunk

object ChunkPlanner {
    private const val KB = 1024L
    private const val MB = 1024L * 1024L

    /**
     * Smaller chunks keep slow links from hoarding work; large files get bigger chunks so
     * request overhead stays negligible.
     */
    fun chunkSizeFor(totalBytes: Long): Long = when {
        totalBytes <= 0L -> 4L * MB
        totalBytes <= 16L * MB -> 1L * MB
        totalBytes <= 256L * MB -> 4L * MB
        else -> 8L * MB
    }

    fun plan(totalBytes: Long, chunkSize: Long): List<Chunk> {
        require(totalBytes > 0L) { "totalBytes must be positive" }
        val size = chunkSize.coerceAtLeast(256L * KB)
        val count = ((totalBytes + size - 1L) / size).toInt()
        return List(count) { index ->
            val start = index.toLong() * size
            Chunk(
                index = index,
                start = start,
                endInclusive = minOf(start + size - 1L, totalBytes - 1L),
            )
        }
    }

    fun bytesCovered(chunks: Collection<Chunk>): Long = chunks.sumOf { it.length }
}
