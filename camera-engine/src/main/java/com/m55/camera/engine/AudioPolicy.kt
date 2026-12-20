package com.m55.camera.engine

import android.media.MediaRecorder
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Gated audio-source selection and level metering math for Pro Video
 * (docs/research-pass-4.md §2.4). Pure Kotlin on purpose: the camera glue
 * owns every android.media framework call, this object is host-unit-tested.
 */
internal object AudioSourcePolicy {

    /**
     * CDD §5.11 + the MediaRecorder guidance: UNPROCESSED is exposed to
     * third-party apps only when the device reports a non-null value for
     * AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED. Without that
     * advertisement the signal may still be processed, so the selector stays
     * on the stable camcorder path. (M55 support is a runtime property check;
     * the camera dump does not cover audio - unverified until device tests.)
     */
    fun select(preferUnprocessed: Boolean, unprocessedProperty: String?): Int = when {
        preferUnprocessed && unprocessedSupported(unprocessedProperty) -> MediaRecorder.AudioSource.UNPROCESSED
        else -> MediaRecorder.AudioSource.CAMCORDER
    }

    /** CDD §5.11 [C-2-1]: only the literal advertised value "true" enables UNPROCESSED. */
    fun unprocessedSupported(unprocessedProperty: String?): Boolean =
        unprocessedProperty.equals("true", ignoreCase = true)
}

/**
 * Metering math over MediaRecorder.maxAmplitude readings. maxAmplitude is a
 * peak detector over roughly a 50 ms window, not sample-true audio: the
 * "peak" is exact for that window, the "RMS" is a windowed RMS of those
 * peaks (documented limitation, tighter than a single reading).
 */
internal object AudioLevels {

    /** 20·log10(peak/32767) in whole dBFS, clamped to the meter range [-60, 0]. */
    fun peakDbfs(amplitude: Int): Int {
        if (amplitude <= 0) return -60
        return (20.0 * log10(amplitude.coerceIn(1, 32767) / 32767.0)).roundToInt().coerceIn(-60, 0)
    }

    /** RMS over a window of maxAmplitude samples, same dBFS envelope. */
    fun rmsDbfs(window: IntArray): Int {
        if (window.isEmpty()) return -60
        var acc = 0.0
        for (sample in window) {
            val v = sample.coerceIn(0, 32767) / 32767.0
            acc += v * v
        }
        val rms = sqrt(acc / window.size)
        if (rms <= 0.0) return -60
        return (20.0 * log10(rms)).roundToInt().coerceIn(-60, 0)
    }
}
