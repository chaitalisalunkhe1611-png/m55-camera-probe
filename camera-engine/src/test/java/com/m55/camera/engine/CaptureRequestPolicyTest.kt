package com.m55.camera.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pass-9 pure policies (docs/research-pass-9.md §4B/§4C/§4D): flash AE
 * mapping, ZSL gating, screen-flash decision, the one-shot deferred
 * gates, the HQ edge/NR resolver and the face tracker hysteresis.
 */
class CaptureRequestPolicyTest {

    // ---- FlashPolicy ---------------------------------------------------

    @Test fun flashModeMappingIsDumpGated() {
        // OFF never maps, whatever the hardware says.
        assertNull(FlashPolicy.aeModeOrNull(FlashMode.OFF, hasFlash = true, autoAvailable = true, alwaysAvailable = true))
        // No flash hardware (front lens): nothing maps.
        assertNull(FlashPolicy.aeModeOrNull(FlashMode.AUTO, hasFlash = false, autoAvailable = true, alwaysAvailable = true))
        assertNull(FlashPolicy.aeModeOrNull(FlashMode.ON, hasFlash = false, autoAvailable = true, alwaysAvailable = true))
        // Advertised modes map to the CameraMetadata AE constants.
        assertEquals(2, FlashPolicy.aeModeOrNull(FlashMode.AUTO, hasFlash = true, autoAvailable = true, alwaysAvailable = true))
        assertEquals(3, FlashPolicy.aeModeOrNull(FlashMode.ON, hasFlash = true, autoAvailable = true, alwaysAvailable = true))
        // Unadvertised modes stay inert.
        assertNull(FlashPolicy.aeModeOrNull(FlashMode.AUTO, hasFlash = true, autoAvailable = false, alwaysAvailable = true))
        assertNull(FlashPolicy.aeModeOrNull(FlashMode.ON, hasFlash = true, autoAvailable = true, alwaysAvailable = false))
    }

    @Test fun precaptureNeededForAutoAndOnOnly() {
        assertFalse(FlashPolicy.needsPrecapture(FlashMode.OFF))
        assertTrue(FlashPolicy.needsPrecapture(FlashMode.AUTO))
        assertTrue(FlashPolicy.needsPrecapture(FlashMode.ON))
    }

    // ---- ZSL -------------------------------------------------------------

    @Test fun zslOnlyForJpegOnlySingleStills() {
        fun zsl(
            supported: Boolean = true,
            mode: CaptureMode = CaptureMode.PHOTO,
            jpegOnlySingle: Boolean = true,
            manualExposure: Boolean = false,
            flashRequested: Boolean = false,
        ) = StillRequestPolicy.enableZsl(supported, mode, jpegOnlySingle, manualExposure, flashRequested)

        assertTrue(zsl())
        assertTrue(zsl(mode = CaptureMode.PORTRAIT))
        assertFalse(zsl(supported = false))
        assertFalse(zsl(jpegOnlySingle = false)) // RAW+JPEG, bursts, AEB centre
        assertFalse(zsl(manualExposure = true))
        assertFalse(zsl(flashRequested = true))
        assertFalse(zsl(mode = CaptureMode.NIGHT))
        assertFalse(zsl(mode = CaptureMode.AEB))
        assertFalse(zsl(mode = CaptureMode.VIDEO))
    }

    // ---- Screen flash ----------------------------------------------------

    @Test fun screenFlashDecisions() {
        fun sf(
            mode: ScreenFlashMode = ScreenFlashMode.AUTO,
            front: Boolean = true,
            captureMode: CaptureMode = CaptureMode.PHOTO,
            manualExposure: Boolean = false,
            iso: Int = 100,
            exposureNs: Long = 16_666_666L,
        ) = StillRequestPolicy.screenFlashRequested(mode, front, captureMode, manualExposure, iso, exposureNs)

        // AUTO: bright scene stays dark; dim meter readings fire.
        assertFalse(sf())
        assertFalse(sf(iso = 799))
        assertTrue(sf(iso = 800))
        assertFalse(sf(exposureNs = 33_333_332L))
        assertTrue(sf(exposureNs = 33_333_333L))
        // ON fires in daylight (front stills only).
        assertTrue(sf(mode = ScreenFlashMode.ON))
        assertTrue(sf(mode = ScreenFlashMode.ON, captureMode = CaptureMode.PORTRAIT))
        // OFF never fires; rear lens, manual and burst modes never fire.
        assertFalse(sf(mode = ScreenFlashMode.OFF, iso = 6400))
        assertFalse(sf(mode = ScreenFlashMode.ON, front = false))
        assertFalse(sf(mode = ScreenFlashMode.ON, manualExposure = true))
        assertFalse(sf(mode = ScreenFlashMode.ON, captureMode = CaptureMode.NIGHT))
        assertFalse(sf(mode = ScreenFlashMode.ON, captureMode = CaptureMode.AEB))
    }

