package com.m55.camera.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Regression: durable-queue worker gating, respin, and orphaned MediaStore rows. */
class QueueRecoveryTest {

    private fun manifest(state: JobState, outputs: List<OutputMeta>) = QueueManifest(
        jobId = "job_t", kind = QueueKind.NIGHT, state = state, createdAtMs = 1L,
        cameraId = "0", width = 8, height = 8, cfa = "GBRG",
        sessionBlack = 64, sessionWhite = 1023, orientationDeg = 0,
        lookId = "ORIGINAL", customLookName = null, outputBase = "M55_ID0_NIGHT_t",
        activeRect = IntRect(0, 0, 8, 8),
        forwardD65 = FloatArray(9), forwardStdA = FloatArray(9),
        renderFrameAcquisition = 0, renderWb = floatArrayOf(1f, 1f, 1f),
        colorMatrix = FloatArray(0), shadingGains = FloatArray(0),
        shadingWidth = 0, shadingHeight = 0, frames = emptyList(),
        exposuresUnit = FloatArray(0), localToneMapping = false, outputs = outputs.toMutableList(),
    )

    // ---- worker gating: a backgrounded, budget-blocked worker must never be re-kicked ----

    @Test fun blockedBackgroundWorkerCannotClaim() {
        assertFalse(QueuePolicy.canClaim(timeoutBlocked = true, foreground = false))
        assertTrue(QueuePolicy.canClaim(timeoutBlocked = true, foreground = true))
        assertTrue(QueuePolicy.canClaim(timeoutBlocked = false, foreground = false))
    }

    @Test fun committedJobsDoNotRekickABlockedWorker() {
        // This is the respin: hasCommittable was true, so the old code spun forever.
        assertFalse(QueuePolicy.shouldRekick(hasCommittable = true, timeoutBlocked = true, foreground = false))
        assertTrue(QueuePolicy.shouldRekick(hasCommittable = true, timeoutBlocked = false, foreground = false))
        assertTrue(QueuePolicy.shouldRekick(hasCommittable = true, timeoutBlocked = true, foreground = true))
        assertFalse(QueuePolicy.shouldRekick(hasCommittable = false, timeoutBlocked = false, foreground = true))
    }

    // ---- partial output tracking ----

    @Test fun unfinishedUrisListOnlyIncompleteRows() {
        val m = manifest(JobState.COMMITTED, listOf(
            OutputMeta("a.dng", "image/x-adobe-dng", uri = "content://done", complete = true),
            OutputMeta("b.jpg", "image/jpeg", uri = "content://partial"),
            OutputMeta("c.jpg", "image/jpeg", uri = null),
        ))
        assertEquals(listOf("content://partial"), m.unfinishedUris())
    }

    // ---- recovery planner: no orphaned pending rows for FAILED or skipped outputs ----

    @Test fun failedJobDeletesItsPendingRowsBeforeMarkingFailed() {
        val partial = OutputMeta("b.jpg", "image/jpeg", uri = "content://orphan")
        val m = manifest(JobState.FAILED, listOf(partial))
        val actions = RecoveryPlanner.plan(listOf(SpoolStore.ScanEntry.Valid(File("job"), m)))
        assertTrue(actions.any { it is RecoveryAction.DeleteUnfinishedUri && it.output === partial })
        assertTrue(actions.any { it is RecoveryAction.MarkFailed })
    }

    @Test fun skippedOutputWithRowStillGetsItsRowDeleted() {
        val skipped = OutputMeta("c.dng", "image/x-adobe-dng", uri = "content://leak", skipped = "results lost")
        val m = manifest(JobState.COMMITTED, listOf(skipped))
        val actions = RecoveryPlanner.plan(listOf(SpoolStore.ScanEntry.Valid(File("job"), m)))
        assertTrue(actions.any { it is RecoveryAction.DeleteUnfinishedUri && it.output === skipped })
    }

    @Test fun publishedJobDoesNotTouchItsRows() {
        val m = manifest(JobState.PUBLISHED, listOf(OutputMeta("a.jpg", "image/jpeg", uri = "content://x")))
        val actions = RecoveryPlanner.plan(listOf(SpoolStore.ScanEntry.Valid(File("job"), m)))
        assertFalse(actions.any { it is RecoveryAction.DeleteUnfinishedUri })
    }
}
