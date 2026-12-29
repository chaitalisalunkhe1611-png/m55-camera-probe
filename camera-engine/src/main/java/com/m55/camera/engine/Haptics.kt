package com.m55.camera.engine

/**
 * One haptic surface for the whole app (pass 7 §3B). The Android implementation
 * lives in the app module (`AndroidHapticEngine`); tests use a fake. All
 * *decisions* (which shutter tier, when a detent fired, level hysteresis) are
 * the pure types below so they are host-unit-tested without a device.
 */
interface HapticEngine {
    /** Dial detent tick. [dense] selects SEGMENT_FREQUENT_TICK over SEGMENT_TICK. */
    fun detent(dense: Boolean)

    /** One CONFIRM pulse for the level snap. */
    fun levelSnap()

    /** Fire the shutter click; returns the estimated effect duration in ms. */
    fun shutterClick(): Int

    /** Fire the shutter click and suspend until it should be finished. */
    suspend fun shutterClickAndAwait()
}

enum class ShutterTier { ENVELOPE, COMPOSITION, PREDEFINED, NONE }

/**
 * Shutter-click fallback order (pass 7 §3B):
 * 1) API 36+ envelope builder when the vibrator supports envelope effects,
 * 2) a Composition with PRIMITIVE_CLICK when primitives are supported,
 * 3) createPredefined(EFFECT_CLICK).
 * `VibrationEffect.Builder` and `WaveformEnvelopeBuilder` are forbidden by
 * the pass brief and never selected here.
 */
object ShutterTierChooser {
    fun choose(sdkInt: Int, envelopeSupported: Boolean, primitivesSupported: Boolean): ShutterTier =
        when {
            sdkInt >= 36 && envelopeSupported -> ShutterTier.ENVELOPE
            primitivesSupported -> ShutterTier.COMPOSITION
            else -> ShutterTier.PREDEFINED
        }
}

/**
 * Fires once per detent *crossed*, never per pointer event. The active detent
 * is the nearest detent fraction, so crossing a midpoint between neighbouring
 * detents is exactly one fire. Fast flings are rate-limited: a crossing
 * inside [minIntervalMs] of the last fire is counted but not fired (the new
 * index is still remembered, so the missed tick is not replayed late).
 */
class DetentTracker(
    detents: List<Float>,
    private val minIntervalMs: Long = 24L,
) {
    private val stops: List<Float> = detents.filter { it.isFinite() }.sorted().distinct()
    private var lastIndex = -1
    private var lastFireMs = Long.MIN_VALUE / 2
    var crossings: Int = 0
        private set
    var fires: Int = 0
        private set

    val isEmpty: Boolean get() = stops.isEmpty()

    private fun nearestIndex(fraction: Float): Int {
        if (stops.isEmpty()) return -1
        val f = fraction.coerceIn(0f, 1f)
        var best = 0
        var bestDist = Float.MAX_VALUE
        for (i in stops.indices) {
            val d = kotlin.math.abs(stops[i] - f)
            if (d < bestDist) { bestDist = d; best = i }
        }
        return best
    }

    /** Returns true when a detent tick should fire now. */
    fun onPosition(fraction: Float, nowMs: Long): Boolean {
        if (stops.isEmpty() || !fraction.isFinite()) return false
        val index = nearestIndex(fraction)
        if (lastIndex == -1) {
            lastIndex = index // dial resting position: no fire until a crossing
            return false
        }
        if (index == lastIndex) return false
        crossings += kotlin.math.abs(index - lastIndex)
        lastIndex = index
        if (nowMs - lastFireMs < minIntervalMs) return false
        lastFireMs = nowMs
        fires++
        return true
    }

    fun reset() {
        lastIndex = -1
        lastFireMs = Long.MIN_VALUE / 2
        crossings = 0
        fires = 0
    }
}

/**
 * Level snap hysteresis (pass 7 §3B): fire one CONFIRM pulse on entering
 * ±0.5°. Re-arm only after the magnitude has exceeded 1.5° **and** at least
 * 800 ms have passed since the last fire. Starts latched so a phone that is
 * materialized already level does not pulse on the first sensor sample.
 */
class LevelSnapGate(
    private val enterDeg: Float = 0.5f,
    private val exitDeg: Float = 1.5f,
    private val rearmMs: Long = 800L,
) {
    private var latched = true
    private var lastFireMs = -10_000_000L
    var fires: Int = 0
        private set

    /** Returns true exactly on the sample that should fire. */
    fun onRoll(degrees: Float, nowMs: Long): Boolean {
        if (!degrees.isFinite()) return false
        val mag = kotlin.math.abs(degrees)
        if (latched) {
            if (mag > exitDeg && nowMs - lastFireMs >= rearmMs) latched = false
            return false
        }
        if (mag <= enterDeg) {
            latched = true
            lastFireMs = nowMs
            fires++
            return true
        }
        return false
    }
}

/** Test fake: records every call so ordering/suppression are assertable. */
class FakeHapticEngine : HapticEngine {
    var detents = 0
    var denseDetents = 0
    var snaps = 0
    var clicks = 0
    var tierForClick: ShutterTier = ShutterTier.PREDEFINED
    val events = mutableListOf<String>()

    override fun detent(dense: Boolean) {
        detents++
        if (dense) denseDetents++
        events.add(if (dense) "detent-dense" else "detent")
    }

    override fun levelSnap() {
        snaps++
        events.add("snap")
    }

    override fun shutterClick(): Int {
        clicks++
        events.add("click:$tierForClick")
        return 40
    }

    override suspend fun shutterClickAndAwait() {
        shutterClick()
        events.add("click-awaited")
    }
}
