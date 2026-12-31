package com.m55.camera.engine

/**
 * Pass-9 flash / screen-flash / ZSL policies and deferred-capture gates
 * (docs/research-pass-9.md §4C/§4D). Everything here is pure token/state
 * logic: the controller owns the single camera HandlerThread and is the
 * only mutator, so no synchronisation is needed anywhere in this file.
 */

enum class FlashMode { OFF, AUTO, ON }

enum class ScreenFlashMode { OFF, AUTO, ON }

internal object FlashPolicy {

    /** CameraMetadata.CONTROL_AE_MODE_ON. */
    const val AE_MODE_ON = 1

    /** CameraMetadata.CONTROL_AE_MODE_ON_AUTO_FLASH. */
    const val AE_MODE_ON_AUTO_FLASH = 2

    /** CameraMetadata.CONTROL_AE_MODE_ON_ALWAYS_FLASH. */
    const val AE_MODE_ON_ALWAYS_FLASH = 3

    /**
     * AE mode for a requested flash mode, or null when the request must not
     * be applied (no flash hardware, or the mode is not advertised by
     * CONTROL_AE_AVAILABLE_MODES). Callers gate the capture context
     * (single still, non-manual, non-video) before consulting this.
     *
     * Note: FLASH_STRENGTH_LEVEL is intentionally absent — the SM-M556B dump
     * advertises strength characteristics but no request key (docs §3 C1b).
     */
    fun aeModeOrNull(mode: FlashMode, hasFlash: Boolean, autoAvailable: Boolean, alwaysAvailable: Boolean): Int? {
        if (!hasFlash) return null
        return when (mode) {
            FlashMode.OFF -> null
            FlashMode.AUTO -> if (autoAvailable) AE_MODE_ON_AUTO_FLASH else null
            FlashMode.ON -> if (alwaysAvailable) AE_MODE_ON_ALWAYS_FLASH else null
        }
    }

    /** AUTO and ON both run the bounded precapture wait before the still. */
    fun needsPrecapture(mode: FlashMode): Boolean = mode != FlashMode.OFF
}

internal object StillRequestPolicy {

    /**
     * Zero-shutter-lag (CONTROL_ENABLE_ZSL, API 26+; the SM-M556B dump
     * advertises the key on both lenses) is enabled **only** for single
     * JPEG-output stills in PHOTO/PORTRAIT with no manual exposure and no
     * flash/screen-flash request. RAW output, manual exposure and every
     * burst/flagship path always get an explicit false when a still is
     * built (bursts never reach here per-frame — see StillCapture).
     */
    fun enableZsl(
        supported: Boolean,
        mode: CaptureMode,
        jpegOnlySingle: Boolean,
        manualExposure: Boolean,
        flashRequested: Boolean,
    ): Boolean =
        supported && jpegOnlySingle && !manualExposure && !flashRequested &&
            (mode == CaptureMode.PHOTO || mode == CaptureMode.PORTRAIT)

    /**
     * Front screen-flash decision. The front lens has no flash hardware
     * (dump FLASH_INFO_AVAILABLE=FALSE), so the display is the light:
     * AUTO fires only for dim live meter readings (ISO >= 800 or exposure
     * >= ~1/30 s). Single-still modes only, never manual exposure.
     */
    fun screenFlashRequested(
        mode: ScreenFlashMode,
        frontLens: Boolean,
        captureMode: CaptureMode,
        manualExposure: Boolean,
        iso: Int,
        exposureNs: Long,
    ): Boolean {
        if (!frontLens || manualExposure) return false
        if (captureMode != CaptureMode.PHOTO && captureMode != CaptureMode.PORTRAIT) return false
        return when (mode) {
            ScreenFlashMode.OFF -> false
            ScreenFlashMode.ON -> true
            ScreenFlashMode.AUTO -> iso >= AUTO_MIN_ISO || exposureNs >= AUTO_MIN_EXPOSURE_NS
        }
    }

    const val AUTO_MIN_ISO = 800

    /** ~1/30 s in nanoseconds. */
    const val AUTO_MIN_EXPOSURE_NS = 33_333_333L
}

/**
 * One-shot deferred-capture gate: the controller begins a gate, then
 * exactly one completion path (result, timeout, settle) may consume the
 * token and fire the still. Cancellation invalidates the token, so a late
 * result or timeout runnable can never fire a stale capture.
 */
class PrecaptureCoordinator {

    var awaitingToken: Int? = null
        private set

    val isAwaiting: Boolean get() = awaitingToken != null

    private var nextToken = TOKEN_BASE

    fun begin(): Int {
        val token = nextToken++
        awaitingToken = token
        return token
    }

    fun cancel() {
        awaitingToken = null
    }

    /** Consume [token] iff it is the awaiting one; true exactly once. */
    fun consume(token: Int): Boolean {
        if (awaitingToken != token) return false
        awaitingToken = null
        return true
    }

    companion object {
        /** Request tags for precapture frames start here (still tags are small indices). */
        const val TOKEN_BASE = 1_000_000

        /** Hard cap on the precapture wait; the still fires anyway (docs §4C). */
        const val TIMEOUT_MS = 1_500L
    }
}

/** Same one-shot gate for the front screen-flash settle delay (docs §4B). */
class ScreenFlashCoordinator {

    var awaitingToken: Int? = null
        private set

    val isAwaiting: Boolean get() = awaitingToken != null

    private var nextToken = TOKEN_BASE

    fun begin(): Int {
        val token = nextToken++
        awaitingToken = token
        return token
    }

    fun cancel() {
        awaitingToken = null
    }

    fun consume(token: Int): Boolean {
        if (awaitingToken != token) return false
        awaitingToken = null
        return true
    }

    companion object {
        const val TOKEN_BASE = 2_000_000

        /** Emissive settle before the still is submitted (~250–350 ms window). */
        const val SETTLE_MS = 300L
    }
}

/**
 * One-shot decision for the deferred-capture gates in
 * `CameraController.takeStill`. A gate completion (precapture result /
 * timeout, screen-flash settle) re-enters `takeStill` with
 * [skipGates] = true: the underlying *requested* conditions (flash mode,
 * screen-flash policy, metering) are unchanged at that point, so without
 * the skip latch the branch would re-arm the gate and loop forever
 * without ever capturing (front screen-flash regression, pass-9 fix).
 */
internal object DeferredGatePolicy {

    fun shouldRunPrecapture(
        skipGates: Boolean,
        awaiting: Boolean,
        manualExposure: Boolean,
        mainLens: Boolean,
        flashMode: FlashMode,
        precaptureAvailable: Boolean,
        aeModeAvailable: Boolean,
    ): Boolean =
        !skipGates && !awaiting && !manualExposure && mainLens &&
            FlashPolicy.needsPrecapture(flashMode) && precaptureAvailable && aeModeAvailable

    fun shouldRunScreenFlash(
        skipGates: Boolean,
        awaiting: Boolean,
        manualExposure: Boolean,
        frontLens: Boolean,
        requested: Boolean,
    ): Boolean =
        !skipGates && !awaiting && !manualExposure && frontLens && requested
}
