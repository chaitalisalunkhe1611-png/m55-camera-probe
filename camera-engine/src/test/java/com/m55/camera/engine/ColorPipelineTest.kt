package com.m55.camera.engine

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ColorPipelineTest {

    @Test fun d50WhiteReachesNeutralSrgbThroughTheStaticChain() {
        // The M55 D65 forward matrix maps white-balanced sensor RGB (1,1,1) to
        // the D50 white point; the composed render matrix must send it to a
        // neutral linear-sRGB triple.
        val m = ColorPipeline.matrix(
            perShotTransform = null, redGain = 1.6f, blueGain = 1.6f,
        )
        assertNotNull(m)
        val r = m!![0] + m[1] + m[2]
        val g = m[3] + m[4] + m[5]
        val b = m[6] + m[7] + m[8]
        assertEquals(1f, r, 0.02f)
        assertEquals(1f, g, 0.02f)
        assertEquals(1f, b, 0.02f)
    }

    @Test fun perShotTransformWinsOverStaticMatrices() {
        val perShot = FloatArray(9) { 0.5f }
        val m = ColorPipeline.matrix(perShot, redGain = 1f, blueGain = 2f)
        assertArrayEquals(perShot, m!!, 0f)
    }

    @Test fun invalidPerShotFallsBackToStatic() {
        val nan = FloatArray(9) { Float.NaN }
        assertFalse(ColorPipeline.usable(nan))
        val m = ColorPipeline.matrix(nan, redGain = 1f, blueGain = 2f)
        assertNotNull(m)
        assertTrue(ColorPipeline.usable(m))
    }

    @Test fun illuminantPickFollowsBlueVersusRedGain() {
        val daylight = ColorPipeline.matrix(null, redGain = 1.2f, blueGain = 1.6f)!!
        val tungsten = ColorPipeline.matrix(null, redGain = 2.0f, blueGain = 1.1f)!!
        assertFalse(daylight.contentEquals(tungsten))
        // Explicit matrices are honoured as given (tested selection above maps
        // onto M55_FORWARD_D65 vs M55_FORWARD_STD_A defaults).
        val swapped = ColorPipeline.matrix(
            null,
            forwardD65 = ColorPipeline.M55_FORWARD_STD_A,
            forwardStdA = ColorPipeline.M55_FORWARD_D65,
            redGain = 1.2f, blueGain = 1.6f,
        )!!
        assertTrue(swapped.contentEquals(tungsten))
    }

    @Test fun missingOrNullMatricesReturnNull() {
        assertNull(ColorPipeline.matrix(null, forwardD65 = null, forwardStdA = null, redGain = 1f, blueGain = 1f))
        assertNull(
            ColorPipeline.matrix(
                FloatArray(0), forwardD65 = null, forwardStdA = null, redGain = 1f, blueGain = 1f,
            )
        )
    }

    @Test fun outOfRangeOrDegenerateMatricesAreRejected() {
        assertFalse(ColorPipeline.usable(FloatArray(9) { 20f }))
        assertFalse(ColorPipeline.usable(FloatArray(9) { -9f }))
        assertFalse(ColorPipeline.usable(FloatArray(9) { 0f }))
        assertFalse(ColorPipeline.usable(FloatArray(8) { 1f }))
        assertFalse(ColorPipeline.usable(null))
    }

    @Test fun wbGainsClampAndAverageTheGreenPair() {
        val g = ColorPipeline.wbGains(10f, 0.2f, 0.4f, Float.NaN)
        assertEquals(4f, g[0], 0f)
        assertEquals(0.5f, g[1], 0f)
        assertEquals(g[1], g[2], 0f)
        assertEquals(1.6f, g[3], 0f) // non-finite falls back to the neutral default
        val normal = ColorPipeline.wbGains(1.6f, 1.0f, 1.1f, 1.9f)
        assertEquals(1.05f, normal[1], 1e-6f)
        assertEquals(1.6f, normal[0], 0f)
        assertEquals(1.9f, normal[3], 0f)
    }

    @Test fun multiplyIsStandardRowMajorProduct() {
        val identity = FloatArray(9) { i -> if (i % 4 == 0) 1f else 0f }
        val a = ColorPipeline.M55_FORWARD_D65
        val product = ColorPipeline.multiply(identity, a)
        assertArrayEquals(a, product, 0f)
    }
}
