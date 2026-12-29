package com.m55.camera.engine

/**
 * Focus loupe state (pass 7 §3E, rear lens only). While the MF dial moves the
 * preview punches in via `SCALER_CROP_REGION` (never together with
 * `CONTROL_ZOOM_RATIO` — see `CameraRequests.apply`). The exact previous
 * crop is restored 800 ms after the last movement, on mode/lens change, on
 * pause, and **always before any still capture** ([restore] is invoked
 * synchronously by the capture path; [dueForRestore] only drives the timer).
 *
 * Centres are fractions of the *active array* in sensor coordinates.
 */
data class FocusLoupeState(
    val active: Boolean = false,
    val centreX: Float = 0.5f,
    val centreY: Float = 0.5f,
)

object FocusLoupe {
    const val RESTORE_DELAY_MS = 800L

    /** Target ratio = active array width / preview width, clamped to the supported zoom range. */
    fun targetRatio(activeWidth: Int, previewWidth: Int, zoomMax: Float): Float {
        if (activeWidth <= 0 || previewWidth <= 0) return 1f
        val max = if (zoomMax.isFinite() && zoomMax > 1f) zoomMax else 1f
        return (activeWidth.toFloat() / previewWidth).coerceIn(1f, max)
    }

    /** Sensor crop rect for [ratio] around centre fractions, clamped inside [active]. */
    fun cropRect(active: IntRect, centreX: Float, centreY: Float, ratio: Float): IntRect {
        val r = ratio.coerceAtLeast(1f)
        val w = (active.width / r).roundHalfUp().coerceIn(1, active.width)
        val h = (active.height / r).roundHalfUp().coerceIn(1, active.height)
        val cx = active.left + (centreX.coerceIn(0f, 1f) * active.width)
        val cy = active.top + (centreY.coerceIn(0f, 1f) * active.height)
        var left = (cx - w / 2f).roundHalfUp()
        var top = (cy - h / 2f).roundHalfUp()
        left = left.coerceIn(active.left, active.right - w)
        top = top.coerceIn(active.top, active.bottom - h)
        return IntRect(left, top, left + w, top + h)
    }

    private fun Float.roundHalfUp(): Int = kotlin.math.floor(this + 0.5f).toInt()
}

/**
 * Pure loupe state machine so the restore rules are host-testable without a
 * camera. The controller mirrors this into engine state and schedules the
 * 800 ms restore with its handler; [dueForRestore] is the timer predicate.
 */
class FocusLoupeController(
    private val activeWidth: Int,
    private val previewWidth: Int,
    private val zoomMax: Float,
) {
    var state: FocusLoupeState = FocusLoupeState()
        private set
    private var lastMovementMs = Long.MIN_VALUE / 2

    val ratio: Float get() = FocusLoupe.targetRatio(activeWidth, previewWidth, zoomMax)

    /** MF dial moved: punch in (or keep punched in) and restart the restore timer. */
    fun onFocusMoved(nowMs: Long) {
        state = state.copy(active = true)
        lastMovementMs = nowMs
    }

    /** Drag pan in sensor-fraction space; also restarts the restore timer. */
    fun onPan(deltaX: Float, deltaY: Float, nowMs: Long) {
        if (!state.active) return
        state = state.copy(
            centreX = (state.centreX + deltaX).coerceIn(0f, 1f),
            centreY = (state.centreY + deltaY).coerceIn(0f, 1f),
        )
        lastMovementMs = nowMs
    }

    fun dueForRestore(nowMs: Long): Boolean =
        state.active && nowMs - lastMovementMs >= FocusLoupe.RESTORE_DELAY_MS

    /** Restore is unconditional and immediate (pause / mode change / pre-capture). */
    fun restore(): FocusLoupeState {
        state = FocusLoupeState()
        lastMovementMs = Long.MIN_VALUE / 2
        return state
    }

    fun cropRect(active: IntRect): IntRect? =
        if (state.active) FocusLoupe.cropRect(active, state.centreX, state.centreY, ratio) else null
}
