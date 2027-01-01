package com.m55.camera.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Pass-7 queue: manifest codec round-trip/corruption, policy gates, recovery planner. */
class QueueManifestTest {

    private fun frame(index: Int, requestIndex: Int) = FrameMeta(
        file = "frame$index.raw",
        // Above 2^53: a Double round-trip would change this sensor timestamp.
        timestamp = 9_007_199_254_740_993L + index,
        acquisitionIndex = index,
        requestIndex = requestIndex,
        exposureNs = 16_666_666L,
        iso = 400,
        dynamicBlack = floatArrayOf(64f, 65f, 64f, 66f),
        dynamicWhite = 1023,
        noiseProfile = FloatArray(8) { if (it == 3) Float.NaN else it * 0.01f },
        wbGains = floatArrayOf(1.8f, 1.0f, 1.05f, 1.6f),
    )

    private fun manifest(kind: QueueKind = QueueKind.NIGHT) = QueueManifest(
        jobId = "job_1-test",
        kind = kind,
        state = JobState.COMMITTED,
        createdAtMs = 1_700_000_000_123_456_789L,
        attempts = 1,
        cameraId = "0",
        width = 4080,
        height = 3072,
        cfa = "GBRG",
        sessionBlack = 64,
        sessionBlackPattern = intArrayOf(60, 61, 62, 63),
        sessionWhite = 1023,
        orientationDeg = 90,
        lookId = "NATURAL",
        customLookName = null,
        outputBase = "M55_ID0_NIGHT_20260101_120000_000",
        activeRect = IntRect(0, 0, 4080, 3072),
        forwardD65 = FloatArray(9) { if (it % 4 == 0) 1f else 0f },
        forwardStdA = FloatArray(9) { it * 0.1f },
        renderFrameAcquisition = 0,
        renderWb = floatArrayOf(1.8f, 1.0f, 1.6f),
        colorMatrix = floatArrayOf(1.2f, -0.1f, 0f, 0f, 1.1f, -0.1f, 0.05f, -0.2f, 1.05f),
        shadingGains = floatArrayOf(1.1f, 1.2f, 1.3f, 1.4f),
        shadingWidth = 2,
        shadingHeight = 2,
        frames = listOf(frame(0, 0), frame(1, 1)),
        exposuresUnit = floatArrayOf(0f, 1f, 4f),
        localToneMapping = true,
        outputs = mutableListOf(
            OutputMeta("M55_ID0_NIGHT_x.dng", "image/x-adobe-dng", uri = "content://media/1", complete = true),
            OutputMeta("M55_ID0_NIGHT_x.jpg", "image/jpeg"),
        ),
        lastError = "boom",
        dngPhaseDone = true,
    )

    @Test fun roundTripPreservesEverything() {
        val original = manifest()
        val decoded = QueueManifestCodec.decode(QueueManifestCodec.encode(original))
        assertEquals(original.jobId, decoded.jobId)
        assertEquals(original.kind, decoded.kind)
        assertEquals(original.state, decoded.state)
        assertEquals(original.attempts, decoded.attempts)
        assertEquals(original.createdAtMs, decoded.createdAtMs)
        assertEquals(original.cameraId, decoded.cameraId)
        assertEquals(original.outputBase, decoded.outputBase)
        assertEquals(original.activeRect, decoded.activeRect)
        assertTrue(original.sessionBlackPattern.contentEquals(decoded.sessionBlackPattern))
        assertEquals(original.orientationDeg, decoded.orientationDeg)
        assertEquals(original.lookId, decoded.lookId)
        assertEquals(original.lastError, decoded.lastError)
        assertEquals(original.dngPhaseDone, decoded.dngPhaseDone)
        assertTrue(floatsNear(original.forwardD65, decoded.forwardD65, 1e-6f))
        assertTrue(floatsNear(original.forwardStdA, decoded.forwardStdA, 1e-6f))
        assertTrue(floatsNear(original.renderWb, decoded.renderWb, 1e-6f))
        assertTrue(floatsNear(original.colorMatrix, decoded.colorMatrix, 1e-6f))
        assertTrue(floatsNear(original.shadingGains, decoded.shadingGains, 1e-6f))
        assertEquals(2, decoded.frames.size)
        assertEquals(original.frames[0], decoded.frames[0])
        assertEquals(original.frames[1], decoded.frames[1])
        assertTrue(decoded.frames[0].noiseProfile[3].isNaN()) // NaN survives as native fallback marker
        assertEquals(2, decoded.outputs.size)
        assertEquals("content://media/1", decoded.outputs[0].uri)
        assertEquals(true, decoded.outputs[0].complete)
        assertEquals(null, decoded.outputs[1].uri)
    }

