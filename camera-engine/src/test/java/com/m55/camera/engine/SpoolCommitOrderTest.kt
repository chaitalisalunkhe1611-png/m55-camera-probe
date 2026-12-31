package com.m55.camera.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Regression for the focus-stack commit order. Recovery treats a pending directory without a
 * manifest as uncommitted and deletes it, so a directory must never be visible in pending
 * before its manifest exists. These tests pin the scan behaviour the commit relies on.
 */
class SpoolCommitOrderTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun manifestWrittenBeforeMoveSurvivesScanAsValidJob() {
        val store = SpoolStore(tmp.newFolder("root"))
        val source = tmp.newFolder("flagship", "job_focus")
        File(source, "frame_0.jpg").writeBytes(byteArrayOf(1, 2, 3))
        val manifest = minimalManifest("job_focus")
        store.writeManifest(source, manifest)
        val target = File(store.pendingRoot, "job_focus")
        store.pendingRoot.mkdirs()
        java.nio.file.Files.move(source.toPath(), target.toPath())

        val entries = store.scan()
        assertEquals(1, entries.size)
        assertTrue("moved job must be Valid, not deleted as uncommitted", entries.single() is SpoolStore.ScanEntry.Valid)
        assertTrue(File(target, "frame_0.jpg").isFile)
    }

    @Test fun directoryMovedWithoutManifestIsClassifiedUncommitted() {
        // The hazard the old order created: pending dir with frames but no manifest.
        val store = SpoolStore(tmp.newFolder("root"))
        val target = File(store.pendingRoot, "job_orphan")
        target.mkdirs()
        File(target, "frame_0.jpg").writeBytes(byteArrayOf(1))
        assertTrue(store.scan().single() is SpoolStore.ScanEntry.Uncommitted)
    }

    private fun minimalManifest(jobId: String) = QueueManifest(
        jobId = jobId, kind = QueueKind.FOCUS_STACK, state = JobState.COMMITTED, createdAtMs = 1L,
        cameraId = "0", width = 4, height = 4, cfa = "GBRG", sessionBlack = 0, sessionWhite = 0,
        orientationDeg = 0, lookId = "ORIGINAL", customLookName = null, outputBase = "M55_FOCUS",
        activeRect = IntRect(0, 0, 4, 4), forwardD65 = FloatArray(9), forwardStdA = FloatArray(9),
        renderFrameAcquisition = 0, renderWb = floatArrayOf(1f, 1f, 1f), colorMatrix = FloatArray(0),
        shadingGains = FloatArray(0), shadingWidth = 0, shadingHeight = 0, frames = emptyList(),
        exposuresUnit = FloatArray(0), localToneMapping = false,
    )
}
