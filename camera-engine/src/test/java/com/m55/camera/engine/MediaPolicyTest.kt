package com.m55.camera.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaPolicyTest {
    @Test fun flatSdrCurveIsFiniteBoundedAndMonotonic() {
        val c = flatSdrCurve()
        assertEquals(10, c.size)
        for (v in c) assertTrue(v.isFinite() && v in 0f..1f)
        for (i in 2 until c.size step 2) {
            assertTrue(c[i] > c[i-2])
            assertTrue(c[i+1] > c[i-1])
        }
        assertEquals(0f, c.first(), 0f)
        assertEquals(1f, c[c.lastIndex-1], 0f)
    }

    @Test fun m55RegularFrameIntervalsAndShutterAngles() {
        assertTrue(VideoQuality.UHD30.fitsStream(33_333_333))
        assertTrue(VideoQuality.FHD30.fitsStream(33_333_333))
        assertFalse(VideoQuality.FHD60.fitsStream(33_333_333))
        assertFalse(VideoQuality.FHD30.fitsStream(0))
        assertTrue(VideoQuality.FHD60.fitsStream(16_666_667))
        assertEquals(16_666_666L, VideoQuality.FHD30.halfShutterNs)
        assertEquals(8_333_333L, VideoQuality.FHD60.halfShutterNs)
    }

    @Test fun selectionNeverInventsUnsupportedCombinationsOrBitrates() {
        val fhd = VideoFormat(VideoQuality.FHD30, VideoCodec.HEVC, 10_000_000, 1_000_000, 15_000_000, true)
        val uhd = fhd.copy(quality = VideoQuality.UHD30, codec = VideoCodec.AVC)
        val state = VideoState(formats = listOf(fhd, uhd), format = fhd)
        assertEquals(listOf(VideoCodec.HEVC), state.codecs)
        assertEquals(state, state.select(VideoQuality.FHD60, VideoCodec.AVC))
        assertEquals(uhd, state.select(VideoQuality.UHD30, VideoCodec.HEVC).format)
        assertEquals(13_500_000, fhd.bitrate(Bitrate.HIGH))
        assertEquals(15_000_000, fhd.bitrate(Bitrate.PRO))
    }

    @Test fun clockExcludesPausesAndMeterHasBoundedPeaks() {
        val clock = RecordingClock()
        clock.resume(100)
        // Elapsed/peak pins unchanged; the meter gained an rmsDbfs column
        // (windowed RMS of maxAmplitude samples, docs/research-pass-4.md §2.4).
        assertEquals(RecordingMeter(1, 0, 0), clock.meter(1100, 32767))
        clock.pause(1600)
        assertEquals(RecordingMeter(1, -60, -3), clock.meter(8000, 0))
        clock.resume(8100)
        assertEquals(RecordingMeter(2, -6, -4), clock.meter(8600, 16384))
        assertEquals(RecordingMeter(3, null, -4), clock.meter(9600, null))
    }

    @Test fun guardStopsUhdBeforeAllVideo() {
        assertEquals(4, ThermalGuardState(thermalStatus = 2).maxNightFrames)
        val hot = ThermalGuardState(thermalStatus = 3)
        assertTrue(hot.blocksVideo(VideoQuality.UHD30))
        assertFalse(hot.blocksVideo(VideoQuality.FHD30))
        assertTrue(ThermalGuardState(thermalStatus = 4).blocksVideo(VideoQuality.FHD30))
        assertTrue(ThermalGuardState(batteryTempC = 43f).blocksVideo(VideoQuality.UHD30))
    }

    @Test fun orientationUsesCorrectFrontSignAndExifValues() {
        assertEquals(90, imageOrientation(90, 0, false))
        assertEquals(180, imageOrientation(90, 89, false))
        assertEquals(270, imageOrientation(270, 358, true))
        assertEquals(180, imageOrientation(270, 90, true))
        assertEquals(0, imageOrientation(270, 269, true))
        assertEquals(listOf(1, 6, 3, 8), listOf(0, 90, 180, 270).map(MediaStoreSaver::degreesToExifOrientation))
    }
}
