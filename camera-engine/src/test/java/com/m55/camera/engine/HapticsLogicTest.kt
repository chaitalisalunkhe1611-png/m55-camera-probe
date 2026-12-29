package com.m55.camera.engine

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pass-7 haptics decisions: detent crossings, level hysteresis, shutter tier order. */
class HapticsLogicTest {

    private val stops = listOf(0f, 0.25f, 0.5f, 0.75f, 1f)

    @Test fun firstPositionOnlySeeds() {
        val tracker = DetentTracker(stops)
        assertFalse(tracker.onPosition(0.5f, 0L))
        assertEquals(0, tracker.fires)
        assertEquals(0, tracker.crossings)
    }

    @Test fun crossingMidpointFiresOncePerDetent() {
        val tracker = DetentTracker(stops)
        tracker.onPosition(0f, 0L)
        assertTrue(tracker.onPosition(0.2f, 100L)) // crossed 0.125 midpoint into 0.25 stop
        assertFalse(tracker.onPosition(0.21f, 200L)) // still nearest 0.25
        assertTrue(tracker.onPosition(0.4f, 300L)) // into 0.5 stop
        assertEquals(2, tracker.fires)
        assertEquals(2, tracker.crossings)
    }

    @Test fun flingIsRateLimitedButCountsCrossings() {
        val tracker = DetentTracker(stops, minIntervalMs = 100L)
        tracker.onPosition(0f, 0L)
        assertTrue(tracker.onPosition(0.3f, 1_000L))
        assertFalse(tracker.onPosition(0.6f, 1_010L)) // inside 100 ms: counted, not fired
        assertEquals(2, tracker.crossings)
        assertEquals(1, tracker.fires)
        assertTrue(tracker.onPosition(0.9f, 1_200L)) // rate window passed; jumps stops 2 -> 4
        assertEquals(4, tracker.crossings)
        assertEquals(2, tracker.fires)
    }

    @Test fun multiStopJumpCountsEveryCrossing() {
        val tracker = DetentTracker(stops)
        tracker.onPosition(0f, 0L)
        assertTrue(tracker.onPosition(1f, 500L))
        assertEquals(4, tracker.crossings)
    }

    @Test fun levelSnapFiresOnceOnEnteringHalfDegree() {
        val gate = LevelSnapGate()
        // Starts latched: level at first sample must not fire.
        assertFalse(gate.onRoll(0.1f, 0L))
        assertFalse(gate.onRoll(2.0f, 10L)) // exits beyond 1.5° (re-armed, >800 ms since init)
        assertFalse(gate.onRoll(1.0f, 20L)) // between bands: nothing
        assertTrue(gate.onRoll(0.4f, 30L)) // entering ±0.5° fires
        assertFalse(gate.onRoll(0.2f, 40L)) // latched again
        assertEquals(1, gate.fires)
    }

    @Test fun levelSnapRearmNeedsExitAnd800ms() {
        val gate = LevelSnapGate()
        gate.onRoll(3f, 0L)
        assertTrue(gate.onRoll(0f, 100L)) // fires, lastFire=100
        assertFalse(gate.onRoll(2f, 200L)) // beyond exit but only 100 ms later: not re-armed
        assertFalse(gate.onRoll(0f, 300L)) // still latched
        assertFalse(gate.onRoll(2f, 1_000L)) // exit again, now >800 ms since fire: re-arms
        assertTrue(gate.onRoll(0.3f, 1_100L))
        assertEquals(2, gate.fires)
    }

    @Test fun shutterTierOrder() {
        assertEquals(
            ShutterTier.ENVELOPE,
            ShutterTierChooser.choose(sdkInt = 36, envelopeSupported = true, primitivesSupported = true),
        )
        assertEquals(
            ShutterTier.COMPOSITION,
            ShutterTierChooser.choose(sdkInt = 36, envelopeSupported = false, primitivesSupported = true),
        )
        assertEquals(
            ShutterTier.COMPOSITION,
            ShutterTierChooser.choose(sdkInt = 34, envelopeSupported = true, primitivesSupported = true),
        )
        assertEquals(
            ShutterTier.PREDEFINED,
            ShutterTierChooser.choose(sdkInt = 36, envelopeSupported = false, primitivesSupported = false),
        )
        assertEquals(
            ShutterTier.PREDEFINED,
            ShutterTierChooser.choose(sdkInt = 34, envelopeSupported = false, primitivesSupported = false),
        )
    }

    @Test fun fakeRecordsClickBeforeAwaitCompletes() = runBlocking {
        val fake = FakeHapticEngine()
        fake.detent(dense = false)
        fake.detent(dense = true)
        fake.levelSnap()
        fake.shutterClickAndAwait()
        assertEquals(2, fake.detents)
        assertEquals(1, fake.denseDetents)
        assertEquals(1, fake.snaps)
        assertEquals(1, fake.clicks)
        assertEquals(listOf("detent", "detent-dense", "snap", "click:PREDEFINED", "click-awaited"), fake.events)
    }
}
