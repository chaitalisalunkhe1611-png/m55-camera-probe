package com.m55.camera.engine

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureMemoryLaneTest {
    @Test fun staleActivityCannotReleaseNewOwnerOrOverlapItsWork() {
        val a=Any()
        val b=Any()
        try {
            assertTrue(CaptureMemoryLane.acquire(a))
            assertTrue(CaptureMemoryLane.busy)
            assertFalse(CaptureMemoryLane.acquire(b))
            CaptureMemoryLane.release(b)
            assertTrue(CaptureMemoryLane.busy)
            CaptureMemoryLane.release(a)
            assertTrue(CaptureMemoryLane.acquire(b))
            CaptureMemoryLane.release(a)
            assertTrue(CaptureMemoryLane.busy)
        } finally {
            CaptureMemoryLane.release(a)
            CaptureMemoryLane.release(b)
        }
        assertFalse(CaptureMemoryLane.busy)
    }
}