    // ---- Deferred gates ----------------------------------------------------

    @Test fun precaptureGateConsumesExactlyOnce() {
        val gate = PrecaptureCoordinator()
        assertFalse(gate.isAwaiting)
        val token = gate.begin()
        assertTrue(gate.isAwaiting)
        assertFalse(gate.consume(token + 1)) // stale/other token
        assertTrue(gate.isAwaiting)
        assertTrue(gate.consume(token))
        assertFalse(gate.isAwaiting)
        assertFalse(gate.consume(token)) // second completion is dropped
    }

    @Test fun precaptureGateCancelInvalidates() {
        val gate = PrecaptureCoordinator()
        val token = gate.begin()
        gate.cancel()
        assertFalse(gate.isAwaiting)
        assertFalse(gate.consume(token)) // late timeout/result cannot fire
        val next = gate.begin()
        assertTrue(next != token)
        assertTrue(gate.consume(next))
    }

    @Test fun screenFlashGateConsumesExactlyOnce() {
        val gate = ScreenFlashCoordinator()
        val token = gate.begin()
        assertFalse(gate.consume(token + 7))
        gate.cancel()
        assertFalse(gate.consume(token))
        val again = gate.begin()
        assertTrue(gate.consume(again))
        assertFalse(gate.consume(again))
    }

    @Test fun gateTokensNeverCollideWithStillTags() {
        assertTrue(PrecaptureCoordinator.TOKEN_BASE >= 1_000_000)
        assertTrue(ScreenFlashCoordinator.TOKEN_BASE >= 1_000_000)
        assertTrue(PrecaptureCoordinator.TIMEOUT_MS == 1_500L)
        assertTrue(ScreenFlashCoordinator.SETTLE_MS in 250L..350L)
    }

    // ---- HQ edge/NR resolver ----------------------------------------------

    @Test fun highQualityModeResolution() {
        assertEquals(2, CaptureMetadata.highQualityMode(intArrayOf(0, 1, 2, 3), requestKeyAvailable = true))
        assertNull(CaptureMetadata.highQualityMode(intArrayOf(0, 1), requestKeyAvailable = true))
        assertNull(CaptureMetadata.highQualityMode(intArrayOf(0, 1, 2, 3), requestKeyAvailable = false))
        assertNull(CaptureMetadata.highQualityMode(null, requestKeyAvailable = true))
    }

    // ---- Face tracker -------------------------------------------------------

    private fun face(left: Int, top: Int, right: Int, bottom: Int, score: Int = 80) =
        FaceAeTracker.SensorFace(IntRect(left, top, right, bottom), score)

    @Test fun faceTrackerPicksLargestAndSmoothsWithHysteresis() {
        val tracker = FaceAeTracker()
        tracker.onFaces(listOf(face(100, 100, 200, 200)), nowMs = 0L)
        val active = IntRect(0, 0, 4080, 3072)
        val first = tracker.aeRegionSensor(maxAeRegions = 1, manualExposure = false, nowMs = 0L, active = active)
        assertNotNull(first)
        assertEquals(100, first!!.left)
        // A bigger face 100 ms later is inside the 400 ms hysteresis window.
        tracker.onFaces(listOf(face(500, 500, 900, 900)), nowMs = 100L)
        val held = tracker.aeRegionSensor(maxAeRegions = 1, manualExposure = false, nowMs = 100L, active = active)
        assertEquals(100, held!!.left)
        // After the window the EMA moves 40% toward the new face.
        tracker.onFaces(listOf(face(500, 500, 900, 900)), nowMs = 500L)
        val moved = tracker.aeRegionSensor(maxAeRegions = 1, manualExposure = false, nowMs = 500L, active = active)
        assertEquals(260, moved!!.left) // 100 + 0.4 * (500 - 100)
        assertEquals(260, moved.top)
    }

    @Test fun faceTrackerClearsAfterLoss() {
        val tracker = FaceAeTracker()
        tracker.onFaces(listOf(face(0, 0, 100, 100)), nowMs = 0L)
        tracker.onFaces(emptyList(), nowMs = 500L)
        assertNotNull(tracker.viewRect(IntRect(0, 0, 4080, 3072), 90, front = false))
        tracker.onFaces(emptyList(), nowMs = 1_501L)
        assertNull(tracker.viewRect(IntRect(0, 0, 4080, 3072), 90, front = false))
    }

