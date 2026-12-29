package com.m55.camera.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pass-7 focus loupe: ratio/crop maths and the 800 ms restore state machine. */
class FocusLoupeTest {

    private val active = IntRect(0, 0, 4080, 3072)

    @Test fun targetRatioIsActiveOverPreviewClamped() {
        assertEquals(4080f / 1440f, FocusLoupe.targetRatio(4080, 1440, 10f), 1e-4f)
        assertEquals(2f, FocusLoupe.targetRatio(4080, 1440, 2f), 1e-6f)
        assertEquals(1f, FocusLoupe.targetRatio(0, 1440, 10f), 1e-6f)
        assertEquals(1f, FocusLoupe.targetRatio(4080, 0, 10f), 1e-6f)
    }

    @Test fun cropRectCentresAndClamps() {
        val centre = FocusLoupe.cropRect(active, 0.5f, 0.5f, 2f)
        assertEquals(IntRect(1020, 768, 3060, 2304), centre)
        // Corner centres clamp inside the active array.
        val corner = FocusLoupe.cropRect(active, 0f, 0f, 2f)
        assertEquals(0, corner.left)
        assertEquals(0, corner.top)
        val far = FocusLoupe.cropRect(active, 1f, 1f, 2f)
        assertEquals(4080, far.right)
        assertEquals(3072, far.bottom)
        // Ratio 1 = whole array.
        assertEquals(active, FocusLoupe.cropRect(active, 0.5f, 0.5f, 1f))
    }

    @Test fun controllerActivatesOnMoveAndRestoresAfter800ms() {
        val loupe = FocusLoupeController(activeWidth = 4080, previewWidth = 1440, zoomMax = 10f)
        assertFalse(loupe.state.active)
        assertNull(loupe.cropRect(active))
        loupe.onFocusMoved(nowMs = 1_000L)
        assertTrue(loupe.state.active)
        assertFalse(loupe.dueForRestore(1_799L))
        assertTrue(loupe.dueForRestore(1_800L))
        // Pan restarts the timer and moves the centre.
        loupe.onPan(0.1f, -0.05f, nowMs = 1_500L)
        assertEquals(0.6f, loupe.state.centreX, 1e-6f)
        assertEquals(0.45f, loupe.state.centreY, 1e-6f)
        assertFalse(loupe.dueForRestore(2_299L))
        assertTrue(loupe.dueForRestore(2_300L))
        val restored = loupe.restore()
        assertFalse(restored.active)
        assertEquals(0.5f, restored.centreX, 1e-6f)
        assertNull(loupe.cropRect(active))
    }

    @Test fun panIsClampedAndIgnoredWhileInactive() {
        val loupe = FocusLoupeController(activeWidth = 4080, previewWidth = 1440, zoomMax = 10f)
        loupe.onPan(0.5f, 0.5f, nowMs = 0L) // inactive: no-op
        assertEquals(0.5f, loupe.state.centreX, 1e-6f)
        loupe.onFocusMoved(nowMs = 0L)
        loupe.onPan(10f, -10f, nowMs = 10L)
        assertEquals(1f, loupe.state.centreX, 1e-6f)
        assertEquals(0f, loupe.state.centreY, 1e-6f)
    }
}