    @Test fun legacyManifestWithoutBlackPatternUsesScalarFallback() {
        val encoded = QueueManifestCodec.encode(manifest())
        val legacy = encoded.replace("\"sessionBlackPattern\":[60,61,62,63],", "")
        val decoded = QueueManifestCodec.decode(legacy)
        assertTrue(decoded.sessionBlackPattern.contentEquals(intArrayOf(64, 64, 64, 64)))
    }

    @Test fun truncatedManifestIsRejected() {
        val encoded = QueueManifestCodec.encode(manifest())
        assertThrows(IllegalArgumentException::class.java) {
            QueueManifestCodec.decode(encoded.dropLast(40))
        }
    }

    @Test fun unknownVersionIsRejected() {
        val encoded = QueueManifestCodec.encode(manifest()).replace("\"version\":1", "\"version\":99")
        assertThrows(IllegalArgumentException::class.java) {
            QueueManifestCodec.decode(encoded)
        }
    }

    @Test fun missingFieldIsRejected() {
        val encoded = QueueManifestCodec.encode(manifest()).replace("\"jobId\":\"job_1-test\",", "")
        assertThrows(IllegalArgumentException::class.java) {
            QueueManifestCodec.decode(encoded)
        }
    }

    @Test fun garbageIsRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            QueueManifestCodec.decode("this is not json at all {{{")
        }
    }

    @Test fun exposureUnitsRoundTripForAeb() {
        val decoded = QueueManifestCodec.decode(QueueManifestCodec.encode(manifest(QueueKind.AEB)))
        assertEquals(QueueKind.AEB, decoded.kind)
        assertTrue(floatsNear(floatArrayOf(0f, 1f, 4f), decoded.exposuresUnit, 1e-6f))
    }

    @Test fun malformedIntegralAndFloatFieldsAreRejected() {
        val encoded = QueueManifestCodec.encode(manifest())
        val invalid = listOf(
            encoded.replace("\"width\":4080", "\"width\":4080.5"),
            encoded.replace("\"width\":4080", "\"width\":2147483648"),
            encoded.replace("\"timestamp\":9007199254740993", "\"timestamp\":9007199254740993.0"),
            encoded.replace(Regex("\\\"forwardD65\\\":\\[[^]]*\\]"), "\"forwardD65\":[1e999]"),
            encoded.replace(Regex("\\\"renderWb\\\":\\[[^]]*\\]"), "\"renderWb\":[\"bad\"]"),
        )
        for ((index, text) in invalid.withIndex()) {
            try {
                QueueManifestCodec.decode(text)
                error("invalid fixture $index was accepted")
            } catch (expected: IllegalArgumentException) {
                // expected
            }
        }
    }
}

class QueuePolicyTest {

    private val required = QueuePolicy.requiredBytes(8, 4080, 3072)

    @Test fun requiredBytesCoversBurstPlusMargin() {
        assertEquals(8L * 4080 * 3072 * 2 + 32L * 1024 * 1024 + 500L * 1024 * 1024, required)
    }

    @Test fun fullQueueRefuses() {
        assertEquals(QueuePolicy.Accept.QueueFull, QueuePolicy.canAccept(2, Long.MAX_VALUE / 4, required))
    }

    @Test fun lowDiskRefusesWithNumbers() {
        val verdict = QueuePolicy.canAccept(0, 1024L, required)
        assertTrue(verdict is QueuePolicy.Accept.LowDisk)
        verdict as QueuePolicy.Accept.LowDisk
        assertEquals(required, verdict.needed)
        assertEquals(1024L, verdict.free)
    }

    @Test fun enoughSpaceAccepts() {
        assertEquals(QueuePolicy.Accept.Ok, QueuePolicy.canAccept(1, required, required))
    }

    @Test fun retryCapKeepsJobAfterThirdAttempt() {
        assertEquals(JobState.COMMITTED, QueuePolicy.stateAfterFailure(1))
        assertEquals(JobState.COMMITTED, QueuePolicy.stateAfterFailure(2))
        assertEquals(JobState.FAILED, QueuePolicy.stateAfterFailure(3))
    }
}

class RecoveryPlannerTest {

    private val dir = File("pending/job_1")

    private fun valid(manifest: QueueManifest) = SpoolStore.ScanEntry.Valid(dir, manifest)

    private fun base(kind: QueueKind = QueueKind.NIGHT, state: JobState, attempts: Int = 0): QueueManifest =
        QueueManifest(
            jobId = "job_1", kind = kind, state = state, createdAtMs = 1L,
            attempts = attempts, cameraId = "0", width = 4080, height = 3072, cfa = "GBRG",
            sessionBlack = 64, sessionWhite = 1023, orientationDeg = 90,
            lookId = "ORIGINAL", customLookName = null, outputBase = "M55_ID0_X_1",
            activeRect = IntRect(0, 0, 4080, 3072),
            forwardD65 = FloatArray(9), forwardStdA = FloatArray(9),
            renderFrameAcquisition = 0, renderWb = floatArrayOf(1f, 1f, 1f),
            colorMatrix = FloatArray(0), shadingGains = FloatArray(0),
            shadingWidth = 0, shadingHeight = 0,
            frames = emptyList(), exposuresUnit = FloatArray(0), localToneMapping = true,
        )

