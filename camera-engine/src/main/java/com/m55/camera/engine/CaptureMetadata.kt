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
     * Camera2 SENSOR_INFO_COLOR_FILTER_ARRANGEMENT values are stable API
     * constants: RGGB=0, GRBG=1, GBRG=2, BGGR=3. Keep this conversion pure so
     * the reading-order string used by manifests and DNG writers is testable
     * without an Android runtime. Unknown/non-Bayer values stay explicit;
     * callers must not silently treat them as GBRG.
     */
    fun camera2CfaPattern(arrangement: Int?): String = when (arrangement) {
        0 -> "RGGB"
        1 -> "GRBG"
        2 -> "GBRG"
        3 -> "BGGR"
        else -> "UNKNOWN"
    }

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
     * Black levels are also checked against the selected white level after the
     * same rounding used by the native parser; a driver reporting black >= white
     * must not turn into a rejected capture.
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
        val fallbackWhite = staticWhite.coerceIn(2, 1023)

        fun whiteForFrame(frame: Int): Int = dynamicWhiteLevels[frame]
            ?.takeIf { it in 2..1023 } ?: fallbackWhite

        // Match native parseFrameCalibration: black < white and the rounded
        // integer black must remain below the rounded integer white.
        fun validBlack(value: Float, white: Int): Boolean =
            value.isFinite() && value in 0f..256f && value < white.toFloat() &&
                (value + 0.5f).toInt() < white

        fun staticForSlot(slot: Int, white: Int): Float {
            val candidate = staticBlack[slot].toFloat().coerceIn(0f, 256f)
            return if (validBlack(candidate, white)) candidate else (white - 1).coerceIn(0, 256).toFloat()
        }

        return FloatArray(frames * 5) { index ->
            val frame = index / 5
            val slot = index % 5
            val white = whiteForFrame(frame)
            if (slot == 4) {
                white.toFloat()
            } else {
                val dynamic = dynamicBlackLevels[frame]
                val value = dynamic?.takeIf { it.size == 4 }?.get(slot)
                if (value != null && validBlack(value, white)) value else staticForSlot(slot, white)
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

    /**
     * Lateral-aberration correction mode for a still request, or null to leave
     * the HAL default untouched (docs/research-pass-5.md §2.4). Values are the
     * CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_* constants: 2 =
     * HIGH_QUALITY (may reduce capture rate), 1 = FAST (must not slow capture).
     * HIGH_QUALITY is therefore requested **only for single-frame stills**
     * (PHOTO/PORTRAIT): bursts (Night/AEB) and preview/video never carry the
     * key, so frame pacing there cannot be affected. The M55 dump advertises
     * [0, 1, 2] on both public cameras; anything else falls back to FAST, then
     * to leaving the key unset. Pure so the decision table is host-tested.
     */
    fun aberrationMode(availableModes: IntArray?, requestKeyAvailable: Boolean, singleFrameStill: Boolean): Int? {
        if (!singleFrameStill || !requestKeyAvailable) return null
        if (availableModes == null) return null
        return when {
            availableModes.contains(ABERRATION_HIGH_QUALITY) -> ABERRATION_HIGH_QUALITY
            availableModes.contains(ABERRATION_FAST) -> ABERRATION_FAST
            else -> null
        }
    }

    /** CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_FAST. */
    const val ABERRATION_FAST = 1

    /** CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY. */
    const val ABERRATION_HIGH_QUALITY = 2
}
