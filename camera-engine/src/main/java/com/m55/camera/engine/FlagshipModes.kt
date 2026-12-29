package com.m55.camera.engine

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max

/**
 * Pure pass-8 policies and state machines (docs/research-pass-8.md §5).
 * Everything here is deterministic over primitives so the camera glue in
 * [CameraController] stays a thin adapter and the fake-HAL host tests can
 * drive the exact shipped logic.
 */

/** Pass 8A run policy: presets are total run durations (§2.2 of the design). */
object LongExposurePolicy {
    val PRESETS: List<Int> = listOf(4, 8, 15, 30)
    const val MAX_FRAMES = 64
    const val MAX_RUN_NS: Long = 30_000_000_000L

    /** Silk: ≈8 frames per preset at the clamp. Trails: at least the
     *  last metered/manual exposure (longest unclipped we can justify). */
    fun frameExposureNs(
        presetSeconds: Int,
        trails: Boolean,
        baseExposureNs: Long,
        expMinNs: Long,
        expMaxNs: Long,
    ): Long {
        val presetNs = presetSeconds.coerceIn(1, 30) * 1_000_000_000L
        val eighth = presetNs / 8
        val desired = if (trails) maxOf(baseExposureNs, eighth) else eighth
        return desired.coerceIn(expMinNs, expMaxNs)
    }

    fun trailsIso(preferredIso: Int?, isoMin: Int, isoMax: Int): Int =
        (preferredIso ?: isoMin).coerceIn(isoMin, isoMax)

    fun frameDurationNs(exposureNs: Long, rawMinFrameDurationNs: Long): Long =
        max(exposureNs, rawMinFrameDurationNs)

    /** Inter-frame dead time: ts[i+1] - ts[i] - exposure[i]. */
    fun gapNs(prevTimestampNs: Long, timestampNs: Long, prevExposureNs: Long): Long =
        timestampNs - prevTimestampNs - prevExposureNs

    fun shouldFinish(frames: Int, elapsedNs: Long, presetSeconds: Int): Boolean {
        val presetNs = presetSeconds.coerceIn(1, 30) * 1_000_000_000L
        return frames >= MAX_FRAMES || elapsedNs >= presetNs || elapsedNs >= MAX_RUN_NS
    }

    /** Bright scenes with sub-frame-duration exposures pace by the HAL
     *  frame tick instead of the exposure, so trails look stepped. */
    fun steppedWarning(exposureNs: Long, rawMinFrameDurationNs: Long): Boolean =
        rawMinFrameDurationNs > 0L && exposureNs < rawMinFrameDurationNs
}

/** Gyroscope movement gate: sustained angular rate above threshold. */
class GyroMovementGate(
    private val thresholdRadPerSec: Float = 0.35f,
    private val sustainMs: Long = 300L,
) {
    private var sinceMs: Long = -1L
    var moved: Boolean = false
        private set

    fun onRate(rateRadPerSec: Float, nowMs: Long): Boolean {
        if (moved) return true
        if (!rateRadPerSec.isFinite() || rateRadPerSec <= thresholdRadPerSec) {
            sinceMs = -1L
            return false
        }
        if (sinceMs < 0L) sinceMs = nowMs
        if (nowMs - sinceMs >= sustainMs) {
            moved = true
            return true
        }
        return false
    }

    fun reset() {
        sinceMs = -1L
        moved = false
    }
}

/** Pass 8B spacing / tolerance / depth-of-field suggestion. */
object FocusBracketPolicy {
    /** Even dioptre steps far -> near (0 = far/infinity, larger = closer). */
    fun steps(nearDioptres: Float, farDioptres: Float, count: Int): List<Float> {
        val n = count.coerceIn(3, 10)
        if (n == 1) return listOf(farDioptres)
        return List(n) { i -> farDioptres + (nearDioptres - farDioptres) * i / (n - 1) }
    }

    fun stepSize(nearDioptres: Float, farDioptres: Float, count: Int): Float {
        val n = count.coerceIn(3, 10)
        return if (n <= 1) 0f else abs(nearDioptres - farDioptres) / (n - 1)
    }

