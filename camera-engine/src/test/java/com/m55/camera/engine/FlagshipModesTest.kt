package com.m55.camera.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class FlagshipModesTest {

    // ------------------------------------------------------------ 8A policy

    @Test fun silkExposureIsPresetOverEight() {
        val ns = LongExposurePolicy.frameExposureNs(8, trails = false, baseExposureNs = 16_000_000L, 10_000L, 6_176_000_000L)
        assertEquals(1_000_000_000L, ns)
    }

    @Test fun trailsExposureKeepsLongMeteredExposure() {
        val ns = LongExposurePolicy.frameExposureNs(4, trails = true, baseExposureNs = 2_500_000_000L, 10_000L, 6_176_000_000L)
        assertEquals(2_500_000_000L, ns)
    }

    @Test fun exposureClampsToLensRange() {
        val ns = LongExposurePolicy.frameExposureNs(30, trails = false, baseExposureNs = 1L, 50_000_000L, 100_000_000L)
        assertEquals(100_000_000L, ns)
    }

    @Test fun frameDurationIsMaxOfExposureAndRawMinimum() {
        assertEquals(33_288_948L, LongExposurePolicy.frameDurationNs(1_000_000L, 33_288_948L))
        assertEquals(2_000_000_000L, LongExposurePolicy.frameDurationNs(2_000_000_000L, 33_288_948L))
    }

    @Test fun gapAccountsForPreviousExposure() {
        assertEquals(500_000L, LongExposurePolicy.gapNs(1_000_000_000L, 2_000_500_000L, 1_000_000_000L))
    }

    @Test fun finishAtFrameCapPresetOrMaxRun() {
        assertTrue(LongExposurePolicy.shouldFinish(64, 1L, 30))
        assertTrue(LongExposurePolicy.shouldFinish(3, 8_000_000_000L, 8))
        assertTrue(LongExposurePolicy.shouldFinish(3, 30_000_000_000L, 4))
        assertFalse(LongExposurePolicy.shouldFinish(3, 1_000_000_000L, 8))
    }

    @Test fun gyroGateNeedsSustainedRate() {
        val gate = GyroMovementGate(thresholdRadPerSec = 0.35f, sustainMs = 300L)
        assertFalse(gate.onRate(1.2f, 0L))
        assertFalse(gate.onRate(1.2f, 200L))
        assertTrue(gate.onRate(1.2f, 300L))
        assertTrue(gate.onRate(0f, 400L)) // latched
    }

    @Test fun gyroGateResetsOnQuietSampleBeforeSustain() {
        val gate = GyroMovementGate(0.35f, 300L)
        assertFalse(gate.onRate(1f, 0L))
        assertFalse(gate.onRate(0.1f, 100L))
        assertFalse(gate.onRate(1f, 200L))
        assertFalse(gate.onRate(1f, 400L))
        assertTrue(gate.onRate(1f, 500L))
    }

    // ------------------------------------------------------------ 8B policy

    @Test fun bracketStepsRunFarToNearEvenly() {
        val steps = FocusBracketPolicy.steps(nearDioptres = 1f, farDioptres = 0f, count = 5)
        assertEquals(listOf(0f, 0.25f, 0.5f, 0.75f, 1f), steps)
    }

    @Test fun toleranceIsMaxOfRangeAndStepRules() {
        assertEquals(0.2f, FocusBracketPolicy.tolerance(10f, 0.5f), 1e-6f) // 2% of 10
        assertEquals(0.125f, FocusBracketPolicy.tolerance(1f, 0.5f), 1e-6f) // 25% of step
    }

    @Test fun dofSuggestionMatchesDesignNumbers() {
        // 2·1.8·1.92µm / 5.54mm² ≈ 0.225 dioptres (design §5B).
        val step = FocusBracketPolicy.suggestedStepDioptres(5.54f, 1.8f, 1.92e-6f)!!
        assertEquals(0.225f, step, 0.005f)
        assertEquals(45, FocusBracketPolicy.framesNeeded(10f, step))
    }

    @Test fun dofSuggestionNullWhenGeometryUnknown() {
        assertNull(FocusBracketPolicy.suggestedStepDioptres(0f, 1.8f, 1.92e-6f))
        assertNull(FocusBracketPolicy.suggestedStepDioptres(5.54f, 0f, 1.92e-6f))
        assertNull(FocusBracketPolicy.suggestedStepDioptres(5.54f, 1.8f, 0f))
    }

    @Test fun metresOnlyForCalibratedPositiveDioptres() {
        assertEquals(2f, FocusBracketPolicy.dioptresToMetres(0.5f)!!, 1e-6f)
        assertNull(FocusBracketPolicy.dioptresToMetres(0f))
    }

    // ------------------------------------------------------------ 8B machine

    private fun machine(steps: List<Float> = listOf(0f, 0.5f, 1f), hasState: Boolean = true) =
        FocusBracketMachine(steps, tolerance = 0.1f, hasLensState = hasState)

    @Test fun settleNeedsTwoStationaryResultsInTolerance() {
        val m = machine()
        val start = m.start(0L)
        assertTrue(start is BracketAction.SetFocus)
        val seq = (start as BracketAction.SetFocus).seq
        // Stale sequence never counts.
        assertNull(m.onResult(seq + 9, 0f, FocusBracketMachine.LENS_STATE_STATIONARY, 10L))
        // Moving lens: no settle.
        assertNull(m.onResult(seq, 0f, FocusBracketMachine.LENS_STATE_MOVING, 20L))
        // Stationary but out of tolerance: no settle.
        assertNull(m.onResult(seq, 0.4f, FocusBracketMachine.LENS_STATE_STATIONARY, 30L))
        assertNull(m.onResult(seq, 0.05f, FocusBracketMachine.LENS_STATE_STATIONARY, 40L))
        val act = m.onResult(seq, 0.02f, FocusBracketMachine.LENS_STATE_STATIONARY, 50L)
        assertTrue(act is BracketAction.CaptureStill)
    }

    @Test fun timeoutRetriesOnceThenAbortsKeepingFrames() {
        val m = machine()
        var act = m.start(0L)
        val seq0 = (act as BracketAction.SetFocus).seq
        m.onResult(seq0, 0f, FocusBracketMachine.LENS_STATE_STATIONARY, 10L)
        act = m.onResult(seq0, 0f, FocusBracketMachine.LENS_STATE_STATIONARY, 20L)!!
        assertTrue(act is BracketAction.CaptureStill)
        act = m.onStillResult(0f, 30L)
        assertTrue(act is BracketAction.SetFocus)
        val seq1 = (act as BracketAction.SetFocus).seq
        // Step 2 never settles: retry once after 1500 ms...
        val retry = m.onTick(30L + 1500L)
        assertTrue(retry is BracketAction.SetFocus)
        assertEquals(seq1 + 1, (retry as BracketAction.SetFocus).seq)
        // ...then abort, keeping step 1.
        val abort = m.onTick(30L + 3000L)
        assertTrue(abort is BracketAction.Abort)
        assertEquals(listOf(0), (abort as BracketAction.Abort).capturedSteps)
        assertEquals(FocusBracketMachine.Phase.ABORTED, m.phase)
    }

    @Test fun wrongStillDistanceRecapturesOnceThenDrops() {
        val m = machine()
        var act = m.start(0L)
        val seq = (act as BracketAction.SetFocus).seq
        m.onResult(seq, 0f, FocusBracketMachine.LENS_STATE_STATIONARY, 10L)
        act = m.onResult(seq, 0f, FocusBracketMachine.LENS_STATE_STATIONARY, 20L)!!
        val again = m.onStillResult(0.9f, 30L) // wrong distance reported
        assertTrue(again is BracketAction.CaptureStill)
        val next = m.onStillResult(0.9f, 40L) // wrong again: drop, move on
        assertTrue(next is BracketAction.SetFocus)
        assertEquals(emptyList<Int>(), m.capturedSteps)
        assertTrue(m.logs.first().droppedWrongDistance)
    }

    @Test fun fullRunCapturesEveryStep() {
        val m = machine()
        var act = m.start(0L)
        var now = 100L
        while (act !is BracketAction.Done) {
            when (act) {
                is BracketAction.SetFocus -> {
                    now += 10
                    m.onResult(act.seq, act.distance, FocusBracketMachine.LENS_STATE_STATIONARY, now)
                    now += 10
                    act = m.onResult(act.seq, act.distance, FocusBracketMachine.LENS_STATE_STATIONARY, now)!!
                }
                is BracketAction.CaptureStill -> {
                    now += 10
                    act = m.onStillResult(m.steps[act.step], now)
                }
                else -> fail("Unexpected $act")
            }
        }
        assertEquals(listOf(0, 1, 2), (act as BracketAction.Done).capturedSteps)
        assertEquals(3, m.logs.size)
        assertTrue(m.logs.all { it.captured })
    }

    @Test fun missingLensStateFallsBackToThreeStableDistances() {
        val m = machine(hasState = false)
        val start = m.start(0L) as BracketAction.SetFocus
        assertNull(m.onResult(start.seq, 0f, null, 10L))
        assertNull(m.onResult(start.seq, 0.01f, null, 20L))
        val act = m.onResult(start.seq, -0.01f, null, 30L)
        assertTrue(act is BracketAction.CaptureStill)
    }

    private fun fail(message: String): Nothing = throw AssertionError(message)

    // ------------------------------------------------------------ 8D policy + stores

    @Test fun sharpestEvictsExpiredThenOldestOverCap() {
        val now = 10L * SharpestPolicy.MAX_AGE_MS
        val jobs = listOf(
            SharpestSummary("old", now - SharpestPolicy.MAX_AGE_MS - 1, 10L),
            SharpestSummary("a", now - 1000L, 300L * 1024 * 1024),
            SharpestSummary("b", now - 500L, 300L * 1024 * 1024),
        )
        assertEquals(listOf("old", "a"), SharpestPolicy.jobsToEvict(jobs, now))
    }

    @Test fun bracketStoreRoundTripAndSweep() {
        val root = Files.createTempDirectory("flagship").toFile()
        try {
            val stores = FlagshipStores(root)
            val dir = stores.newBracketDir("job_1")
            stores.writeBytes(File(dir, "frame0.jpg"), byteArrayOf(1, 2, 3))
            stores.writeBytes(File(dir, "frame1.jpg"), byteArrayOf(4, 5))
            // Uncommitted dir is invisible and swept.
            assertTrue(stores.listBrackets().isEmpty())
            stores.commitManifest(
                dir, "bracket.txt",
                stores.bracketManifest("job_1", 42L, listOf(0f, 0.5f), listOf("frame0.jpg", "frame1.jpg")),
            )
            val jobs = stores.listBrackets()
            assertEquals(1, jobs.size)
            assertEquals(listOf("frame0.jpg", "frame1.jpg"), jobs[0].frames)
            assertEquals(42L, jobs[0].createdMs)
            // A fresh uncommitted dir gets swept, the committed one stays.
            stores.newBracketDir("job_2")
            stores.sweepUncommittedBrackets()
            assertTrue(File(stores.bracketsRoot, "job_1").isDirectory)
            assertFalse(File(stores.bracketsRoot, "job_2").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun sharpestStoreRoundTripAndPrune() {
        val root = Files.createTempDirectory("flagship").toFile()
        try {
            val stores = FlagshipStores(root)
            val dir = stores.newSharpestDir("job_s")
            stores.writeBytes(File(dir, "frame0.jpg"), byteArrayOf(1))
            stores.writeBytes(File(dir, "frame1.jpg"), byteArrayOf(2, 3))
            stores.commitManifest(
                dir, "sharpest.txt",
                stores.sharpestManifest("job_s", 1000L, listOf("frame0.jpg", "frame1.jpg"), "frame1.jpg", mapOf("frame0.jpg" to 1f, "frame1.jpg" to 2f)),
            )
            val jobs = stores.listSharpest()
            assertEquals(1, jobs.size)
            assertEquals("frame1.jpg", jobs[0].bestName)
            assertEquals(3L, jobs[0].bytes)
            val evicted = stores.pruneSharpest(1000L + SharpestPolicy.MAX_AGE_MS + 1)
            assertEquals(listOf("job_s"), evicted)
            assertTrue(stores.listSharpest().isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }
}
