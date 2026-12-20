package com.m55.camera.engine

import android.media.MediaRecorder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioPolicyTest {

    @Test fun unprocessedIsSelectedOnlyWhenAdvertised() {
        assertEquals(MediaRecorder.AudioSource.UNPROCESSED,
            AudioSourcePolicy.select(preferUnprocessed = true, unprocessedProperty = "true"))
        assertEquals(MediaRecorder.AudioSource.CAMCORDER,
            AudioSourcePolicy.select(preferUnprocessed = true, unprocessedProperty = null))
        assertEquals(MediaRecorder.AudioSource.CAMCORDER,
            AudioSourcePolicy.select(preferUnprocessed = true, unprocessedProperty = "  "))
        assertEquals(MediaRecorder.AudioSource.CAMCORDER,
            AudioSourcePolicy.select(preferUnprocessed = true, unprocessedProperty = "false"))
        assertEquals(MediaRecorder.AudioSource.CAMCORDER,
            AudioSourcePolicy.select(preferUnprocessed = false, unprocessedProperty = "true"))
    }

    @Test fun capabilityGateReadsThePropertyShape() {
        assertFalse(AudioSourcePolicy.unprocessedSupported(null))
        assertFalse(AudioSourcePolicy.unprocessedSupported(""))
        assertFalse(AudioSourcePolicy.unprocessedSupported("false"))
        assertTrue(AudioSourcePolicy.unprocessedSupported("true"))
        assertTrue(AudioSourcePolicy.unprocessedSupported("TRUE"))
    }

    @Test fun peakDbfsPinsTheDocumentedValues() {
        assertEquals(0, AudioLevels.peakDbfs(32767))
        assertEquals(-6, AudioLevels.peakDbfs(16384))
        assertEquals(-20, AudioLevels.peakDbfs(3277))
        assertEquals(-60, AudioLevels.peakDbfs(1))
        assertEquals(-60, AudioLevels.peakDbfs(0))
        assertEquals(-60, AudioLevels.peakDbfs(-5))
    }

    @Test fun rmsDbfsIsTheWindowedRmsWithTheSameEnvelope() {
        assertEquals(0, AudioLevels.rmsDbfs(intArrayOf(32767, 32767, 32767)))
        assertEquals(-6, AudioLevels.rmsDbfs(intArrayOf(16384, 16384)))
        assertEquals(-60, AudioLevels.rmsDbfs(intArrayOf()))
        assertEquals(-60, AudioLevels.rmsDbfs(intArrayOf(0, 0)))
        // A spike in one of four samples: rms = 0.5 -> -6 dBFS.
        val mixed = AudioLevels.rmsDbfs(intArrayOf(32767, 0, 0, 0))
        assertEquals(-6, mixed)
    }
}
