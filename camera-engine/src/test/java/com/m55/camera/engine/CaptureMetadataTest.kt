package com.m55.camera.engine

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureMetadataTest {

    @Test fun noiseProfilesPackFlattenedPairsWithNanFallback() {
        // Flattened [S0, O0, S1, O1, S2, O2, S3, O3] per frame; invalid entries
        // become NaN so the native falls back to its session sigma.
        val profiles = listOf(
            doubleArrayOf(0.01, 0.02, 0.03, 0.04, 0.05, 0.06, 0.07, 0.08),
            doubleArrayOf(0.09, 0.10, Double.NaN, 0.12, 0.13, 0.14, 0.15, 0.16),
            null,
        )
        val packed = CaptureMetadata.noiseProfiles(profiles)
        assertEquals(24, packed.size)
        assertEquals(0.01f, packed[0], 0f)
        assertEquals(0.02f, packed[1], 0f)
        assertEquals(0.07f, packed[6], 0f)
        assertEquals(0.08f, packed[7], 0f)
        assertEquals(0.09f, packed[8], 0f)
        assertEquals(0.10f, packed[9], 0f)
        assertTrue(packed[10].isNaN()) // invalid slope falls back natively
        assertEquals(0.12f, packed[11], 0f)
        for (i in 16 until 24) assertTrue(packed[i].isNaN())
    }

    @Test fun noiseProfilesRejectOutOfRangeEntries() {
        val packed = CaptureMetadata.noiseProfiles(
            listOf(doubleArrayOf(2.0, -1.0, 0.0, 1.0, 0.1, 0.2, 0.3, 0.4)),
        )
        assertTrue(packed[0].isNaN())
        assertTrue(packed[1].isNaN())
        assertEquals(0.0f, packed[2], 0f)
        assertEquals(1.0f, packed[3], 0f)
        assertEquals(0.1f, packed[4], 0f)
    }

    @Test fun noiseProfilesRejectWrongLengths() {
        val packed = CaptureMetadata.noiseProfiles(listOf(doubleArrayOf(0.1, 0.2)))
        for (v in packed) assertTrue(v.isNaN())
    }

    @Test fun frameCalibrationPrefersValidDynamicLevels() {
        val cal = CaptureMetadata.frameCalibration(
            dynamicBlackLevels = listOf(floatArrayOf(65f, 64f, 66f, 64f)),
            dynamicWhiteLevels = listOf(1022),
            staticBlack = intArrayOf(64, 64, 64, 64),
            staticWhite = 1023,
        )
        assertEquals(5, cal.size)
        assertArrayEquals(floatArrayOf(65f, 64f, 66f, 64f, 1022f), cal, 0f)
    }

    @Test fun frameCalibrationFallsBackToStaticsWithoutThrowing() {
        val cal = CaptureMetadata.frameCalibration(
            dynamicBlackLevels = listOf(null, floatArrayOf(300f, 300f, 300f, 300f), floatArrayOf(64f, 64f)),
            dynamicWhiteLevels = listOf(null, 5000, 0),
            staticBlack = intArrayOf(64, 63, 64, 65),
            staticWhite = 1023,
        )
        assertEquals(15, cal.size)
        // Frame 0: missing dynamic levels -> all statics.
        assertArrayEquals(floatArrayOf(64f, 63f, 64f, 65f, 1023f), cal.copyOfRange(0, 5), 0f)
        // Frame 1: black out of range -> statics, white out of range -> static.
        assertArrayEquals(floatArrayOf(64f, 63f, 64f, 65f, 1023f), cal.copyOfRange(5, 10), 0f)
        // Frame 2: wrong shapes -> statics.
        assertArrayEquals(floatArrayOf(64f, 63f, 64f, 65f, 1023f), cal.copyOfRange(10, 15), 0f)
    }

    @Test fun frameCalibrationFallbackIsPerSlot() {
        val cal = CaptureMetadata.frameCalibration(
            dynamicBlackLevels = listOf(floatArrayOf(300f, 64f, 66f, 300f)),
            dynamicWhiteLevels = listOf(1022),
            staticBlack = intArrayOf(64, 63, 64, 65),
            staticWhite = 1023,
        )
        assertArrayEquals(floatArrayOf(64f, 64f, 66f, 65f, 1022f), cal, 0f)
    }

    @Test fun frameCalibrationKeepsRoundedBlackBelowWhite() {
        val cal = CaptureMetadata.frameCalibration(
            dynamicBlackLevels = listOf(floatArrayOf(1.6f, 0f, 1.4f, 1.5f)),
            dynamicWhiteLevels = listOf(2),
            staticBlack = intArrayOf(64, 64, 64, 64),
            staticWhite = 1023,
        )
        assertArrayEquals(floatArrayOf(1f, 0f, 1.4f, 1f, 2f), cal, 0f)

        val lowWhite = CaptureMetadata.frameCalibration(
            dynamicBlackLevels = listOf(null),
            dynamicWhiteLevels = listOf(null),
            staticBlack = intArrayOf(64, 64, 64, 64),
            staticWhite = 2,
        )
        assertArrayEquals(floatArrayOf(1f, 1f, 1f, 1f, 2f), lowWhite, 0f)
    }

    @Test fun exposureUnitIsNsTimesIsoAndRejectsGarbage() {
        assertEquals(250_000_000.0f * 100f, CaptureMetadata.exposureUnit(250_000_000L, 100)!!, 1e6f)
        assertNull(CaptureMetadata.exposureUnit(null, 100))
        assertNull(CaptureMetadata.exposureUnit(10L, null))
        assertNull(CaptureMetadata.exposureUnit(0L, 100))
        assertNull(CaptureMetadata.exposureUnit(10L, -5))
        assertNull(CaptureMetadata.exposureUnit(Long.MAX_VALUE, 6400)) // overflow envelope
    }

    @Test fun lensShadingGateRequiresModeAndKeyTogether() {
        assertTrue(CaptureMetadata.lensShadingMapSupported(intArrayOf(0, 1), true))
        assertFalse(CaptureMetadata.lensShadingMapSupported(intArrayOf(0, 1), false))
        assertFalse(CaptureMetadata.lensShadingMapSupported(intArrayOf(0), true))
        assertFalse(CaptureMetadata.lensShadingMapSupported(null, true))
        assertFalse(CaptureMetadata.lensShadingMapSupported(null, false))
    }

    @Test fun aberrationModeGatesSingleFrameStillsOnly() {
        // M55 dump advertises [OFF, FAST, HIGH_QUALITY] on both lenses (§1 of
        // docs/research-pass-5.md): a single still gets HIGH_QUALITY...
        assertEquals(2, CaptureMetadata.aberrationMode(intArrayOf(0, 1, 2), true, true))
        // ...FAST when only FAST is advertised...
        assertEquals(1, CaptureMetadata.aberrationMode(intArrayOf(0, 1), true, true))
        // ...and nothing when neither quality nor the request key is present.
        assertNull(CaptureMetadata.aberrationMode(intArrayOf(0), true, true))
        assertNull(CaptureMetadata.aberrationMode(intArrayOf(0, 1, 2), false, true))
        assertNull(CaptureMetadata.aberrationMode(null, true, true))
        // Bursts and preview/video (singleFrameStill = false) never carry the
        // key: HIGH_QUALITY may reduce capture rate (AOSP), so Night/AEB burst
        // pacing and video frame pacing must stay at the HAL default.
        assertNull(CaptureMetadata.aberrationMode(intArrayOf(0, 1, 2), true, false))
        assertNull(CaptureMetadata.aberrationMode(intArrayOf(0, 1), true, false))
    }

    @Test fun camera2CfaPatternUsesReadingOrderAndDoesNotGuessUnknownHardware() {
        assertEquals("RGGB", CaptureMetadata.camera2CfaPattern(0))
        assertEquals("GRBG", CaptureMetadata.camera2CfaPattern(1))
        assertEquals("GBRG", CaptureMetadata.camera2CfaPattern(2))
        assertEquals("BGGR", CaptureMetadata.camera2CfaPattern(3))
        assertEquals("UNKNOWN", CaptureMetadata.camera2CfaPattern(null))
        assertEquals("UNKNOWN", CaptureMetadata.camera2CfaPattern(4)) // RGB, not Bayer
    }

    @Test fun mergedCalibrationStaysInsideNativeContract() {
        // Whatever mix of dynamic/static goes in, the packed array must satisfy
        // the native parseFrameCalibration envelope (black [0,256], white [2,1023]).
        val cal = CaptureMetadata.frameCalibration(
            dynamicBlackLevels = listOf(floatArrayOf(-10f, 999f, 64f, 64f), null),
            dynamicWhiteLevels = listOf(1, null),
            staticBlack = intArrayOf(-5, 300, 64, 64),
            staticWhite = 5000,
        )
        for (frame in 0 until 2) {
            for (c in 0 until 4) {
                val v = cal[frame * 5 + c]
                assertTrue(v in 0f..256f)
            }
            assertTrue(cal[frame * 5 + 4] in 2f..1023f)
        }
    }
}
