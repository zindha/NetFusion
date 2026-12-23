package com.dzynova.netfusion.model

/** Physical transport that can carry a socket. */
enum class Transport { WIFI, CELLULAR, ETHERNET, OTHER }

object LinkIds {
    const val WIFI = "wifi"
    const val CELLULAR = "cellular"
    const val ETHERNET = "ethernet"
}

/**
 * A link as the UI sees it. Rates are measured by the engine; the rest comes from
 * ConnectivityManager and local settings.
 */
data class LinkSnapshot(
    val id: String,
    val label: String,
    val transport: Transport,
    val available: Boolean,
    val metered: Boolean,
    val validated: Boolean,
    val downKbps: Int,
    val upKbps: Int,
    val enabled: Boolean = true,
    val bytesPerSecond: Long = 0,
    val bytesTransferred: Long = 0,
    val bytesToday: Long = 0,
    val capBytesPerSecond: Long? = null,
    val dailyBudgetBytes: Long? = null,
) {
    val isCellular: Boolean get() = transport == Transport.CELLULAR
}

enum class DownloadStatus { QUEUED, PROBING, DOWNLOADING, PAUSED, COMPLETED, FAILED, CANCELED }

data class DownloadTask(
    val id: String = "",
    val url: String = "",
    val fileName: String = "",
    val totalBytes: Long = 0L,
    val downloadedBytes: Long = 0L,
    val chunkSize: Long = 0L,
    val totalChunks: Int = 0,
    val finishedChunks: Int = 0,
    val status: DownloadStatus = DownloadStatus.QUEUED,
    val error: String? = null,
    val etag: String? = null,
    val lastModified: String? = null,
    val contentType: String? = null,
    val localPath: String? = null,
    val supportsRanges: Boolean = true,
    val createdAt: Long = 0L,
    val completedAt: Long? = null,
    val wifiBytes: Long = 0L,
    val cellularBytes: Long = 0L,
    /** Only interrupted/network-failed transfers may restart on connectivity changes. */
    val autoResume: Boolean = false,
    val expectedSha256: String? = null,
    /** Optional one-time start date. Queued tasks remain deferred until it is due. */
    val scheduledAt: Long? = null,
) {
    val progress: Float
        get() = if (totalBytes <= 0L) 0f else (downloadedBytes.toFloat() / totalBytes).coerceIn(0f, 1f)

    val isActive: Boolean
        get() = DownloadLifecycle.isActive(status)

    val isFinished: Boolean
        get() = DownloadLifecycle.isFinished(status)

    /** True when the user may restart this task (drives the Resume/Retry affordance). */
    val isRevivable: Boolean
        get() = DownloadLifecycle.isRevivable(status)

    /** Which Downloads-screen section this task belongs to (derived display-state). */
    val section: TaskSection
        get() = when {
            isActive -> TaskSection.ACTIVE
            status == DownloadStatus.QUEUED ||
                status == DownloadStatus.PAUSED ||
                status == DownloadStatus.FAILED -> TaskSection.QUEUE
            else -> TaskSection.FINISHED
        }
}

/** Derived display grouping for the Downloads screen (not persisted). */
enum class TaskSection { ACTIVE, QUEUE, FINISHED }

data class Chunk(val index: Int, val start: Long, val endInclusive: Long) {
    val length: Long get() = endInclusive - start + 1L
}

data class LinkRate(
    val linkId: String,
    val bytesPerSecond: Long,
    val bytesTransferred: Long,
)

/** Live stats for one task while it occupies a parallel transfer slot. */
data class ActiveTransfer(
    val taskId: String,
    val fileName: String,
    val bytesPerSecond: Long = 0L,
    val linkRates: List<LinkRate> = emptyList(),
)

data class EngineState(
    val activeTaskId: String? = null,
    val activeFileName: String? = null,
    val bytesPerSecond: Long = 0L,
    val linkRates: List<LinkRate> = emptyList(),
    val queuedCount: Int = 0,
    /** Every running transfer, in slot-start order; [activeTaskId] is the first entry. */
    val activeTransfers: List<ActiveTransfer> = emptyList(),
) {
    val running: Boolean get() = activeTransfers.isNotEmpty() || activeTaskId != null

    val activeTaskIds: Set<String>
        get() = activeTransfers.mapTo(LinkedHashSet()) { it.taskId }
            .apply { activeTaskId?.let { add(it) } }

    fun transferFor(taskId: String): ActiveTransfer? =
        activeTransfers.firstOrNull { it.taskId == taskId }
}
