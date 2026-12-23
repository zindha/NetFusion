package com.dzynova.netfusion.download

import android.content.Context
import com.dzynova.netfusion.model.ActiveTransfer
import com.dzynova.netfusion.model.Chunk
import com.dzynova.netfusion.model.DownloadLifecycle
import com.dzynova.netfusion.model.DownloadStatus
import com.dzynova.netfusion.model.DownloadTask
import com.dzynova.netfusion.model.EngineState
import com.dzynova.netfusion.model.LinkIds
import com.dzynova.netfusion.model.LinkRate
import com.dzynova.netfusion.model.PauseReason
import com.dzynova.netfusion.net.AvailableLink
import com.dzynova.netfusion.net.LinkProvider
import com.dzynova.netfusion.net.TrafficLedger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.round

/**
 * The fusion downloader.
 *
 * Up to [AppSettings.parallelDownloads] tasks run at once, chunked over every link the user
 * allows. Work is pulled from a shared queue by per-link workers, so a fast link naturally
 * takes more chunks. Chunk failures are retried, a link that fails three times is dropped,
 * and the journal makes a kill resumable. Speed caps and byte budgets are shared across all
 * active tasks.
 */
class DownloadEngine(
    context: Context,
    private val repo: DownloadRepository,
    private val linkProvider: LinkProvider,
    private val ledger: TrafficLedger,
    private val settings: SettingsStore,
    private val scope: CoroutineScope,
    private val speedLimiter: SpeedLimiter = SpeedLimiter(),
) {
    private val prober = RemoteProber()
    private val store = DownloadStore(context) { settings.settings.value.downloadTreeUri }
    private val journalStore = JournalStore(store.dir)

    private val _state = MutableStateFlow(EngineState())
    val state: StateFlow<EngineState> = _state.asStateFlow()

    private val queue = Channel<String>(Channel.UNLIMITED)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val queuedIds = ConcurrentHashMap.newKeySet<String>()
    /** Due times for queued scheduled tasks; entries are removed when they leave the queue. */
    private val scheduled = ConcurrentHashMap<String, Long>()
    private val linkRate = ConcurrentHashMap<String, Long>()
    private val networkFailures = AtomicInteger()
    private val requestContexts = ConcurrentHashMap<String, DownloadRequestContext>()

    private val stateLock = Any()
    private val activeRuns = LinkedHashMap<String, ActiveRun>()
    private val runSequence = AtomicLong(0L)

    private var loopJob: Job? = null

    private enum class Control { PAUSE, CANCEL }

    private class ActiveRun(
        val taskId: String,
        val fileName: String,
        val order: Long,
    ) {
        @Volatile var job: Job? = null
        @Volatile var control: Control? = null
        @Volatile var pauseReason: String? = null
        @Volatile var bytesPerSecond: Long = 0L
        @Volatile var linkRates: List<LinkRate> = emptyList()
        val settled = AtomicBoolean(false)
    }

    /**
     * Set when Android withdrew the foreground allowance ([pauseAllForSystem]). The worker
     * loop refuses to start another transfer while it is set, because the foreground
     * service that a transfer needs cannot be started until the user asks again.
     */
    @Volatile
    private var systemHaltReason: String? = null

    /**
     * Apply a lifecycle [action] to a task through the repository. The next status is
     * decided by [DownloadLifecycle.transition] — an action that does not apply to the
     * task's current status leaves it (and its error) untouched. Returns true when the
     * status changed.
     */
    private suspend fun transition(
        id: String, action: DownloadLifecycle.Action, error: String? = null,
        recoveryOnly: Boolean = false,
    ): Boolean {
        var changed = false
        repo.update(id) {
            if (recoveryOnly && !DownloadLifecycle.canRecover(it)) return@update it
            val next = DownloadLifecycle.transition(it.status, action)
            if (next != it.status) {
                changed = true
                it.copy(status = next, error = error, autoResume = false)
            } else {
                it
            }
        }
        return changed
    }

    fun start() {
        if (loopJob?.isActive == true) return
        watchConnectivity()
        loopJob = scope.launch {
            var adaptive = AdaptiveParallelism()
            var sampleDue: Long? = null
            fun admissionLimit(): Int = settings.settings.value.let {
                if (it.adaptiveDownloads) adaptive.limit(it.parallelDownloads) else it.parallelDownloads
            }
            // Wake an idle queue on increases. Lower limits only affect new admissions.
            launch {
                settings.settings.map { it.parallelDownloads to it.adaptiveDownloads }.distinctUntilChanged().collect {
                    wake.trySend(Unit)
                }
            }
            while (isActive) {
                val halt = systemHaltReason
                val config = settings.settings.value
                val active = activeCount()
                if (!config.adaptiveDownloads || active == 0 || halt != null) {
                    adaptive = AdaptiveParallelism()
                    sampleDue = null
                    networkFailures.set(0)
                }
                if (config.adaptiveDownloads && halt == null && sampleDue?.let { System.nanoTime() - it >= 0 } == true) {
                    adaptive.sample(config.parallelDownloads, active, state.value.bytesPerSecond,
                        networkFailures.getAndSet(0), queuedIds.isNotEmpty())
                    sampleDue = null
                }
                if (halt != null) {
                    while (true) {
                        val id = queue.tryReceive().getOrNull() ?: break
                        queuedIds.remove(id)
                        scheduled.remove(id)
                        transition(id, DownloadLifecycle.Action.PAUSE, halt)
                    }
                    publishState()
                } else {
                    while (activeCount() < admissionLimit()) {
                        val id = queue.tryReceive().getOrNull() ?: break
                        // Wait until a schedule is due; the queue check stops a due-enqueue
                        // racing with the alarm between this check and dispatchQueued.
                        if (synchronized(stateLock) { queuedIds.add(id) }) {
                            val scheduledFor = scheduled[id]
                            if (scheduledFor != null && scheduledFor > System.currentTimeMillis()) continue
                        }
                        if (!dispatchQueued(id, admissionLimit())) break
                    }
                    // A scheduled task that is not in the dispatch queue yet still needs the
                    // worker awake at its due time.
                    val scheduleDelay = dueWithin()
                    if (scheduleDelay != null && halt == null) {
                        withTimeoutOrNull(scheduleDelay.coerceAtLeast(1L)) { wake.receive() }
                    } else if (config.adaptiveDownloads && config.parallelDownloads > 1 && halt == null && activeCount() > 0 &&
                        (queuedIds.isNotEmpty() || adaptive.testingExtraSlot)) {
                        val now = System.nanoTime()
                        val due = sampleDue ?: (now + 2_000_000_000L).also { sampleDue = it }
                        withTimeoutOrNull(((due - now) / 1_000_000L).coerceAtLeast(1L)) { wake.receive() }
                    } else {
                        sampleDue = null
                        networkFailures.set(0)
                        wake.receive()
                    }
                }
            }
        }
    }

    private fun activeCount(): Int = synchronized(stateLock) { activeRuns.size }

    private fun activeRunFor(taskId: String): ActiveRun? =
        synchronized(stateLock) { activeRuns[taskId] }

    /**
     * Starts a queued task in a free slot. Stale channel entries (paused, canceled, or a
     * duplicate from a pause/resume race) are discarded here before any socket opens.
     * Returns false when the id was re-queued to wait for an earlier run to finish.
     */
    private suspend fun dispatchQueued(id: String, limit: Int): Boolean {
        val halt = systemHaltReason
        if (halt != null) {
            queuedIds.remove(id)
            transition(id, DownloadLifecycle.Action.PAUSE, halt)
            publishState()
            return true
        }
        val task = repo.tasks.value.firstOrNull { it.id == id } ?: run {
            queuedIds.remove(id)
            scheduled.remove(id)
            return true
        }
        if (task.status != DownloadStatus.QUEUED) {
            queuedIds.remove(id)
            scheduled.remove(id)
            return true
        }
        val scheduledFor = scheduled[id]
        if (scheduledFor != null && scheduledFor > System.currentTimeMillis()) {
            // Still deferred. Keep the queued id and wait for the next schedule wake.
            queue.trySend(id)
            return true
        }
        if (activeCount() >= minOf(limit, settings.settings.value.parallelDownloads) || activeRunFor(id) != null) {
            // Keep the id queued; finishRun sends a wake when the slot/old run clears.
            queue.trySend(id)
            return false
        }
        queuedIds.remove(id)
        scheduled.remove(id)
        val run = ActiveRun(
            taskId = id,
            fileName = task.fileName,
            order = runSequence.incrementAndGet(),
        )
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                executeRun(run, task)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                markFailed(task.id, t)
            } finally {
                finishRun(run)
            }
        }
        run.job = job
        job.invokeOnCompletion { finishRun(run) }
        synchronized(stateLock) { activeRuns[id] = run }
        publishState()
        synchronized(stateLock) { job.start() }
        return true
    }

    private fun finishRun(run: ActiveRun) {
        val removed = synchronized(stateLock) { activeRuns.remove(run.taskId, run) }
        if (!removed) return
        if (run.control != null && !run.settled.get()) {
            // Cancelled before its body started: still settle the pause/cancel intent.
            scope.launch { settleControl(run) }
        }
        publishState()
        wake.trySend(Unit)
    }

    private fun publishState() {
        synchronized(stateLock) {
            val runs = activeRuns.values.sortedBy { it.order }
            val transfers = runs.map { run ->
                ActiveTransfer(
                    taskId = run.taskId,
                    fileName = run.fileName,
                    bytesPerSecond = run.bytesPerSecond,
                    linkRates = run.linkRates,
                )
            }
            val aggregated = LinkedHashMap<String, LongArray>()
            transfers.forEach { transfer ->
                transfer.linkRates.forEach { rate ->
                    val entry = aggregated.getOrPut(rate.linkId) { LongArray(2) }
                    entry[0] += rate.bytesPerSecond
                    entry[1] += rate.bytesTransferred
                }
            }
            val linkRates = aggregated.map { (id, values) ->
                LinkRate(linkId = id, bytesPerSecond = values[0], bytesTransferred = values[1])
            }
            linkRates.forEach { linkRate[it.linkId] = it.bytesPerSecond }
            val first = transfers.firstOrNull()
            _state.value = EngineState(
                activeTaskId = first?.taskId,
                activeFileName = first?.fileName,
                bytesPerSecond = transfers.sumOf { it.bytesPerSecond },
                linkRates = linkRates,
                queuedCount = queuedIds.size,
                activeTransfers = transfers,
            )
        }
    }

    /**
     * Resume-on-connectivity: when a link becomes usable, restart resting tasks that are
     * safe to continue. This rides the [LinkProvider] network callbacks (no always-on
     * service, no polling) and reuses [linkIsUsableForAutoResume], so the existing consent
     * and budget gates decide whether a link counts. Cellular always needs consent;
     * assist must also be enabled while an enabled fixed link is available.
     *
     * Only PAUSED and FAILED tasks are considered. A user-paused task stays paused until
     * they resume it; COMPLETED and CANCELED are never resurrected.
     */
    private fun watchConnectivity() {
        scope.launch {
            linkProvider.links.map { links ->
                links.values.any { linkIsUsableForAutoResume(it, settings.settings.value, links) }
            }
                .distinctUntilChanged()
                .collect { usable ->
                    if (!usable) return@collect
                    repo.tasks.value
                        .filter {
                            it.status == DownloadStatus.PAUSED || it.status == DownloadStatus.FAILED
                        }
                        // User/system pauses and permanent failures require an explicit retry.
                        .filter { it.autoResume && !isSystemPaused(it) }
                        .forEach { candidate ->
                            // retry() re-queues through the lifecycle and enqueues; the
                            // worker loop then re-checks usability before it runs.
                            retry(candidate.id)
                        }
                }
        }
    }

    /** True when Android itself paused this task, so a link change must not revive it. */
    private fun isSystemPaused(task: DownloadTask): Boolean =
        task.status == DownloadStatus.PAUSED && PauseReason.isSystem(task.error)

    private fun linkIsUsableForAutoResume(
        link: AvailableLink,
        settingsNow: AppSettings,
        links: Map<String, AvailableLink>,
    ): Boolean =
        settingsNow.isEnabled(link.id) &&
            (!link.isCellular || (settingsNow.cellularConsent &&
                (settingsNow.cellularAssist || links.values.none { !it.isCellular && settingsNow.isEnabled(it.id) }))) &&
            withinBudget(link, settingsNow)

    /** Probes [url], creates the task and puts it in the queue. Call from a background coroutine. */
    suspend fun submit(
        url: String,
        requestContext: DownloadRequestContext? = null,
        expectedSha256: String? = null,
        scheduledAt: Long? = null,
    ): DownloadTask {
        require(validOptionalSha256(expectedSha256.orEmpty())) { "Enter 64 hexadecimal characters for SHA-256." }
        if (scheduledAt != null) require(scheduledAt > System.currentTimeMillis()) {
            "Choose a future start time."
        }
        val parsedUrl = url.toHttpUrlOrNull() ?: throw IllegalArgumentException(
            "Only http and https links are supported.",
        )
        if (scheduledAt != null) {
            // Nothing network-dependent happens until the schedule is due: the
            // metadata probe and the link/budget checks run at start time.
            val task = DownloadTask(
                id = UUID.randomUUID().toString(),
                url = parsedUrl.toString(),
                expectedSha256 = expectedSha256?.trim()?.takeIf { it.isNotEmpty() }?.lowercase(),
                scheduledAt = scheduledAt,
                fileName = parsedUrl.pathSegments.lastOrNull().orEmpty().ifEmpty { "download" },
                status = DownloadStatus.QUEUED,
                createdAt = System.currentTimeMillis(),
            )
            repo.add(task)
            if (requestContext != null) requestContexts[task.id] = requestContext
            scheduled[task.id] = scheduledAt
            wake.trySend(Unit)
            publishState()
            return task
        }
        // The user asking for a new transfer is a foreground action, so it lifts a halt
        // left by an earlier refusal; if Android still refuses the start, the pause
        // comes straight back with SERVICE_REFUSED.
        systemHaltReason = null
        val settingsNow = settings.settings.value
        val linksNow = linkProvider.links.value
        val fixedUp = linksNow.values.any { !it.isCellular && settingsNow.isEnabled(it.id) }
        if (!fixedUp && !settingsNow.cellularConsent) {
            throw IOException("This would use mobile data. Allow it under Links first.")
        }
        val client = usableLinks().let { links -> links.firstOrNull { !it.isCellular } ?: links.firstOrNull() }?.client
            ?: throw IOException("No usable connection. Check your link settings and mobile-data budget.")

        val probe = prober.probe(url, requestContext?.clientFor(client) ?: client)
        val chunkSize = if (probe.supportsRanges) {
            ChunkPlanner.chunkSizeFor(probe.totalBytes)
        } else {
            probe.totalBytes
        }
        val totalChunks = if (probe.supportsRanges) {
            ChunkPlanner.plan(probe.totalBytes, chunkSize).size
        } else {
            1
        }

        val task = DownloadTask(
            id = UUID.randomUUID().toString(),
            url = probe.finalUrl,
            expectedSha256 = expectedSha256?.trim()?.takeIf { it.isNotEmpty() }?.lowercase(),
            fileName = probe.fileName,
            totalBytes = probe.totalBytes,
            chunkSize = chunkSize,
            totalChunks = totalChunks,
            status = DownloadStatus.QUEUED,
            etag = probe.etag,
            lastModified = probe.lastModified,
            contentType = probe.contentType,
            supportsRanges = probe.supportsRanges,
            createdAt = System.currentTimeMillis(),
        )
        repo.add(task)
        if (requestContext != null) requestContexts[task.id] = requestContext
        enqueue(task.id)
        return task
    }

    fun enqueue(id: String) {
        val added = synchronized(stateLock) {
            val existing = activeRuns[id]
            if (existing != null && existing.control == null) false else queuedIds.add(id)
        }
        if (!added) return
        scheduled.remove(id)
        queue.trySend(id)
        wake.trySend(Unit)
        publishState()
        scope.launch {
            repo.update(id) { if (it.scheduledAt == null) it else it.copy(scheduledAt = null) }
        }
    }

    fun pause(id: String) = pauseWith(id, reason = null)
    /**
     * A task's user-chosen start time. Queued tasks remain deferred until it is due;
     * [dueWithin] is the next wake delay, or null when nothing scheduled is waiting.
     */
    fun dueWithin(nowMs: Long = System.currentTimeMillis()): Long? =
        synchronized(stateLock) { scheduled.values.minOrNull() }?.let { (it - nowMs).coerceAtLeast(0L) }

    /**
     * Starts queued tasks whose schedule is due, then wakes the worker. Due ids move
     * from the schedule map into the dispatch queue, because a scheduled task that was
     * never enqueued cannot be seen by the queue-based worker loop.
     */
    fun startDue(nowMs: Long = System.currentTimeMillis()) {
        val due = synchronized(stateLock) {
            scheduled.keys.filter { scheduled[it] ?: Long.MAX_VALUE <= nowMs }
        }
        var woke = false
        due.forEach { id ->
            scheduled.remove(id)
            queue.trySend(id)
            woke = true
            // The start time is spent; drop it from the persisted task too.
            scope.launch {
                repo.update(id) { if (it.scheduledAt == null) it else it.copy(scheduledAt = null) }
            }
        }
        if (woke || due.isNotEmpty()) wake.trySend(Unit)
    }

    /** Moves a waiting schedule, or clears it with null. Returns the previous date. */
    fun reschedule(id: String, dueMs: Long?): Long? {
        require(dueMs == null || dueMs > System.currentTimeMillis()) { "Choose a future start time." }
        val previous = synchronized(stateLock) {
            val previous = scheduled[id]
            if (dueMs == null) scheduled.remove(id) else scheduled[id] = dueMs
            previous
        }
        if (previous == dueMs) return previous
        scope.launch {
            repo.update(id) { it.copy(scheduledAt = dueMs) }
        }
        // Wake the worker so dueWithin() recomputes; never force-start moved schedules.
        wake.trySend(Unit)
        publishState()
        return previous
    }

    /**
     * Pause because Android withdrew the foreground allowance ([PauseReason]). The reason
     * is written onto the task, which explains the pause in the UI and keeps
     * [watchConnectivity] from auto-resuming into a start the system would refuse.
     */
    fun pauseForSystem(id: String, reason: String) = pauseWith(id, reason)

    /**
     * Android withdrew the foreground allowance. Everything stops, not just running
     * transfers: queued ids are pulled out of the channel and marked PAUSED with [reason],
     * every active transfer is cancelled and journaled, and the worker loop refuses further
     * work until [resume], because a resume is the user's signal that NetFusion may ask for
     * a foreground service again.
     */
    fun pauseAllForSystem(reason: String) {
        systemHaltReason = reason
        val pending = queuedIds.toList()
        queuedIds.clear()
        while (queue.tryReceive().isSuccess) {
            // Drained: the ids are marked below instead of being run.
        }
        val active = synchronized(stateLock) { activeRuns.values.toList() }
        scope.launch {
            pending.forEach { id -> transition(id, DownloadLifecycle.Action.PAUSE, reason) }
            publishState()
        }
        active.forEach { run -> requestPause(run, reason) }
        publishState()
    }

    /** User-initiated resume; clears a system halt so the service start may be attempted again. */
    fun resume(id: String) {
        systemHaltReason = null
        retry(id)
    }

    /** A foreground gesture may lift an existing halt, but never a new refusal mid-batch. */
    fun resumeInterrupted(): Boolean {
        val candidates = repo.tasks.value.filter(DownloadLifecycle::canRecover)
        if (candidates.isEmpty()) return true
        if (usableLinks().isEmpty()) return false
        systemHaltReason = null
        scope.launch {
            for (task in candidates) {
                if (systemHaltReason != null || usableLinks().isEmpty()) break
                if (transition(task.id, DownloadLifecycle.Action.RESUME, recoveryOnly = true)) {
                    enqueue(task.id)
                }
            }
        }
        return true
    }

    private fun requestPause(run: ActiveRun, reason: String?) {
        run.pauseReason = reason
        run.control = Control.PAUSE
        run.job?.cancel()
    }

    private fun pauseWith(id: String, reason: String?) {
        val active = activeRunFor(id)
        if (active != null) {
            requestPause(active, reason)
        } else {
            queuedIds.remove(id)
            scheduled.remove(id)
            scope.launch {
                transition(id, DownloadLifecycle.Action.PAUSE, reason)
                publishState()
            }
        }
    }

    fun cancel(id: String) {
        requestContexts.remove(id)
        val active = activeRunFor(id)
        if (active != null) {
            active.control = Control.CANCEL
            active.job?.cancel()
        } else {
            queuedIds.remove(id)
            scheduled.remove(id)
            scope.launch {
                val path = repo.find(id)?.localPath
                store.deleteTaskFiles(id, path)
                repo.remove(id)
                publishState()
            }
        }
    }

    /** Immediate retry, also clearing a waiting schedule. */
    fun retry(id: String) {
        scheduled.remove(id)
        scope.launch {
            // RESUME re-queues a resting task (paused/failed/canceled); an already-running
            // or queued task is left alone, matching the lifecycle's guarded transition.
            transition(id, DownloadLifecycle.Action.RESUME)
            repo.update(id) { if (it.scheduledAt == null) it else it.copy(scheduledAt = null) }
            enqueue(id)
        }
    }

    fun remove(id: String) {
        requestContexts.remove(id)
        scheduled.remove(id)
        scope.launch {
            val path = repo.find(id)?.localPath
            store.deleteTaskFiles(id, path)
            repo.remove(id)
            publishState()
        }
    }

    fun shutdown() {
        loopJob?.cancel()
        val active = synchronized(stateLock) { activeRuns.values.toList() }
        active.forEach { it.job?.cancel() }
        linkProvider.stop()
    }

    // ------------------------------------------------------------------------------------

    private fun liveRunFor(task: DownloadTask): ActiveRun =
        activeRunFor(task.id) ?: ActiveRun(task.id, task.fileName, runSequence.incrementAndGet())

    private suspend fun runTask(task: DownloadTask) {
        executeRun(liveRunFor(task), task)
    }

    private suspend fun executeRun(run: ActiveRun, task: DownloadTask) {
        var journal: DownloadJournal? = null
        try {
            // A halt can land between the loop's check and this launch; refuse here too so
            // no socket is opened for a transfer that has no foreground service.
            systemHaltReason?.let { reason ->
                transition(task.id, DownloadLifecycle.Action.PAUSE, reason)
                return
            }
            var current = repo.find(task.id) ?: return
            if (!DownloadLifecycle.isPending(current.status)) return
            if (current.status == DownloadStatus.COMPLETED) return

            val linksNow = usableLinks()
            if (linksNow.isEmpty()) {
                throw ConnectionUnavailableException("No usable connection. Check Wi-Fi or mobile data.")
            }

            if (current.totalBytes <= 0L || current.chunkSize <= 0L) {
                transition(current.id, DownloadLifecycle.Action.PROBE)
                val probe = prober.probe(current.url, clientFor(current.id, linksNow.first()))
                val chunkSize = if (probe.supportsRanges) {
                    ChunkPlanner.chunkSizeFor(probe.totalBytes)
                } else {
                    probe.totalBytes
                }
                current = current.copy(
                    url = probe.finalUrl,
                    fileName = probe.fileName,
                    totalBytes = probe.totalBytes,
                    supportsRanges = probe.supportsRanges,
                    etag = probe.etag,
                    lastModified = probe.lastModified,
                    contentType = probe.contentType,
                    chunkSize = chunkSize,
                    totalChunks = if (probe.supportsRanges) {
                        ChunkPlanner.plan(probe.totalBytes, chunkSize).size
                    } else {
                        1
                    },
                )
                repo.update(current.id) {
                    it.copy(
                        url = current.url,
                        fileName = current.fileName,
                        totalBytes = current.totalBytes,
                        supportsRanges = current.supportsRanges,
                        etag = current.etag,
                        lastModified = current.lastModified,
                        contentType = current.contentType,
                        chunkSize = current.chunkSize,
                        totalChunks = current.totalChunks,
                    )
                }
            }

            if (!current.supportsRanges) {
                runSingleStream(current)
                return
            }

            val prepared = prepareOutput(current)
            journal = prepared.journal
            runRanged(current, prepared.journal, prepared.output)
        } catch (ce: CancellationException) {
            journal?.let { journalStore.save(task.id, it) }
            handleCancellation(task.id)
            throw ce
        } catch (t: Throwable) {
            if (t is RemoteChangedException || t is ChecksumMismatch) {
                journal = null
            } else {
                journal?.let { journalStore.save(task.id, it) }
            }
            markFailed(task.id, t)
        } finally {
            val status = repo.find(task.id)?.status
            if (status == null || status == DownloadStatus.COMPLETED || status == DownloadStatus.CANCELED) {
                journalStore.delete(task.id)
            } else {
                journal?.let { journalStore.save(task.id, it) }
            }
            run.bytesPerSecond = 0L
            run.linkRates = emptyList()
        }
    }

    private fun prepareOutput(task: DownloadTask): Prepared {
        val existing = journalStore.load(task.id)
        val output = store.openOutput(
            id = task.id,
            fileName = task.fileName,
            contentType = task.contentType,
            totalBytes = task.totalBytes,
            existingUri = existing?.outputUri,
        )
        val resumeExisting = canResumeJournal(
            existing = existing != null,
            outputResumed = output.resumed,
            sameGeometry = existing != null &&
                existing.totalBytes == task.totalBytes &&
                existing.chunkSize == task.chunkSize && existing.url == task.url &&
                existing.etag == task.etag && existing.lastModified == task.lastModified,
        )
        val journal = if (resumeExisting && existing != null) {
            existing.completed = CopyOnWriteArrayList(existing.completed)
            existing.tails = CopyOnWriteArrayList(existing.tails)
            existing.outputUri = output.uriString()
            existing
        } else {
            if (existing != null) journalStore.delete(task.id)
            DownloadJournal(
                url = task.url,
                etag = task.etag,
                lastModified = task.lastModified,
                totalBytes = task.totalBytes,
                chunkSize = task.chunkSize,
                completed = CopyOnWriteArrayList(),
                outputUri = output.uriString(),
                tails = CopyOnWriteArrayList(),
            )
        }
        // Persist before the first chunk lands so a kill can reattach to the output.
        journalStore.save(task.id, journal)
        return Prepared(journal, output)
    }

    private class Prepared(val journal: DownloadJournal, val output: DownloadStore.OutputTarget)

    private suspend fun runRanged(
        task: DownloadTask,
        journal: DownloadJournal,
        output: DownloadStore.OutputTarget,
    ) {
        val run = liveRunFor(task)
        val linkBytes = ConcurrentHashMap<String, AtomicLong>()
        // The base plan is deterministic; tails extend it with the chunks carved
        // off in-flight work by straggler splits in earlier attempts.
        val allChunks = restoreChunkPlan(task.totalBytes, task.chunkSize, journal.tails)
        val completed = ConcurrentHashMap.newKeySet<Int>()
        completed.addAll(journal.completed)
        val remaining = allChunks.filterNot { it.index in completed }
        val initialBytes = allChunks.filter { it.index in completed }.sumOf { it.length }
        val bytesWritten = AtomicLong(initialBytes)

        repo.update(task.id) {
            it.copy(status = DownloadStatus.DOWNLOADING, totalChunks = allChunks.size, error = null)
        }

        val finalSize = try {
            output.positionedChannel(task.totalBytes).use { channel ->
                coroutineScope {
                    val ticker = launch {
                        progressTicker(run, task, journal, completed,
                            ChunkPlanner.plan(task.totalBytes, task.chunkSize).size, bytesWritten, linkBytes)
                    }
                    try {
                        transferChunks(
                            task = task,
                            allChunks = allChunks,
                            remaining = remaining,
                            completed = completed,
                            bytesWritten = bytesWritten,
                            channel = channel,
                            journal = journal,
                            linkBytes = linkBytes,
                        )
                    } finally {
                        ticker.cancel()
                    }
                }
                channel.force(true)
                channel.size()
            }
        } finally {
            // The channel has closed the descriptor; release the target's wrapper too.
            output.close()
        }

        if (finalSize != task.totalBytes) {
            throw IOException("The downloaded file has the wrong size.")
        }
        val expectedChunks = ChunkPlanner.plan(task.totalBytes, task.chunkSize).size +
            journal.tails.size
        if (completed.size != expectedChunks) {
            throw IOException("Only ${completed.size} of $expectedChunks chunks completed.")
        }

        finalizeTask(task, output, expectedChunks)
    }

    private suspend fun progressTicker(
        run: ActiveRun,
        task: DownloadTask,
        journal: DownloadJournal,
        completed: MutableSet<Int>,
        baseChunkCount: Int,
        bytesWritten: AtomicLong,
        linkBytes: Map<String, AtomicLong>,
    ) {
        var lastNanos = System.nanoTime()
        var previous = mutableMapOf<String, Long>()
        var tick = 0
        while (currentCoroutineContext().isActive) {
            delay(500)
            val now = System.nanoTime()
            val seconds = (now - lastNanos) / 1_000_000_000.0
            lastNanos = now
            if (seconds <= 0.0) continue

            val rates = linkBytes.map { (id, counter) ->
                val current = counter.get()
                val before = previous[id] ?: current
                val rate = ((current - before) / seconds).toLong().coerceAtLeast(0L)
                LinkRate(linkId = id, bytesPerSecond = rate, bytesTransferred = current)
            }
            previous = rates.associate { it.linkId to it.bytesTransferred }.toMutableMap()
            run.bytesPerSecond = rates.sumOf { rate -> rate.bytesPerSecond }
            run.linkRates = rates
            publishState()
            ledger.flush()

            val done = bytesWritten.get()
            repo.update(task.id) {
                it.copy(
                    downloadedBytes = done,
                    finishedChunks = completed.size,
                    totalChunks = baseChunkCount + journal.tails.size,
                    status = DownloadStatus.DOWNLOADING,
                    wifiBytes = linkBytes[LinkIds.WIFI]?.get() ?: it.wifiBytes,
                    cellularBytes = linkBytes[LinkIds.CELLULAR]?.get() ?: it.cellularBytes,
                )
            }

            tick++
            if (tick % 6 == 0) {
                journalStore.save(task.id, journal)
            }
        }
    }

    private suspend fun transferChunks(
        task: DownloadTask,
        allChunks: List<Chunk>,
        remaining: List<Chunk>,
        completed: MutableSet<Int>,
        bytesWritten: AtomicLong,
        channel: FileChannel,
        journal: DownloadJournal,
        linkBytes: ConcurrentHashMap<String, AtomicLong>,
    ) = coroutineScope {
        if (remaining.isEmpty()) return@coroutineScope

        val settingsNow = settings.settings.value
        val globalGate = sharedGlobalGate(settingsNow)
        val gates = sharedLinkGates(settingsNow)

        val work = Channel<Chunk>(Channel.UNLIMITED)
        remaining.forEach { work.trySend(it) }
        val outstanding = AtomicInteger(remaining.size)
        val active = ConcurrentHashMap<String, AtomicInteger>()
        val chunkFailures = ConcurrentHashMap<Int, AtomicInteger>()
        val linkFailures = ConcurrentHashMap<String, AtomicInteger>()
        val badLinks = ConcurrentHashMap.newKeySet<String>()
        val fatal = AtomicReference<Throwable?>(null)
        val signal = Channel<Unit>(Channel.CONFLATED)
        // Straggler-split state: bytes received per in-flight chunk, the point an
        // owner must stop at once its tail is carved off, and which chunks are
        // currently owned by a worker.
        val chunkProgress = ConcurrentHashMap<Int, Long>()
        val cutoffs = ConcurrentHashMap<Int, Long>()
        val inFlight = ConcurrentHashMap<Int, Chunk>()
        val nextIndex = AtomicInteger((allChunks.maxOfOrNull { it.index } ?: -1) + 1)
        val boostCtl = BoostController()

        suspend fun runChunk(link: AvailableLink, chunk: Chunk) {
            inFlight[chunk.index] = chunk
            chunkProgress[chunk.index] = 0L
            try {
                fetchChunk(
                    task, link, chunk, channel, bytesWritten, linkBytes,
                    gates, globalGate, chunkProgress, cutoffs,
                )
                completed.add(chunk.index)
                journal.completed.add(chunk.index)
                outstanding.decrementAndGet()
                signal.trySend(Unit)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                currentCoroutineContext().ensureActive()
                bytesWritten.addAndGet(-(chunkProgress.remove(chunk.index) ?: 0L))
                if (fatal.get() != null) return
                if (t is ConnectionUnavailableException) {
                    work.trySend(chunk)
                    signal.trySend(Unit)
                    return
                }
                val attempts = chunkFailures
                    .computeIfAbsent(chunk.index) { AtomicInteger() }
                    .incrementAndGet()
                val linkTries = linkFailures
                    .computeIfAbsent(link.id) { AtomicInteger() }
                    .incrementAndGet()
                if (linkTries >= 3) badLinks.add(link.id)

                if (attempts >= 3 || t is RemoteChangedException) {
                    fatal.compareAndSet(null, t)
                } else {
                    delay(300L * attempts)
                    work.trySend(chunk)
                }
                signal.trySend(Unit)
            } finally {
                inFlight.remove(chunk.index)
            }
        }

        val dispatcher = launch {
            var lastBytes = bytesWritten.get()
            var lastProgressAt = System.currentTimeMillis()

            while (outstanding.get() > 0 && fatal.get() == null) {
                val live = settings.settings.value
                val healthy = linkProvider.links.value.values.filter { link ->
                    linkIsUsableForAutoResume(link, live, linkProvider.links.value) &&
                        link.id !in badLinks
                }

                if (healthy.isEmpty()) {
                    if (active.values.sumOf { it.get() } == 0) {
                        fatal.compareAndSet(null, ConnectionUnavailableException("No usable connection left."))
                        break
                    }
                } else {
                    // Cellular is a boost lane while a base link can work: it joins only
                    // after the base links stay slow, and stands down once they recover.
                    // With no usable base link it runs as the base itself. When the user
                    // picks the "always" mode, cellular fetches from the first byte.
                    val base = healthy.filter { !it.isCellular }
                    val allowed = if (base.isEmpty() || !live.cellularBoostOnly) {
                        healthy
                    } else {
                        val boosted = boostCtl.evaluate(
                            System.currentTimeMillis(),
                            base.mapNotNull { linkRate[it.id] }.takeIf { it.isNotEmpty() }?.sumOf { it },
                        )
                        if (boosted) healthy else base
                    }

                    var starved = false
                    val targets = allocateTargets(allowed)
                    for (link in allowed) {
                        val limit = targets[link.id] ?: 1
                        while (outstanding.get() > 0 &&
                            (active[link.id]?.get() ?: 0) < limit
                        ) {
                            val chunk = work.tryReceive().getOrNull()
                            if (chunk == null) {
                                starved = true
                                break
                            }
                            active.getOrPut(link.id) { AtomicInteger() }.incrementAndGet()
                            launch(Dispatchers.IO) {
                                try {
                                    runChunk(link, chunk)
                                } finally {
                                    active[link.id]?.decrementAndGet()
                                    signal.trySend(Unit)
                                }
                            }
                        }
                    }
                    // Workers idle over an empty queue: carve the tail off the largest
                    // in-flight chunk so a slow link cannot stretch the end of the run.
                    if (starved && outstanding.get() > 0 && fatal.get() == null) {
                        trySplitChunk(
                            task, journal, outstanding, inFlight, chunkProgress,
                            cutoffs, nextIndex, work,
                        )
                    }
                }

                withTimeoutOrNull(200L) { signal.receive() }

                val now = System.currentTimeMillis()
                if (bytesWritten.get() > lastBytes) {
                    lastBytes = bytesWritten.get()
                    lastProgressAt = now
                } else if (now - lastProgressAt > STALL_TIMEOUT_MS) {
                    fatal.compareAndSet(null, IOException("Transfer stalled for 45 seconds."))
                    break
                }
            }
        }

        dispatcher.join()
        fatal.get()?.let { throw it }
    }

    /**
     * Straggler fix ported from the Plexo engine: an idle worker takes over the tail of
     * the in-flight chunk with the most bytes left, splitting it at its progress midpoint.
     * The owner stops at the cut (its fetch loop clamps there); the tail is enqueued as a
     * new chunk whose index continues after the plan's, and the split is journaled so a
     * killed process resumes with the same geometry.
     */
    private suspend fun trySplitChunk(
        task: DownloadTask,
        journal: DownloadJournal,
        outstanding: AtomicInteger,
        inFlight: Map<Int, Chunk>,
        chunkProgress: Map<Int, Long>,
        cutoffs: ConcurrentHashMap<Int, Long>,
        nextIndex: AtomicInteger,
        work: Channel<Chunk>,
    ) {
        val snapshot = inFlight.mapValues { (index, chunk) ->
            (chunkProgress[index] ?: 0L) to chunk.length
        }
        val candidate = pickSplitCandidate(snapshot, cutoffs.keys) ?: return
        val chunk = inFlight[candidate] ?: return
        val done = chunkProgress[candidate] ?: 0L
        val left = chunk.length - done
        if (left <= SPLIT_THRESHOLD_BYTES) return
        val cut = chunk.start + done + left / 2
        // Atomic claim: only one splitter may carve this chunk. The owner may still read
        // past the cut inside the race window; it clamps at the cut, and both writers
        // produce identical bytes at the same offsets, so the file stays intact.
        if (cutoffs.putIfAbsent(candidate, cut) != null) return
        val tail = Chunk(nextIndex.getAndIncrement(), cut, chunk.endInclusive)
        journal.tails.add(tail)
        journalStore.save(task.id, journal)
        outstanding.incrementAndGet()
        work.trySend(tail)
        repo.update(task.id) {
            it.copy(status = DownloadStatus.DOWNLOADING, totalChunks = it.totalChunks + 1)
        }
    }

    private suspend fun fetchChunk(
        task: DownloadTask,
        link: AvailableLink,
        chunk: Chunk,
        channel: FileChannel,
        bytesWritten: AtomicLong,
        linkBytes: ConcurrentHashMap<String, AtomicLong>,
        gates: Map<String, RateGate>,
        globalGate: RateGate?,
        chunkProgress: ConcurrentHashMap<Int, Long>,
        cutoffs: Map<Int, Long>,
    ) {
        // When a straggler split carved this chunk's tail off, only the head is ours:
        // request exactly that range. A cutoff set mid-flight is honoured by the read loop.
        val initialCut = cutoffs[chunk.index]
        val rangeEnd = initialCut?.let { it - 1 } ?: chunk.endInclusive
        val request = Request.Builder()
            .url(task.url)
            .header("Range", "bytes=${chunk.start}-$rangeEnd")
            .header("Accept-Encoding", "identity")
            .header("User-Agent", RemoteProber.USER_AGENT)
            .apply {
                val validator = task.etag?.takeUnless { it.startsWith("W/", true) } ?: task.lastModified
                validator?.let { header("If-Range", it) }
            }
            .build()

        withResponse(clientFor(task.id, link).newCall(request)) { response ->
            if (response.code == 200) {
                if (task.etag != null || task.lastModified != null) throw RemoteChangedException()
                throw IOException("The server ignored the byte range.")
            }
            if (response.code != 206) {
                throw IOException("HTTP ${response.code} over ${link.label}.")
            }
            val range = ContentRange.parse(response.header("Content-Range"))
                ?: throw IOException("The server sent no Content-Range.")
            if (range.total != null && range.total != task.totalBytes) {
                throw RemoteChangedException()
            }
            if (range.start != chunk.start) {
                throw IOException("The server returned the wrong range.")
            }
            val etag = response.header("ETag")
            val lastModified = response.header("Last-Modified")
            if ((task.etag != null && etag != task.etag) ||
                (task.etag == null && task.lastModified != null && lastModified != task.lastModified)) {
                throw RemoteChangedException()
            }
            if (range.endInclusive != rangeEnd) throw IOException("The server returned the wrong range end.")
            val encoding = response.header("Content-Encoding")
            if (encoding != null && !encoding.equals("identity", true)) {
                throw IOException("The server compressed a byte-range response.")
            }

            val body = response.body ?: throw IOException("Empty response.")
            val gate = gates[link.id]
            body.byteStream().use { input ->
                val buffer = ByteArray(READ_BUFFER)
                var position = chunk.start
                var received = 0L
                while (true) {
                    val end = cutoffs[chunk.index]?.minus(1) ?: chunk.endInclusive
                    if (position > end) break
                    val limit = minOf(buffer.size.toLong(), end - position + 1).toInt()
                    val read = readFromLink(input, buffer, limit, link)
                    if (read == -1) break
                    if (read == 0) continue

                    // Another worker may claim this chunk's tail mid-flight: stop at the
                    // cut. Bytes past it are the tail worker's, at the same offsets.
                    val take = cutoffs[chunk.index]
                        ?.let { cut -> minOf(read.toLong(), (cut - position).coerceAtLeast(0L)).toInt() }
                        ?: read
                    if (take == 0) break

                    globalGate?.acquire(take)
                    gate?.acquire(take)

                    var offset = 0
                    while (offset < take) {
                        val written = channel.write(
                            ByteBuffer.wrap(buffer, offset, take - offset),
                            position + offset,
                        )
                        if (written <= 0) throw IOException("Could not write to storage.")
                        offset += written
                    }
                    position += take
                    received += take
                    chunkProgress[chunk.index] = received
                    bytesWritten.addAndGet(take.toLong())
                    linkBytes.computeIfAbsent(link.id) { AtomicLong() }.addAndGet(take.toLong())
                    if (received > chunk.length) {
                        throw IOException("The server sent more data than requested.")
                    }
                }
                val expected = (cutoffs[chunk.index] ?: (chunk.endInclusive + 1)) - chunk.start
                if (received < expected) {
                    throw IOException("Short chunk over ${link.label}: $received of $expected bytes.")
                }
                if (received > expected) {
                    // A split can race the last write; count its overlapped bytes only once.
                    bytesWritten.addAndGet(expected - received)
                    chunkProgress[chunk.index] = expected
                }
            }
        }
    }

    private suspend fun runSingleStream(task: DownloadTask) {
        val run = liveRunFor(task)
        // Single-stream has no bonding, so prefer the unmetered link when the boost
        // mode would otherwise leave cellular idle until Wi-Fi slows down.
        val candidates = usableLinks()
        val link = candidates.firstOrNull { !it.isCellular }
            ?: candidates.firstOrNull()
            ?: throw IOException("No usable connection.")
        // Streaming cannot resume: remove an earlier attempt's pending output first.
        store.deleteTaskFiles(task.id, task.localPath)
        val output = store.openOutput(
            id = task.id,
            fileName = task.fileName,
            contentType = task.contentType,
            totalBytes = task.totalBytes,
        )
        var published = false
        try {
            val settingsNow = settings.settings.value
            val globalGate = sharedGlobalGate(settingsNow)
            val linkGate = settingsNow.capFor(link.id)?.takeIf { it > 0L }?.let { cap ->
                sharedLinkGate(link.id, cap)
            }
            val startedAt = System.currentTimeMillis()
            val bytes = AtomicLong(0L)
            // A streaming response can supply the size omitted by the probe.
            var expectedBytes = task.totalBytes

            repo.update(task.id) {
                it.copy(status = DownloadStatus.DOWNLOADING, supportsRanges = false, error = null,
                    downloadedBytes = 0L, localPath = output.uriString())
            }

            val request = Request.Builder()
                .url(task.url)
                .header("Accept-Encoding", "identity")
                .header("User-Agent", RemoteProber.USER_AGENT)
                .build()

            withResponse(clientFor(task.id, link).newCall(request)) { response ->
                if (!response.isSuccessful) throw IOException("HTTP ${response.code}.")
                val body = response.body ?: throw IOException("Empty response.")
                expectedBytes = resolveExpectedBytes(expectedBytes, body.contentLength())
                if (expectedBytes != task.totalBytes) {
                    repo.update(task.id) { it.copy(totalBytes = expectedBytes) }
                }

                output.outputStream().use { stream ->
                    body.byteStream().use { input ->
                        val buffer = ByteArray(READ_BUFFER)
                        var lastPersist = System.currentTimeMillis()
                        while (true) {
                            if (expectedBytes > 0 && bytes.get() >= expectedBytes) break
                            val limit = if (expectedBytes > 0) {
                                minOf(buffer.size.toLong(), expectedBytes - bytes.get()).toInt()
                            } else buffer.size
                            val read = readFromLink(input, buffer, limit, link)
                            if (read == -1) break
                            if (read == 0) continue
                            globalGate?.acquire(read)
                            linkGate?.acquire(read)
                            stream.write(buffer, 0, read)
                            val done = bytes.addAndGet(read.toLong())

                            val now = System.currentTimeMillis()
                            if (now - lastPersist > 1000L) {
                                lastPersist = now
                                val elapsed = ((now - startedAt) / 1000.0).coerceAtLeast(0.001)
                                val rate = (done / elapsed).toLong()
                                run.bytesPerSecond = rate
                                run.linkRates = listOf(LinkRate(link.id, rate, done))
                                publishState()
                                ledger.flush()
                                repo.update(task.id) {
                                    it.copy(
                                        downloadedBytes = done,
                                        status = DownloadStatus.DOWNLOADING,
                                        wifiBytes = if (link.id == LinkIds.WIFI) done else it.wifiBytes,
                                        cellularBytes = if (link.id == LinkIds.CELLULAR) done else it.cellularBytes,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            var size = output.length()
            if (expectedBytes > 0L && bytes.get() != expectedBytes) throw IOException("The file ended early.")
            if (expectedBytes > 0L && size != expectedBytes) {
                // Give MediaStore a moment to settle before declaring the file short.
                delay(600)
                size = output.length()
            }
            if (expectedBytes > 0L && size != expectedBytes) throw IOException("The file ended early.")
            val localPath = output.verifyAndPublish(task.expectedSha256)
            published = true
            requestContexts.remove(task.id)
            journalStore.delete(task.id)
            repo.update(task.id) {
                it.copy(
                    status = DownloadStatus.COMPLETED,
                    localPath = localPath,
                    downloadedBytes = size,
                    totalBytes = if (expectedBytes > 0L) expectedBytes else size,
                    completedAt = System.currentTimeMillis(),
                    finishedChunks = 1,
                    error = null,
                )
            }
        } finally {
            output.close()
            if (!published) {
                output.delete()
                withContext(NonCancellable) {
                    repo.update(task.id) { it.copy(localPath = null, downloadedBytes = 0L) }
                }
            }
            run.bytesPerSecond = 0L
            run.linkRates = emptyList()
            ledger.flush()
        }
    }

    private suspend fun finalizeTask(
        task: DownloadTask,
        output: DownloadStore.OutputTarget,
        chunkCount: Int,
    ) {
        val localPath = output.verifyAndPublish(task.expectedSha256)
        requestContexts.remove(task.id)
        journalStore.delete(task.id)
        repo.update(task.id) {
            it.copy(
                status = DownloadStatus.COMPLETED,
                localPath = localPath,
                downloadedBytes = it.totalBytes,
                finishedChunks = chunkCount,
                completedAt = System.currentTimeMillis(),
                error = null,
            )
        }
        ledger.flush()
    }

    private suspend fun handleCancellation(id: String) {
        val run = activeRunFor(id) ?: ActiveRun(id, "", 0L)
        settleControl(run)
    }

    private suspend fun settleControl(run: ActiveRun) {
        if (!run.settled.compareAndSet(false, true)) return
        val reason = run.control
        val pauseError = run.pauseReason
        run.control = null
        run.pauseReason = null
        withContext(NonCancellable) {
            when (reason) {
                Control.CANCEL -> {
                    val path = runCatching { repo.find(run.taskId)?.localPath }.getOrNull()
                    store.deleteTaskFiles(run.taskId, path)
                    repo.remove(run.taskId)
                }
                else -> transition(run.taskId, DownloadLifecycle.Action.PAUSE, pauseError)
            }
        }
    }

    /** Shared with Fusion Routing so one cap covers downloads and relayed app traffic. */
    private fun sharedGlobalGate(settingsNow: AppSettings): RateGate? =
        speedLimiter.globalGate(settingsNow)

    private fun sharedLinkGates(settingsNow: AppSettings): Map<String, RateGate> =
        speedLimiter.linkGates(settingsNow)

    private fun sharedLinkGate(linkId: String, cap: Long): RateGate =
        speedLimiter.linkGate(linkId, cap)

    private suspend fun markFailed(id: String, throwable: Throwable) {
        val discard = throwable is RemoteChangedException || throwable is ChecksumMismatch
        if (discard) {
            store.deleteTaskFiles(id, null)
        }
        val message = when (throwable) {
            is RemoteChangedException -> "The file changed on the server. Retry to start again."
            is java.net.UnknownHostException -> "Could not reach the server."
            is java.net.SocketTimeoutException -> "The connection timed out."
            else -> throwable.message ?: "Download failed."
        }
        withContext(NonCancellable) {
            transition(id, DownloadLifecycle.Action.FAIL, error = message)
            repo.update(id) {
                if (discard) {
                    it.copy(totalBytes = 0L, chunkSize = 0L, downloadedBytes = 0L, finishedChunks = 0,
                        etag = null, lastModified = null, localPath = null, autoResume = false)
                } else {
                    it.copy(autoResume = throwable is java.net.UnknownHostException ||
                        throwable is java.net.SocketException || throwable is java.net.SocketTimeoutException ||
                        throwable is ConnectionUnavailableException)
                }
            }
        }
    }

    private fun usableLinks(): List<AvailableLink> {
        val settingsNow = settings.settings.value
        val all = linkProvider.links.value
        return all.values
            .filter { linkIsUsableForAutoResume(it, settingsNow, all) }
            .sortedByDescending { linkRate[it.id] ?: declaredBytesPerSecond(it) }
    }

    private fun withinBudget(link: AvailableLink, settingsNow: AppSettings): Boolean {
        if (!link.isCellular) return true
        val budget = settingsNow.cellularDailyBudgetBytes ?: return true
        return ledger.bytesToday(LinkIds.CELLULAR) < budget
    }

    /** Recheck policy and reserve the remaining body-byte budget before every read. */
    private suspend fun readFromLink(input: InputStream, buffer: ByteArray, limit: Int, link: AvailableLink): Int {
        currentCoroutineContext().ensureActive()
        val live = settings.settings.value
        val links = linkProvider.links.value
        if (links[link.id] == null || !linkIsUsableForAutoResume(link, live, links)) {
            throw ConnectionUnavailableException("This link is disabled, unavailable, or its mobile-data budget is exhausted.")
        }
        val reservation = ledger.reserveRead(link.id, limit, if (link.isCellular) live.cellularDailyBudgetBytes else null)
        if (reservation.bytes == 0) {
            reservation.complete(0)
            throw ConnectionUnavailableException("The mobile-data budget is exhausted.")
        }
        var actual = 0
        try {
            val read = input.read(buffer, 0, reservation.bytes)
            actual = read.coerceAtLeast(0)
            return read
        } finally {
            reservation.complete(actual)
        }
    }

    private fun allocateTargets(links: List<AvailableLink>): Map<String, Int> {
        if (links.isEmpty()) return emptyMap()
        if (links.size == 1) return mapOf(links.first().id to MAX_PER_LINK)

        val weights = links.associate {
            it.id to (linkRate[it.id] ?: declaredBytesPerSecond(it)).coerceAtLeast(1L)
        }
        val total = weights.values.sum().toDouble().coerceAtLeast(1.0)
        return links.associate { link ->
            val share = (weights[link.id] ?: 1L) / total
            link.id to round(MAX_TOTAL_WORKERS * share).toInt().coerceIn(1, MAX_PER_LINK)
        }
    }

    /** Keep cancellation attached until the response body has closed, including blocked reads. */
    private suspend fun <T> withResponse(call: Call, block: suspend (Response) -> T): T = coroutineScope {
        val cancellation = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                call.cancel()
            }
        }
        try {
            execute(call).use { block(it) }
        } catch (failure: IOException) {
            currentCoroutineContext().ensureActive()
            if (settings.settings.value.adaptiveDownloads &&
                (failure is java.net.SocketTimeoutException || failure is java.net.SocketException ||
                    failure is java.net.UnknownHostException)) {
                networkFailures.incrementAndGet()
            }
            throw failure
        } finally {
            cancellation.cancel()
        }
    }

    /** Suspend while waiting for response headers. */
    private suspend fun execute(call: Call): Response = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { runCatching { call.cancel() } }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                if (cont.isActive) cont.resume(response) else response.close()
            }
        })
    }

    private fun declaredBytesPerSecond(link: AvailableLink): Long {
        if (link.downKbps <= 0) return 2L * 1024L * 1024L
        return (link.downKbps.toLong() * 1000L / 8L).coerceAtLeast(128L * 1024L)
    }

    private fun clientFor(taskId: String, link: AvailableLink) =
        requestContexts[taskId]?.clientFor(link.client) ?: link.client

    private companion object {
        const val READ_BUFFER = 64 * 1024
        const val MAX_PER_LINK = 4
        const val MAX_TOTAL_WORKERS = 6
        const val STALL_TIMEOUT_MS = 45_000L
    }
}

class RemoteChangedException : IOException("The file changed on the server.")

private class ConnectionUnavailableException(message: String) : IOException(message)
