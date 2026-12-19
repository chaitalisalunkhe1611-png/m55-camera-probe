package com.m55.camera.engine

import kotlin.math.abs

/**
 * Calibrated RAW-to-linear-sRGB colour composition for the Night/AEB renderers.
 *
 * Per-shot [android.hardware.camera2.CaptureResult.COLOR_CORRECTION_GAINS] and
 * COLOR_CORRECTION_TRANSFORM are preferred (the HAL's own white balance and
 * colour correction into linear sRGB). Otherwise the static DNG forward
 * matrices are used: ForwardMatrix1 (D65) when the scene is daylight-balanced
 * (blueGain >= redGain), ForwardMatrix2 (Std-A) for tungsten. DNG forward
 * matrices map white-balanced sensor RGB to XYZ D50 (the DNG profile
 * connection space), so they compose with the standard ICC XYZ-D50 to linear
 * sRGB matrix below. With neither available the renderer stays in sensor RGB
 * and logs the limitation instead of inventing a matrix.
 *
 * Pure Kotlin on purpose: the camera glue adapts camera2 types, this object is
 * host-unit-tested.
 */
internal object ColorPipeline {

    /** Standard ICC XYZ D50 (PCS) to linear sRGB matrix, row-major 3x3. */
    val XYZ_D50_TO_LINEAR_SRGB = floatArrayOf(
        3.1338561f, -1.6168667f, -0.4906146f,
        -0.9787684f, 1.9161415f, 0.0334540f,
        0.0719453f, -0.2289914f, 1.4052427f,
    )

    /** SM-M556B SENSOR_FORWARD_MATRIX1 (D65), rational/128 from the camera dump. */
    val M55_FORWARD_D65 = floatArrayOf(
        93f / 128f, 18f / 128f, 12f / 128f,
        33f / 128f, 109f / 128f, -14f / 128f,
        -2f / 128f, -52f / 128f, 160f / 128f,
    )

    /** SM-M556B SENSOR_FORWARD_MATRIX2 (Std-A), rational/128 from the camera dump. */
    val M55_FORWARD_STD_A = floatArrayOf(
        92f / 128f, 54f / 128f, -40f / 128f,
        -11f / 128f, 107f / 128f, 5f / 128f,
        -4f / 128f, -103f / 128f, 207f / 128f,
    )

    /** Safe numeric envelope for matrix entries; outside it the matrix is rejected. */
    private const val MIN_ENTRY = -4f
    private const val MAX_ENTRY = 8f

    /**
     * White-balance gains [red, greenEven, greenOdd, blue], clamped to a sane
     * envelope and with the green pair averaged to one shared green multiplier.
     * Non-finite inputs fall back to the neutral daylight defaults used by the
     * camera glue (1.6 / 1 / 1.6).
     */
    fun wbGains(red: Float, greenEven: Float, greenOdd: Float, blue: Float): FloatArray {
        fun finiteOr(v: Float, fallback: Float) = if (v.isFinite()) v else fallback
        val green = ((finiteOr(greenEven, 1f) + finiteOr(greenOdd, 1f)) * 0.5f).coerceIn(0.5f, 1.5f)
        return floatArrayOf(
            finiteOr(red, 1.6f).coerceIn(0.5f, 4.0f),
            green,
            green,
            finiteOr(blue, 1.6f).coerceIn(0.5f, 4.0f),
        )
    }

    /**
     * Compose the render matrix into linear sRGB. Preference order: valid
     * per-shot transform, then the illuminant-matched static forward matrix,
     * then null (caller renders without a colour matrix and says so).
     */
    fun matrix(
        perShotTransform: FloatArray?,
        forwardD65: FloatArray? = M55_FORWARD_D65,
        forwardStdA: FloatArray? = M55_FORWARD_STD_A,
        redGain: Float,
        blueGain: Float,
    ): FloatArray? {
        if (usable(perShotTransform)) return perShotTransform!!.copyOf()
        val forward = if (blueGain >= redGain) forwardD65 else forwardStdA
        if (!usable(forward)) return null
        return multiply(XYZ_D50_TO_LINEAR_SRGB, forward!!)
    }

    /** True when a 3x3 row-major matrix is finite, in range and not degenerate. */
    fun usable(matrix: FloatArray?): Boolean {
        if (matrix == null || matrix.size != 9) return false
        var peak = 0f
        for (v in matrix) {
            if (!v.isFinite() || v < MIN_ENTRY || v > MAX_ENTRY) return false
            peak = maxOf(peak, abs(v))
        }
        return peak > 0.05f
    }

    /** Row-major 3x3 product a x b. */
    fun multiply(a: FloatArray, b: FloatArray): FloatArray {
        require(a.size == 9 && b.size == 9)
        return FloatArray(9) { i ->
            val r = i / 3
            val c = i % 3
            a[r * 3] * b[c] + a[r * 3 + 1] * b[3 + c] + a[r * 3 + 2] * b[6 + c]
        }
    }
}
