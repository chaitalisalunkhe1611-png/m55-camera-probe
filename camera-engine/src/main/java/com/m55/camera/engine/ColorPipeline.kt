package com.m55.camera.engine

import kotlin.math.abs

/**
 * Calibrated RAW-to-linear-sRGB colour composition for the Night/AEB renderers.
 *
 * Per-shot [android.hardware.camera2.CaptureResult.COLOR_CORRECTION_GAINS] and
 * COLOR_CORRECTION_TRANSFORM are preferred (the HAL's own white balance and
 * colour correction into linear sRGB). Otherwise the static DNG forward
 * matrices are blended smoothly: ForwardMatrix1 (D65) for daylight-like gain
 * ratios and ForwardMatrix2 (Std-A) for tungsten-like ratios, interpolated in
 * mired space from the illuminant implied by the gains (Camera2
 * COLOR_CORRECTION_GAINS are multipliers, so a tungsten shot carries
 * low-red / high-blue gains). DNG forward matrices map white-balanced sensor
 * RGB to XYZ D50 (the DNG profile connection space), so they compose with the
 * standard ICC XYZ-D50 to linear sRGB matrix below. With neither available the
 * renderer stays in sensor RGB and logs the limitation instead of inventing a
 * matrix.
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

    /**
     * SM-M556B front-camera (id 1) SENSOR_FORWARD_MATRIX1 (D65), dump lines
     * 3355-3360. Pass 9: front captures were previously rendered through the
     * rear matrices above; the front values are distinct (docs §1).
     */
    val M55_FRONT_FORWARD_D65 = floatArrayOf(
        76f / 128f, 32f / 128f, 16f / 128f,
        27f / 128f, 109f / 128f, -8f / 128f,
        -4f / 128f, -75f / 128f, 185f / 128f,
    )

    /** SM-M556B front-camera (id 1) SENSOR_FORWARD_MATRIX2 (Std-A), dump lines 3361-3366. */
    val M55_FRONT_FORWARD_STD_A = floatArrayOf(
        73f / 128f, -6f / 128f, 56f / 128f,
        13f / 128f, 85f / 128f, 30f / 128f,
        -54f / 128f, -111f / 128f, 270f / 128f,
    )

    /** Safe numeric envelope for matrix entries; outside it the matrix is rejected. */
    private const val MIN_ENTRY = -4f
    private const val MAX_ENTRY = 8f

    /** DNG reference illuminants in mired (1e6/K): D65 = 6504 K, Std-A = 2856 K. */
    const val MIRED_D65 = 153.75f
    const val MIRED_STD_A = 350.14f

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
     * per-shot transform, then the smooth dual-illuminant blend of the static
     * forward matrices (mired-space interpolation, docs/research-pass-4.md
     * §1.2), then null (caller renders without a colour matrix and says so).
     */
    fun matrix(
        perShotTransform: FloatArray?,
        forwardD65: FloatArray? = M55_FORWARD_D65,
        forwardStdA: FloatArray? = M55_FORWARD_STD_A,
        redGain: Float,
        greenGain: Float = 1f,
        blueGain: Float,
    ): FloatArray? {
        if (usable(perShotTransform)) return perShotTransform!!.copyOf()
        val forward = blendForward(
            forwardD65, forwardStdA,
            illuminantT(redGain, greenGain, blueGain, forwardD65 ?: M55_FORWARD_D65),
        )
            ?: return null
        return multiply(XYZ_D50_TO_LINEAR_SRGB, forward)
    }

    /**
     * Convex blend of the two static forward matrices. t = 0 is D65 (matrix 1),
     * t = 1 is Std-A (matrix 2). A single valid matrix is returned unchanged.
     */
    fun blendForward(forwardD65: FloatArray?, forwardStdA: FloatArray?, t: Float): FloatArray? {
        val a = forwardD65?.takeIf { usable(it) }
        val b = forwardStdA?.takeIf { usable(it) }
        if (a == null && b == null) return null
        if (b == null) return a!!.copyOf()
        if (a == null) return b!!.copyOf()
        val w = if (t.isFinite()) t.coerceIn(0f, 1f) else 0f
        return FloatArray(9) { i -> a[i] + (b[i] - a[i]) * w }
    }

    /**
     * Interpolation weight in mired space: 0 = D65 daylight, 1 = Std-A
     * tungsten. The scene illuminant is estimated from the white-balance gains
     * (sensor illuminant is proportional to the reciprocal gains) through the
     * D65 forward matrix — a documented circularity approximation — then
     * McCamy (1992) for CCT. The zero point is calibrated to the camera-glue
     * daylight reference (wbGains 1.6 / 1 / 1.6): the estimator's own offset
     * for that triple is subtracted so the calibration white maps to exactly
     * t = 0 (the static chain must render it neutral — Pass-1 pin
     * d50WhiteReachesNeutralSrgbThroughTheStaticChain). The final clamp keeps
     * off-locus estimates from extrapolating past the calibrated illuminants.
     */
    fun illuminantT(redGain: Float, greenGain: Float, blueGain: Float, forwardD65: FloatArray = M55_FORWARD_D65): Float {
        val mired = estimateMired(redGain, greenGain, blueGain, forwardD65)
        val anchor = estimateMired(1.6f, 1f, 1.6f, forwardD65)
        val span = MIRED_STD_A - anchor
        return ((mired - anchor) / span).coerceIn(0f, 1f)
    }

    /** McCamy (1992) CCT through the gain-implied illuminant chromaticity; mired = 1e6/K. */
    fun estimateMired(redGain: Float, greenGain: Float, blueGain: Float, forwardD65: FloatArray = M55_FORWARD_D65): Float {
        val r = if (redGain.isFinite() && redGain > 0.01f) redGain else 1f
        val g = if (greenGain.isFinite() && greenGain > 0.01f) greenGain else 1f
        val b = if (blueGain.isFinite() && blueGain > 0.01f) blueGain else 1f
        val ir = 1f / r
        val ig = 1f / g
        val ib = 1f / b
        val f = if (usable(forwardD65)) forwardD65 else M55_FORWARD_D65
        val x = f[0] * ir + f[1] * ig + f[2] * ib
        val y = f[3] * ir + f[4] * ig + f[5] * ib
        val z = f[6] * ir + f[7] * ig + f[8] * ib
        val s = x + y + z
        if (!s.isFinite() || s <= 1e-6f) return 0.5f * (MIRED_D65 + MIRED_STD_A)
        val xc = x / s
        val yc = y / s
        val denom = 0.1858f - yc
        if (!denom.isFinite() || kotlin.math.abs(denom) < 0.005f) return 0.5f * (MIRED_D65 + MIRED_STD_A)
        val n = (xc - 0.3320f) / denom
        val cct = 449f * n * n * n + 3525f * n * n + 6823.3f * n + 5520.33f
        if (!cct.isFinite() || cct <= 500f) return MIRED_STD_A
        return (1_000_000f / cct).coerceIn(MIRED_D65, MIRED_STD_A)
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