    @Test fun uncommittedDirIsDeleted() {
        val plan = RecoveryPlanner.plan(listOf(SpoolStore.ScanEntry.Uncommitted(dir)))
        assertEquals(1, plan.size)
        assertTrue(plan[0] is RecoveryAction.DeleteUncommitted)
    }

    @Test fun corruptManifestIsKeptForUser() {
        val plan = RecoveryPlanner.plan(listOf(SpoolStore.ScanEntry.Corrupt(dir, "bad json")))
        assertEquals(1, plan.size)
        assertTrue(plan[0] is RecoveryAction.KeepCorrupt)
    }

    @Test fun publishedJobDirIsCleaned() {
        val plan = RecoveryPlanner.plan(listOf(valid(base(state = JobState.PUBLISHED))))
        assertTrue(plan.single() is RecoveryAction.DeleteUncommitted)
    }

    @Test fun interruptedProcessingDeletesUnfinishedUriAndResumes() {
        val m = base(state = JobState.PROCESSING, attempts = 1)
        m.outputs += OutputMeta("a.dng", "image/x-adobe-dng", uri = "content://x/9", complete = false)
        m.outputs += OutputMeta("a.jpg", "image/jpeg", uri = "content://x/10", complete = true)
        val plan = RecoveryPlanner.plan(listOf(valid(m)))
        assertEquals(2, plan.size)
        assertTrue(plan[0] is RecoveryAction.DeleteUnfinishedUri)
        assertTrue(plan[1] is RecoveryAction.Resume)
    }

    @Test fun retryCapMarksFailedInsteadOfResuming() {
        val m = base(state = JobState.PROCESSING, attempts = 3)
        m.outputs += OutputMeta("a.dng", "image/x-adobe-dng", uri = "content://x/9")
        val plan = RecoveryPlanner.plan(listOf(valid(m)))
        assertTrue(plan.any { it is RecoveryAction.DeleteUnfinishedUri })
        assertTrue(plan.any { it is RecoveryAction.MarkFailed })
        assertTrue(plan.none { it is RecoveryAction.Resume })
    }

    @Test fun committedNightJobResumes() {
        val plan = RecoveryPlanner.plan(listOf(valid(base(state = JobState.COMMITTED))))
        assertEquals(1, plan.size)
        assertTrue(plan[0] is RecoveryAction.Resume)
    }

    @Test fun failedJobDeletesUnfinishedUriBeforeMarkFailed() {
        val m = base(state = JobState.FAILED)
        m.outputs += OutputMeta("a.dng", "image/x-adobe-dng", uri = "content://x/9")
        val plan = RecoveryPlanner.plan(listOf(valid(m)))
        assertEquals(2, plan.size)
        assertTrue(plan[0] is RecoveryAction.DeleteUnfinishedUri)
        assertTrue(plan[1] is RecoveryAction.MarkFailed)
    }

    @Test fun aebKilledDuringPhase1SkipsDngsButResumesHdr() {
        val m = base(kind = QueueKind.AEB, state = JobState.COMMITTED)
        m.dngPhaseDone = false
        m.outputs += OutputMeta("M55_ID0_AEB_1_M2EV.dng", "image/x-adobe-dng", uri = "content://x/1")
        m.outputs += OutputMeta("M55_ID0_AEB_1_P2EV.dng", "image/x-adobe-dng")
        m.outputs += OutputMeta("M55_ID0_AEB_1_HDR.jpg", "image/jpeg")
        val plan = RecoveryPlanner.plan(listOf(valid(m)))
        val skips = plan.filterIsInstance<RecoveryAction.MarkOutputSkipped>()
        assertEquals(2, skips.size)
        assertTrue(skips.none { it.output.name.endsWith("_HDR.jpg") })
        assertTrue(plan.any { it is RecoveryAction.DeleteUnfinishedUri })
        assertTrue(plan.any { it is RecoveryAction.Resume })
    }

    @Test fun skippedOutputWithUriIsStillCleaned() {
        val m = base(state = JobState.PROCESSING)
        m.outputs += OutputMeta(
            "a.dng", "image/x-adobe-dng", uri = "content://x/11", skipped = "already skipped",
        )
        val plan = RecoveryPlanner.plan(listOf(valid(m)))
        assertEquals(2, plan.size)
        assertTrue(plan[0] is RecoveryAction.DeleteUnfinishedUri)
        assertTrue(plan[1] is RecoveryAction.Resume)
    }

    @Test fun failedJobStaysFailed() {
        val plan = RecoveryPlanner.plan(listOf(valid(base(state = JobState.FAILED))))
        assertTrue(plan.single() is RecoveryAction.MarkFailed)
    }
}