    @Test fun faceAeRegionGatesMatchDump() {
        val tracker = FaceAeTracker()
        tracker.onFaces(listOf(face(100, 100, 200, 200)), nowMs = 0L)
        val active = IntRect(0, 0, 4080, 3072)
        // SM-M556B both lenses: CONTROL_MAX_REGIONS_AE == 0 -> always inert.
        assertNull(tracker.aeRegionSensor(maxAeRegions = 0, manualExposure = false, nowMs = 10L, active = active))
        // Manual exposure locks the feed out.
        assertNull(tracker.aeRegionSensor(maxAeRegions = 1, manualExposure = true, nowMs = 10L, active = active))
        // Manual tap suppresses for 2.5 s, then the feed returns.
        tracker.onManualTap(nowMs = 1_000L)
        assertNull(tracker.aeRegionSensor(maxAeRegions = 1, manualExposure = false, nowMs = 3_499L, active = active))
        assertNotNull(tracker.aeRegionSensor(maxAeRegions = 1, manualExposure = false, nowMs = 3_500L, active = active))
    }

    @Test fun faceTrackerViewRectUsesVisibleField() {
        val tracker = FaceAeTracker()
        val visible = IntRect(0, 0, 4080, 3072)
        assertNull(tracker.viewRect(visible, sensorOrientation = 90, front = false))
        tracker.onFaces(listOf(face(1020, 768, 3060, 2304)), nowMs = 0L)
        val rect = tracker.viewRect(visible, sensorOrientation = 90, front = false)
        assertNotNull(rect)
        // Centre of the face maps back to the centre of the view.
        assertEquals(0.5f, (rect!!.left + rect.right) / 2f, 0.01f)
        assertEquals(0.5f, (rect.top + rect.bottom) / 2f, 0.01f)
    }

    // ---- Deferred-gate one-shot composition (front capture regression) ----

    @Test fun screenFlashSettleReentryDoesNotRearmGate() {
        // Regression: takeStill used to re-evaluate screenFlashRequested on
        // the settle re-entry, find the same conditions still true, re-arm
        // the gate and loop forever — front photos were never captured.
        val gate = ScreenFlashCoordinator()
        val requested = StillRequestPolicy.screenFlashRequested(
            ScreenFlashMode.AUTO, frontLens = true, CaptureMode.PHOTO,
            manualExposure = false, iso = 1600, exposureNs = 16_666_666L,
        )
        assertTrue(requested)
        // First shutter intent runs the settle.
        assertTrue(
            DeferredGatePolicy.shouldRunScreenFlash(
                skipGates = false, awaiting = gate.isAwaiting,
                manualExposure = false, frontLens = true, requested = requested,
            ),
        )
        val token = gate.begin()
        // While awaiting, a second shutter intent is ignored.
        assertFalse(
            DeferredGatePolicy.shouldRunScreenFlash(
                skipGates = false, awaiting = gate.isAwaiting,
                manualExposure = false, frontLens = true, requested = requested,
            ),
        )
        // Settle consumes the token and re-enters with skipGates = true.
        // The request conditions are unchanged (still requested), yet the
        // gate must NOT run again or the capture starves.
        assertTrue(gate.consume(token))
        assertFalse(
            DeferredGatePolicy.shouldRunScreenFlash(
                skipGates = true, awaiting = gate.isAwaiting,
                manualExposure = false, frontLens = true, requested = requested,
            ),
        )
        // And the plain non-requested cases still never defer.
        assertFalse(
            DeferredGatePolicy.shouldRunScreenFlash(
                skipGates = false, awaiting = false,
                manualExposure = false, frontLens = true, requested = false,
            ),
        )
        assertFalse(
            DeferredGatePolicy.shouldRunScreenFlash(
                skipGates = false, awaiting = false,
                manualExposure = true, frontLens = true, requested = true,
            ),
        )
    }

    @Test fun precaptureCompletionReentryDoesNotRearmGate() {
        // Same one-shot shape on the rear flash path: after the precapture
        // completes, re-entry must proceed to the still, not re-precapture.
        val gate = PrecaptureCoordinator()
        fun decide(skip: Boolean) = DeferredGatePolicy.shouldRunPrecapture(
            skipGates = skip, awaiting = gate.isAwaiting, manualExposure = false,
            mainLens = true, flashMode = FlashMode.ON,
            precaptureAvailable = true, aeModeAvailable = true,
        )
        assertTrue(decide(skip = false))
        val token = gate.begin()
        assertFalse(decide(skip = false)) // awaiting: second shutter ignored
        assertTrue(gate.consume(token))
        assertFalse(decide(skip = true)) // completion re-entry captures now
        assertTrue(decide(skip = false)) // a fresh shutter intent may defer again
        // Flash OFF never defers, whatever the latch state.
        assertFalse(
            DeferredGatePolicy.shouldRunPrecapture(
                skipGates = false, awaiting = false, manualExposure = false,
                mainLens = true, flashMode = FlashMode.OFF,
                precaptureAvailable = true, aeModeAvailable = true,
            ),
        )
    }
}
