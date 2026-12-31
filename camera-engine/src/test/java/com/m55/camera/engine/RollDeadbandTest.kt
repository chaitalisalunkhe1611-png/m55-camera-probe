package com.m55.camera.engine

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RollDeadbandTest {
    @Test fun sensorJitterBelowThresholdIsSuppressed() {
        assertFalse(RollDeadband.shouldPublish(10f, 10.03f))
        assertFalse(RollDeadband.shouldPublish(10f, 9.96f))
    }

    @Test fun visibleChangeIsPublished() {
        assertTrue(RollDeadband.shouldPublish(10f, 10.2f))
        assertTrue(RollDeadband.shouldPublish(10f, 9.8f))
    }

    @Test fun slowDriftIsPublishedOnceItAccumulates() {
        // Compared with the last published value, so 0.05° steps still surface after two steps.
        var published = 0f
        var next = 0f
        repeat(2) {
            next += 0.05f
            if (RollDeadband.shouldPublish(published, next)) published = next
        }
        assertTrue(published > 0f)
    }

    @Test fun nonFiniteValuesAreNeverPublished() {
        assertFalse(RollDeadband.shouldPublish(0f, Float.NaN))
        assertFalse(RollDeadband.shouldPublish(0f, Float.POSITIVE_INFINITY))
    }

    @Test fun firstFiniteValueAlwaysPublishes() {
        assertTrue(RollDeadband.shouldPublish(Float.NaN, 0f))
    }
}