    /** tol = max(2% of full range, 25% of one step), dioptres. */
    fun tolerance(rangeDioptres: Float, stepDioptres: Float): Float =
        max(0.02f * abs(rangeDioptres), 0.25f * abs(stepDioptres))

    /**
     * DoF-matched step in dioptres: 2·N·c / f² (f, c in metres). Null when
     * any input is missing (UNKNOWN geometry never produces a suggestion).
     */
    fun suggestedStepDioptres(focalLengthMm: Float, apertureN: Float, pixelPitchM: Float): Float? {
        if (focalLengthMm <= 0f || apertureN <= 0f || pixelPitchM <= 0f) return null
        val f = focalLengthMm / 1000f
        val step = 2f * apertureN * pixelPitchM / (f * f)
        return step.takeIf { it.isFinite() && it > 0f }
    }

    fun framesNeeded(rangeDioptres: Float, stepDioptres: Float): Int {
        if (stepDioptres <= 0f || !stepDioptres.isFinite()) return Int.MAX_VALUE
        return ceil(abs(rangeDioptres) / stepDioptres).toInt()
    }

    /** Metres are shown only for calibrated lenses; 0 dioptres = infinity. */
    fun dioptresToMetres(dioptres: Float): Float? =
        if (dioptres > 0f && dioptres.isFinite()) 1f / dioptres else null
}

sealed interface BracketAction {
    data class SetFocus(val seq: Int, val distance: Float) : BracketAction
    data class CaptureStill(val step: Int) : BracketAction
    data class Done(val capturedSteps: List<Int>) : BracketAction
    data class Abort(val reason: String, val capturedSteps: List<Int>) : BracketAction
}

data class BracketStepLog(
    val step: Int,
    val targetDioptres: Float,
    val framesToSettle: Int = 0,
    val settleMs: Long = 0L,
    val retried: Boolean = false,
    val captured: Boolean = false,
    val droppedWrongDistance: Boolean = false,
)

/**
 * Pass 8B settle machine. The controller owns Camera2; this class owns
 * every decision. Results from before the current step's request
 * (stale seq) never count. Timeout: retry once, then abort keeping the
 * frames captured so far.
 */
