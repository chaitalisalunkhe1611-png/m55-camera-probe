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

    @Test fun frontStaticChainRendersNeutral() {
        // Pass-9: the front lens has its own dump forward matrices; the
        // static chain through them must still send (1,1,1) to neutral.
        val m = ColorPipeline.matrix(
            perShotTransform = null,
            forwardD65 = ColorPipeline.M55_FRONT_FORWARD_D65,
            forwardStdA = ColorPipeline.M55_FRONT_FORWARD_STD_A,
            redGain = 1.6f, blueGain = 1.6f,
        )
        assertNotNull(m)
        assertEquals(1f, m!![0] + m[1] + m[2], 0.02f)
        assertEquals(1f, m[3] + m[4] + m[5], 0.02f)
        assertEquals(1f, m[6] + m[7] + m[8], 0.02f)
    }

    @Test fun frontTungstenEndpointUsesFrontStdA() {
        val xyzD50ToSrgb = floatArrayOf(
            3.1338561f, -1.6168667f, -0.4906146f,
            -0.9787684f, 1.9161415f, 0.0334540f,
            0.0719453f, -0.2289914f, 1.4052427f,
        )
        val aComposed = ColorPipeline.multiply(xyzD50ToSrgb, ColorPipeline.M55_FRONT_FORWARD_STD_A)
        val m = ColorPipeline.matrix(
            null, ColorPipeline.M55_FRONT_FORWARD_D65, ColorPipeline.M55_FRONT_FORWARD_STD_A,
            redGain = 0.5f, greenGain = 1f, blueGain = 4f,
        )
        assertArrayEquals(aComposed, m!!, 1e-6f)
    }

    @Test fun frontIlluminantAnchorIsExact() {
        // The calibration triple maps to t = 0 through the front matrix too.
        assertEquals(0f, ColorPipeline.illuminantT(1.6f, 1f, 1.6f, ColorPipeline.M55_FRONT_FORWARD_D65), 0f)
        // Front and rear matrices are distinct measurements, not copies.
        assertFalse(ColorPipeline.M55_FRONT_FORWARD_D65.contentEquals(ColorPipeline.M55_FORWARD_D65))
        assertFalse(ColorPipeline.M55_FRONT_FORWARD_STD_A.contentEquals(ColorPipeline.M55_FORWARD_STD_A))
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

    @Test fun interpolantFollowsTheGainImpliedIlluminant() {
        // Camera2 COLOR_CORRECTION_GAINS are multipliers: a tungsten shot is
        // corrected with low-red / high-blue gains and must land on the Std-A
        // matrix, daylight needs red-boosted gains and lands on D65. (The
        // pass-3 hard switch had this direction inverted — audited in
        // docs/research-pass-4.md §1.2.) Extreme gain ratios clamp onto the
        // endpoints and must reproduce them exactly.
        val xyzD50ToSrgb = floatArrayOf(
            3.1338561f, -1.6168667f, -0.4906146f,
            -0.9787684f, 1.9161415f, 0.0334540f,
            0.0719453f, -0.2289914f, 1.4052427f,
        )
        val d65Composed = ColorPipeline.multiply(xyzD50ToSrgb, ColorPipeline.M55_FORWARD_D65)
        val aComposed = ColorPipeline.multiply(xyzD50ToSrgb, ColorPipeline.M55_FORWARD_STD_A)
        assertArrayEquals(aComposed, ColorPipeline.matrix(null, redGain = 0.5f, greenGain = 1f, blueGain = 4f)!!, 1e-6f)
        assertArrayEquals(d65Composed, ColorPipeline.matrix(null, redGain = 4f, greenGain = 1f, blueGain = 0.5f)!!, 1e-6f)
        // Interior gain ratios interpolate smoothly between the endpoints.
        val tungsten = ColorPipeline.matrix(null, redGain = 1.2f, greenGain = 1f, blueGain = 1.6f)!!
        val daylight = ColorPipeline.matrix(null, redGain = 2.0f, greenGain = 1f, blueGain = 1.1f)!!
        assertFalse(daylight.contentEquals(tungsten))
        assertTrue(ColorPipeline.illuminantT(1.2f, 1f, 1.6f) > ColorPipeline.illuminantT(2.0f, 1f, 1.1f))
    }

    @Test fun blendForwardHonoursEndpointsMidpointAndFallbacks() {
        val a = ColorPipeline.M55_FORWARD_D65
        val b = ColorPipeline.M55_FORWARD_STD_A
        assertArrayEquals(a, ColorPipeline.blendForward(a, b, 0f)!!, 0f)
        assertArrayEquals(b, ColorPipeline.blendForward(a, b, 1f)!!, 0f)
        val mid = ColorPipeline.blendForward(a, b, 0.5f)!!
        for (i in 0..8) assertEquals((a[i] + b[i]) / 2f, mid[i], 1e-6f)
        // A single valid matrix is returned unchanged; neither -> null.
        assertArrayEquals(a, ColorPipeline.blendForward(a, null, 0.7f)!!, 0f)
        assertArrayEquals(b, ColorPipeline.blendForward(null, b, 0.2f)!!, 0f)
        assertNull(ColorPipeline.blendForward(null, null, 0.5f))
    }

    @Test fun illuminantWeightIsClampedFiniteAndMonotone() {
        val tNan = ColorPipeline.illuminantT(Float.NaN, 1f, 2f)
        assertTrue(tNan.isFinite() && tNan in 0f..1f)
        val mired = ColorPipeline.estimateMired(0.5f, 1f, 4f)
        assertTrue(mired in ColorPipeline.MIRED_D65..ColorPipeline.MIRED_STD_A)
        // More blue correction (tungsten) must move the weight toward Std-A
        // and more red correction (daylight) toward D65; the extremes clamp.
        val warm = ColorPipeline.illuminantT(0.5f, 1f, 4f)
        val cool = ColorPipeline.illuminantT(4f, 1f, 0.5f)
        assertTrue(warm > cool)
        assertEquals(0f, cool, 0f)
        assertEquals(1f, warm, 0f)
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
