package com.dzynova.netfusion.model

/**
 * Centralized lifecycle for a [DownloadTask].
 *
 * Every legal status change lives in [transition] — one pure function from
 * (current status, action) to the next status. The engine no longer hand-copies
 * `.copy(status = …)` at each call site, so an illegal jump (e.g. resurrecting a
 * COMPLETED task back to DOWNLOADING) is impossible by construction: an action that
 * does not apply to the current status is a no-op that returns the status unchanged.
 *
 * The persisted [DownloadStatus] enum and its serialized names are unchanged, so
 * existing `downloads.json` files and the public [DownloadTask.isActive] /
 * [DownloadTask.isFinished] API stay byte-compatible.
 */
object DownloadLifecycle {

    /** Inputs that can change a task's status. */
    enum class Action { START, PROBE, PAUSE, RESUME, COMPLETE, FAIL, CANCEL }

    /**
     * The single source of truth for status changes. Returns the next status for
     * [action] applied at [status]; an action that does not apply returns [status].
     */
    fun transition(status: DownloadStatus, action: Action): DownloadStatus = when (action) {
        // START is the worker picking a task up out of the queue.
        Action.START -> if (status == DownloadStatus.QUEUED) DownloadStatus.PROBING else status
        // PROBE marks the pre-first-byte range/size check for a task that skipped it.
        Action.PROBE -> if (status == DownloadStatus.QUEUED) DownloadStatus.PROBING else status
        // PAUSE stops a running or waiting task; a finished task is unaffected.
        Action.PAUSE -> when (status) {
            DownloadStatus.QUEUED,
            DownloadStatus.PROBING,
            DownloadStatus.DOWNLOADING -> DownloadStatus.PAUSED
            else -> status
        }
        // RESUME (retry) re-queues a resting task; it never jumps straight to running,
        // so a revived task waits for the active slot like any new submission.
        Action.RESUME -> when (status) {
            DownloadStatus.PAUSED,
            DownloadStatus.FAILED,
            DownloadStatus.CANCELED -> DownloadStatus.QUEUED
            else -> status
        }
        Action.COMPLETE -> if (status == DownloadStatus.DOWNLOADING) DownloadStatus.COMPLETED else status
        Action.FAIL -> if (status == DownloadStatus.COMPLETED) status else DownloadStatus.FAILED
        Action.CANCEL -> when (status) {
            DownloadStatus.COMPLETED -> status
            else -> DownloadStatus.CANCELED
        }
    }

    // ---------------------------------------------------------------------------------
    // Derived predicates — the only place these status groupings are defined, so the
    // engine, repository, and UI cannot drift apart on what "active" or "finished" means.
    // ---------------------------------------------------------------------------------

    fun isActive(status: DownloadStatus): Boolean =
        status == DownloadStatus.DOWNLOADING || status == DownloadStatus.PROBING

    fun isFinished(status: DownloadStatus): Boolean = when (status) {
        DownloadStatus.COMPLETED, DownloadStatus.FAILED, DownloadStatus.CANCELED -> true
        else -> false
    }

    /** A terminal-failure state the user may restart (drives the Resume/Retry affordance). */
    fun isRevivable(status: DownloadStatus): Boolean = when (status) {
        DownloadStatus.PAUSED, DownloadStatus.FAILED, DownloadStatus.CANCELED -> true
        else -> false
    }

    /** Statuses that still need to occupy the worker loop / queue. */
    fun isPending(status: DownloadStatus): Boolean = when (status) {
        DownloadStatus.QUEUED, DownloadStatus.PROBING, DownloadStatus.DOWNLOADING -> true
        else -> false
    }

    /**
     * True when this task is a candidate for automatic resume after a reboot: it was
     * interrupted or failed transiently ([autoResume]), was not paused by the system
     * ([PauseReason], which requires an explicit resume), and is either resting or
     * already queued/running as a result of the auto-resume.
     */
    fun isBootResumeCandidate(task: DownloadTask): Boolean {
        if (!task.autoResume || PauseReason.isSystem(task.error)) return false
        return when (task.status) {
            DownloadStatus.PAUSED,
            DownloadStatus.FAILED,
            DownloadStatus.QUEUED,
            DownloadStatus.DOWNLOADING,
            DownloadStatus.PROBING -> true
            else -> false
        }
    }

    /** Explicit foreground recovery excludes manual pauses and ordinary failed downloads. */
    fun canRecover(task: DownloadTask): Boolean = task.status == DownloadStatus.PAUSED &&
        (task.autoResume || PauseReason.isSystem(task.error))

    /** A task that never finished and can be safely resumed after a process death. */
    fun isResumableAfterRestart(status: DownloadStatus): Boolean = when (status) {
        DownloadStatus.DOWNLOADING, DownloadStatus.PROBING, DownloadStatus.QUEUED -> true
        else -> false
    }
}