class FocusBracketMachine(
    val steps: List<Float>,
    private val tolerance: Float,
    private val hasLensState: Boolean,
    private val stationaryValue: Int = LENS_STATE_STATIONARY,
    private val settleTimeoutMs: Long = SETTLE_TIMEOUT_MS,
) {
    enum class Phase { NOT_STARTED, WAITING, CAPTURING, DONE, ABORTED }

    var phase: Phase = Phase.NOT_STARTED
        private set
    var stepIndex: Int = 0
        private set
    val capturedSteps: List<Int> get() = captured.toList()
    val logs: List<BracketStepLog> get() = logList.toList()

    private val captured = mutableListOf<Int>()
    private val logList = mutableListOf<BracketStepLog>()
    private var seq = 0
    private var stableCount = 0
    private var lastDistance: Float? = null
    private var framesSeen = 0
    private var stepStartMs = 0L
    private var deadlineMs = Long.MAX_VALUE
    private var retried = false
    private var recaptured = false

    fun start(nowMs: Long): BracketAction {
        if (steps.isEmpty()) {
            phase = Phase.ABORTED
            return BracketAction.Abort("No focus steps", capturedSteps)
        }
        phase = Phase.WAITING
        seq = 1
        beginStep(nowMs)
        return BracketAction.SetFocus(seq, steps[0])
    }

    private fun beginStep(nowMs: Long) {
        stableCount = 0
        lastDistance = null
        framesSeen = 0
        stepStartMs = nowMs
        deadlineMs = nowMs + settleTimeoutMs
        retried = false
        recaptured = false
    }

    fun onResult(requestSeq: Int, distance: Float?, lensState: Int?, nowMs: Long): BracketAction? {
        if (phase != Phase.WAITING || requestSeq != seq) return null
        framesSeen++
        val target = steps[stepIndex]
        val settled = if (hasLensState) {
            if (lensState == stationaryValue && distance != null &&
                abs(distance - target) <= tolerance
            ) {
                stableCount++
                stableCount >= 2
            } else {
                stableCount = 0
                false
            }
        } else {
            val prev = lastDistance
            val stable = distance != null && abs(distance - target) <= tolerance &&
                (prev == null || abs(distance - prev) <= tolerance / 2f)
            stableCount = if (stable) stableCount + 1 else 0
            stableCount >= 3
        }
        distance?.let { lastDistance = it }
        if (!settled) return null
        phase = Phase.CAPTURING
        logList += BracketStepLog(stepIndex, target, framesSeen, nowMs - stepStartMs, retried)
        return BracketAction.CaptureStill(stepIndex)
    }

    fun onTick(nowMs: Long): BracketAction? {
        if (phase != Phase.WAITING || nowMs < deadlineMs) return null
        if (!retried) {
            retried = true
            seq++
            stableCount = 0
            lastDistance = null
            framesSeen = 0
            stepStartMs = nowMs
            deadlineMs = nowMs + settleTimeoutMs
            return BracketAction.SetFocus(seq, steps[stepIndex])
        }
        phase = Phase.ABORTED
        return BracketAction.Abort("Lens did not settle at step ${stepIndex + 1}", capturedSteps)
    }

    /** Verify the still's own reported distance; recapture once on mismatch. */
    fun onStillResult(reportedDistance: Float?, nowMs: Long): BracketAction {
        val target = steps[stepIndex]
        val matches = reportedDistance != null && abs(reportedDistance - target) <= tolerance
        if (!matches && !recaptured) {
            recaptured = true
            return BracketAction.CaptureStill(stepIndex)
        }
        if (matches) {
            captured += stepIndex
            replaceLastLog(captured = true, dropped = false)
        } else {
            replaceLastLog(captured = false, dropped = true)
        }
        val next = stepIndex + 1
        if (next >= steps.size) {
            phase = Phase.DONE
            return BracketAction.Done(capturedSteps)
        }
        stepIndex = next
        seq++
        phase = Phase.WAITING
        beginStep(nowMs)
        return BracketAction.SetFocus(seq, steps[stepIndex])
    }

    fun onCancel(): BracketAction {
        phase = Phase.ABORTED
        return BracketAction.Abort("Cancelled", capturedSteps)
    }

    fun onCameraLost(): BracketAction {
        phase = Phase.ABORTED
        return BracketAction.Abort("Camera disconnected", capturedSteps)
    }

    private fun replaceLastLog(captured: Boolean, dropped: Boolean) {
        val idx = logList.indexOfLast { it.step == stepIndex }
        if (idx >= 0) logList[idx] = logList[idx].copy(captured = captured, droppedWrongDistance = dropped)
    }

    companion object {
        const val SETTLE_TIMEOUT_MS = 1500L

        /** CameraMetadata.LENS_STATE_STATIONARY. */
        const val LENS_STATE_STATIONARY = 2

        /** CameraMetadata.LENS_STATE_IDLE / MOVING (for host fakes). */
        const val LENS_STATE_IDLE = 0
        const val LENS_STATE_MOVING = 1
    }
}

/** Pass 8D retention policy: 7-day expiry + 500 MB cap, oldest first. */
data class SharpestSummary(val id: String, val createdMs: Long, val bytes: Long)

object SharpestPolicy {
    const val MAX_BYTES: Long = 500L * 1024 * 1024
    const val MAX_AGE_MS: Long = 7L * 24 * 60 * 60 * 1000

    fun jobsToEvict(summaries: List<SharpestSummary>, nowMs: Long): List<String> {
        val expired = summaries.filter { nowMs - it.createdMs > MAX_AGE_MS }.map { it.id }
        val survivors = summaries.filter { it.id !in expired }.sortedBy { it.createdMs }
        var total = survivors.sumOf { it.bytes }
        val evict = expired.toMutableList()
        for (job in survivors) {
            if (total <= MAX_BYTES) break
            evict += job.id
            total -= job.bytes
        }
        return evict
    }
}
