package com.m55.camera.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class M55PerfTest {
    @Test fun formatsOneStableSingleLineWithCaptureFields() {
        val line = M55Perf.format(
            M55Perf.Event(
                mode = "NIGHT",
                lensId = "0",
                resolution = "4080x3072",
                frameCount = 8,
                noiseProfiles = 7,
                thermalLevel = "COOL",
                exposureTimeNs = 10_000_000L,
                iso = 800,
                audioSource = "none",
                nativeMergeDemosaicMs = 143,
                heapUsedKb = 12_345,
                pssKb = 54_321,
            ),
        )
        assertTrue(!line.contains('\n'))
        assertTrue(line.startsWith("M55Perf mode=NIGHT lens=0 resolution=4080x3072 frames=8 noiseProfiles=7"))
        assertTrue(line.contains("exposure_ns=10000000 iso=800 ev100=3.64"))
        assertTrue(line.contains("audio=none native_merge_demosaic_ms=143 native_portrait_ms=na"))
        assertTrue(line.endsWith("heap_used_kb=12345 pss_kb=54321"))
    }

    @Test fun missingMeasurementsAreExplicitAndTokensCannotBreakLogLines() {
        val line = M55Perf.format(
            M55Perf.Event(
                mode = "PRO VIDEO",
                lensId = "1",
                resolution = "1920x1080",
                frameCount = null,
                noiseProfiles = -4,
                thermalLevel = "warm level 2",
            ),
        )
        assertEquals(1, line.lineSequence().count())
        assertTrue(line.contains("mode=PRO_VIDEO lens=1 resolution=1920x1080 frames=na noiseProfiles=0"))
        assertTrue(line.contains("thermal=warm_level_2 exposure_ns=na iso=na ev100=na"))
        assertTrue(line.contains("native_merge_demosaic_ms=na native_portrait_ms=na"))
    }
}
