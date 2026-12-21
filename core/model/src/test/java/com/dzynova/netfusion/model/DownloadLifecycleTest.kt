package com.dzynova.netfusion.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadLifecycleTest {

    private val all = DownloadStatus.values().toList()

    // ---------------------------------------------------------------------------------
    // transition — the guarded, centralized state table
    // ---------------------------------------------------------------------------------

    @Test
    fun `start moves only a queued task to probing`() {
        assertEquals(DownloadStatus.PROBING, DownloadLifecycle.transition(DownloadStatus.QUEUED, DownloadLifecycle.Action.START))
        // Every other status is left alone — a running/finished task is not re-probed.
        all.filter { it != DownloadStatus.QUEUED }.forEach {
            assertEquals("START from $it", it, DownloadLifecycle.transition(it, DownloadLifecycle.Action.START))
        }
    }

    @Test
    fun `probe moves only a queued task to probing`() {
        assertEquals(DownloadStatus.PROBING, DownloadLifecycle.transition(DownloadStatus.QUEUED, DownloadLifecycle.Action.PROBE))
        all.filter { it != DownloadStatus.QUEUED }.forEach {
            assertEquals("PROBE from $it", it, DownloadLifecycle.transition(it, DownloadLifecycle.Action.PROBE))
        }
    }

    @Test
    fun `pause stops a running or waiting task but never a finished one`() {
        assertEquals(DownloadStatus.PAUSED, DownloadLifecycle.transition(DownloadStatus.QUEUED, DownloadLifecycle.Action.PAUSE))
        assertEquals(DownloadStatus.PAUSED, DownloadLifecycle.transition(DownloadStatus.PROBING, DownloadLifecycle.Action.PAUSE))
        assertEquals(DownloadStatus.PAUSED, DownloadLifecycle.transition(DownloadStatus.DOWNLOADING, DownloadLifecycle.Action.PAUSE))
        // Terminal states are unaffected.
        assertEquals(DownloadStatus.COMPLETED, DownloadLifecycle.transition(DownloadStatus.COMPLETED, DownloadLifecycle.Action.PAUSE))
        assertEquals(DownloadStatus.FAILED, DownloadLifecycle.transition(DownloadStatus.FAILED, DownloadLifecycle.Action.PAUSE))
        assertEquals(DownloadStatus.CANCELED, DownloadLifecycle.transition(DownloadStatus.CANCELED, DownloadLifecycle.Action.PAUSE))
    }

    @Test
    fun `resume re-queues a resting task but never jumps straight to running`() {
        assertEquals(DownloadStatus.QUEUED, DownloadLifecycle.transition(DownloadStatus.PAUSED, DownloadLifecycle.Action.RESUME))
        assertEquals(DownloadStatus.QUEUED, DownloadLifecycle.transition(DownloadStatus.FAILED, DownloadLifecycle.Action.RESUME))
        assertEquals(DownloadStatus.QUEUED, DownloadLifecycle.transition(DownloadStatus.CANCELED, DownloadLifecycle.Action.RESUME))
        // Already queued/running: no change.
        assertEquals(DownloadStatus.QUEUED, DownloadLifecycle.transition(DownloadStatus.QUEUED, DownloadLifecycle.Action.RESUME))
        assertEquals(DownloadStatus.DOWNLOADING, DownloadLifecycle.transition(DownloadStatus.DOWNLOADING, DownloadLifecycle.Action.RESUME))
    }

    @Test
    fun `complete only completes a downloading task`() {
        assertEquals(DownloadStatus.COMPLETED, DownloadLifecycle.transition(DownloadStatus.DOWNLOADING, DownloadLifecycle.Action.COMPLETE))
        all.filter { it != DownloadStatus.DOWNLOADING }.forEach {
            assertEquals("COMPLETE from $it", it, DownloadLifecycle.transition(it, DownloadLifecycle.Action.COMPLETE))
        }
    }

    @Test
    fun `fail marks any non-completed task failed and never downgrades a completion`() {
        all.filter { it != DownloadStatus.COMPLETED }.forEach {
            assertEquals("FAIL from $it", DownloadStatus.FAILED, DownloadLifecycle.transition(it, DownloadLifecycle.Action.FAIL))
        }
        assertEquals(DownloadStatus.COMPLETED, DownloadLifecycle.transition(DownloadStatus.COMPLETED, DownloadLifecycle.Action.FAIL))
    }

    @Test
    fun `cancel cancels any non-completed task and never un-completes`() {
        all.filter { it != DownloadStatus.COMPLETED }.forEach {
            assertEquals("CANCEL from $it", DownloadStatus.CANCELED, DownloadLifecycle.transition(it, DownloadLifecycle.Action.CANCEL))
        }
        assertEquals(DownloadStatus.COMPLETED, DownloadLifecycle.transition(DownloadStatus.COMPLETED, DownloadLifecycle.Action.CANCEL))
    }

    @Test
    fun `every status handles every action without throwing`() {
        // Exhaustiveness smoke test: the table is total over status x action.
        all.forEach { status ->
            DownloadLifecycle.Action.values().forEach { action ->
                DownloadLifecycle.transition(status, action) // must not throw
            }
        }
    }

    // ---------------------------------------------------------------------------------
    // derived predicates
    // ---------------------------------------------------------------------------------

    @Test
    fun `isActive covers probing and downloading only`() {
        assertTrue(DownloadLifecycle.isActive(DownloadStatus.PROBING))
        assertTrue(DownloadLifecycle.isActive(DownloadStatus.DOWNLOADING))
        all.filter { it != DownloadStatus.PROBING && it != DownloadStatus.DOWNLOADING }.forEach {
            assertFalse("isActive($it)", DownloadLifecycle.isActive(it))
        }
    }

    @Test
    fun `isFinished covers completed failed and canceled`() {
        assertTrue(DownloadLifecycle.isFinished(DownloadStatus.COMPLETED))
        assertTrue(DownloadLifecycle.isFinished(DownloadStatus.FAILED))
        assertTrue(DownloadLifecycle.isFinished(DownloadStatus.CANCELED))
        all.filter { it != DownloadStatus.COMPLETED && it != DownloadStatus.FAILED && it != DownloadStatus.CANCELED }.forEach {
            assertFalse("isFinished($it)", DownloadLifecycle.isFinished(it))
        }
    }

    @Test
    fun `isRevivable covers paused failed and canceled`() {
        assertTrue(DownloadLifecycle.isRevivable(DownloadStatus.PAUSED))
        assertTrue(DownloadLifecycle.isRevivable(DownloadStatus.FAILED))
        assertTrue(DownloadLifecycle.isRevivable(DownloadStatus.CANCELED))
        assertFalse(DownloadLifecycle.isRevivable(DownloadStatus.COMPLETED))
        assertFalse(DownloadLifecycle.isRevivable(DownloadStatus.QUEUED))
    }

    @Test
    fun `isResumableAfterRestart covers the in-flight statuses`() {
        assertTrue(DownloadLifecycle.isResumableAfterRestart(DownloadStatus.QUEUED))
        assertTrue(DownloadLifecycle.isResumableAfterRestart(DownloadStatus.PROBING))
        assertTrue(DownloadLifecycle.isResumableAfterRestart(DownloadStatus.DOWNLOADING))
        assertFalse(DownloadLifecycle.isResumableAfterRestart(DownloadStatus.COMPLETED))
    }

    @Test
    fun `boot resume candidates include interrupted and transiently failed tasks only`() {
        fun task(status: DownloadStatus, autoResume: Boolean = true, error: String? = null) =
            DownloadTask(id = "x", status = status, autoResume = autoResume, error = error)

        listOf(
            DownloadStatus.QUEUED,
            DownloadStatus.PROBING,
            DownloadStatus.DOWNLOADING,
            DownloadStatus.PAUSED,
            DownloadStatus.FAILED,
        ).forEach { status ->
            assertTrue("$status with autoResume", DownloadLifecycle.isBootResumeCandidate(task(status)))
        }
        assertFalse(
            "user pause without autoResume",
            DownloadLifecycle.isBootResumeCandidate(task(DownloadStatus.PAUSED, autoResume = false)),
        )
        assertFalse(DownloadLifecycle.isBootResumeCandidate(task(DownloadStatus.COMPLETED)))
        assertFalse(DownloadLifecycle.isBootResumeCandidate(task(DownloadStatus.CANCELED)))
    }

    @Test
    fun `system pauses are never boot resume candidates`() {
        listOf(PauseReason.FOREGROUND_BUDGET, PauseReason.SERVICE_REFUSED).forEach { reason ->
            val task = DownloadTask(
                id = "x",
                status = DownloadStatus.PAUSED,
                autoResume = true,
                error = reason,
            )
            assertFalse(reason, DownloadLifecycle.isBootResumeCandidate(task))
        }
    }

    // ---------------------------------------------------------------------------------
    // task.section — derived display-state
    // ---------------------------------------------------------------------------------

    @Test
    fun `task section groups active queue and finished`() {
        fun task(status: DownloadStatus) = DownloadTask(id = "x", status = status)

        assertEquals(TaskSection.ACTIVE, task(DownloadStatus.PROBING).section)
        assertEquals(TaskSection.ACTIVE, task(DownloadStatus.DOWNLOADING).section)
        assertEquals(TaskSection.QUEUE, task(DownloadStatus.QUEUED).section)
        assertEquals(TaskSection.QUEUE, task(DownloadStatus.PAUSED).section)
        assertEquals(TaskSection.QUEUE, task(DownloadStatus.FAILED).section)
        assertEquals(TaskSection.FINISHED, task(DownloadStatus.COMPLETED).section)
        assertEquals(TaskSection.FINISHED, task(DownloadStatus.CANCELED).section)
    }
}
