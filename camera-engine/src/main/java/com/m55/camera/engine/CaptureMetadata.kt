package com.m55.camera.engine

/**
 * Pack per-frame capture metadata into the arrays the Night merge and AEB
 * fusion JNI bridges expect. Everything here is pure Kotlin over primitive
 * arrays so the packing rules are host-unit-tested; the camera glue extracts
 * the raw arrays from CaptureResult keys.
 *
 * Native contracts (night_merger.cpp):
 *  - noiseProfiles: n*8 floats, [S, O] pairs per row-major quad channel,
 *    NaN = use the fallback sigma;
 *  - frameCalibration: n*5 floats, [4 per-channel black, white] per frame,
 *    black in [0, 256], white in [2, 1023]; empty = session statics;
 *  - exposureUnit: exposureTimeNs * ISO, the AEB normalization reference.
 */
internal object CaptureMetadata {

    /**
     * Flattened SENSOR_NOISE_PROFILE per frame: [S0, O0, S1, O1, ...] for the
     * 4 row-major quad channels; invalid entries become NaN (native fallback).
     * The camera glue flattens android.util.Pair so this stays pure.
     */
    fun noiseProfiles(profiles: List<DoubleArray?>): FloatArray {
        val frames = profiles.size
        return FloatArray(frames * 8) { index ->
            val profile = profiles[index / 8]
            val value = profile?.takeIf { it.size >= 8 }?.get(index % 8)
            value?.takeIf { it.isFinite() && it >= 0.0 && it <= 1.0 }?.toFloat() ?: Float.NaN
        }
    }

    /**
     * n*5 calibration floats. Per-frame dynamic black/white levels are used
     * when they are in range (SENSOR_DYNAMIC_BLACK_LEVEL is float[4],
     * SENSOR_DYNAMIC_WHITE_LEVEL is a single Integer); anything missing or out
     * of range falls back to the session statics so the native always receives
     * a valid array (it rejects malformed ones wholesale, dropping the capture).
     */
    fun frameCalibration(
        dynamicBlackLevels: List<FloatArray?>,
        dynamicWhiteLevels: List<Int?>,
        staticBlack: IntArray,
        staticWhite: Int,
    ): FloatArray {
        val frames = dynamicBlackLevels.size
        require(frames == dynamicWhiteLevels.size)
        require(staticBlack.size == 4)
        return FloatArray(frames * 5) { index ->
            val frame = index / 5
            val slot = index % 5
            if (slot < 4) {
                val dynamic = dynamicBlackLevels[frame]
                val value = dynamic?.takeIf { it.size == 4 }?.get(slot)
                value?.takeIf { it.isFinite() && it in 0f..256f } ?: staticBlack[slot].coerceIn(0, 256).toFloat()
            } else {
                val dynamic = dynamicWhiteLevels[frame]
                dynamic?.takeIf { it in 2..1023 }?.toFloat() ?: staticWhite.coerceIn(2, 1023).toFloat()
            }
        }
    }

    /** exposureTimeNs * ISO for AEB normalization; null when unusable. */
    fun exposureUnit(exposureTimeNs: Long?, iso: Int?): Float? {
        if (exposureTimeNs == null || iso == null) return null
        if (exposureTimeNs <= 0L || iso <= 0) return null
        val units = exposureTimeNs.toDouble() * iso
        if (!units.isFinite() || units <= 0.0 || units > 1.0e15) return null
        return units.toFloat()
    }

    /**
     * Lens-shading map gate: the ON mode (value 1) is advertised by
     * STATISTICS_INFO_AVAILABLE_LENS_SHADING_MAP_MODES and the request key is
     * exposed by this HAL. Pure so the gate is host-unit-tested.
     */
    fun lensShadingMapSupported(availableModes: IntArray?, requestKeyAvailable: Boolean): Boolean =
        requestKeyAvailable && availableModes?.contains(1) == true
}
