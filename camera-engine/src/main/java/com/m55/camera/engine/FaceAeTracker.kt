package com.m55.camera.engine

import kotlin.math.roundToInt

/** Normalized view-space rectangle (0..1), left/top/right/bottom. */
data class NormalizedRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
)

/**
 * Pass-9 face tracking (docs/research-pass-9.md §4C): consumes
 * STATISTICS_FACES (SIMPLE mode: bounds + score in sensor active-array
 * coordinates), keeps one smoothed primary face, and exposes it as a
 * view-space overlay rect plus — only where the hardware advertises AE
 * regions — a sensor metering rect.
 *
 * On the SM-M556B `CONTROL_MAX_REGIONS_AE == 0` on both lenses (dump), so
 * [aeRegionSensor] always returns null there and the tracker drives only
 * the corner-frame overlay; the feed revives automatically on firmware
 * that advertises AE regions, still respecting the manual-tap suppress
 * window and manual-exposure lockout. Pure: timestamps are injected.
 */
class FaceAeTracker {

    data class SensorFace(val bounds: IntRect, val score: Int)

    private var primary: FloatArray? = null // [left, top, right, bottom], sensor px
    private var lastAcceptMs = NEVER
    private var lastSeenMs = 0L
    private var tapSuppressUntilMs = 0L

    fun reset() {
        primary = null
        lastAcceptMs = NEVER
        lastSeenMs = 0L
        tapSuppressUntilMs = 0L
    }

    /** A manual tap wins metering for [TAP_SUPPRESS_MS] (docs §6). */
    fun onManualTap(nowMs: Long) {
        tapSuppressUntilMs = nowMs + TAP_SUPPRESS_MS
    }

    fun onFaces(faces: List<SensorFace>, nowMs: Long) {
        if (faces.isEmpty()) {
            if (primary != null && nowMs - lastSeenMs > LOST_CLEAR_MS) primary = null
            return
        }
        lastSeenMs = nowMs
        val best = faces.maxByOrNull { it.bounds.area } ?: return
        if (primary != null && nowMs - lastAcceptMs < MIN_ACCEPT_INTERVAL_MS) return
        lastAcceptMs = nowMs
        val target = floatArrayOf(
            best.bounds.left.toFloat(), best.bounds.top.toFloat(),
            best.bounds.right.toFloat(), best.bounds.bottom.toFloat(),
        )
        val current = primary
        primary = if (current == null) {
            target
        } else {
            FloatArray(4) { i -> current[i] + (target[i] - current[i]) * EMA_WEIGHT }
        }
    }

    /** Smoothed primary face in normalized view coordinates, or null. */
    fun viewRect(visible: IntRect, sensorOrientation: Int, front: Boolean): NormalizedRect? {
        val p = primary ?: return null
        val sensor = IntRect(
            p[0].roundToInt(), p[1].roundToInt(), p[2].roundToInt(), p[3].roundToInt(),
        )
        return TouchMapping.sensorRectToView(sensor, visible, sensorOrientation, front)
    }

    /**
     * Sensor AE metering rect, gated exactly as docs §4C require: hardware
     * must advertise AE regions (`maxAeRegions > 0`), exposure must be
     * automatic, and no manual tap may be inside its suppress window.
     */
    fun aeRegionSensor(maxAeRegions: Int, manualExposure: Boolean, nowMs: Long, active: IntRect): IntRect? {
        if (maxAeRegions <= 0 || manualExposure || nowMs < tapSuppressUntilMs) return null
        val p = primary ?: return null
        val left = p[0].roundToInt().coerceIn(active.left, active.right - 1)
        val top = p[1].roundToInt().coerceIn(active.top, active.bottom - 1)
        val right = p[2].roundToInt().coerceIn(left + 1, active.right)
        val bottom = p[3].roundToInt().coerceIn(top + 1, active.bottom)
        return IntRect(left, top, right, bottom)
    }

    companion object {
        /** Minimum time between accepted primary-face updates (hysteresis). */
        const val MIN_ACCEPT_INTERVAL_MS = 400L

        /** Clear the primary face after this long without any detection. */
        const val LOST_CLEAR_MS = 1_000L

        /** Manual tap-to-focus suppresses the face feed for this long. */
        const val TAP_SUPPRESS_MS = 2_500L

        const val EMA_WEIGHT = 0.4f

        private const val NEVER = Long.MIN_VALUE / 4
    }
}
