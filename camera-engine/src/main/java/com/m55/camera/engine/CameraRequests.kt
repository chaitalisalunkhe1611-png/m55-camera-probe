package com.m55.camera.engine

import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata as Meta
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.TonemapCurve
import android.util.Range
import android.util.Size
import kotlin.math.roundToInt

internal fun imageOrientation(sensor: Int, physical: Int, front: Boolean): Int {
    val snapped = ((physical + 45) / 90 * 90) % 360
    return (sensor + (if (front) -snapped else snapped) + 360) % 360
}

internal fun ManualControlsState.limited(caps: LensCapabilities, mode: CaptureMode, quality: VideoQuality?): ManualControlsState {
    if (!mode.hasManualControls) return ManualControlsState()
    val maxNs = if (mode.isVideo && quality != null) quality.frameNs else caps.exposureTimeRangeNs.upper
    return copy(
        iso = iso?.let { caps.isoRange.clamp(it) },
        exposureTimeNs = exposureTimeNs?.let { caps.exposureTimeRangeNs.clamp(it).coerceAtMost(maxNs) },
        focusDistance = focusDistance?.takeIf { it.isFinite() && caps.hasAutoFocus }?.coerceIn(0f, caps.minFocusDistance),
        evIndex = caps.evRange.clamp(evIndex),
        wbKelvin = wbKelvin.coerceIn(2500, 8500),
    )
}

internal data class Exposure(val iso: Int, val ns: Long)

/** Request state is local to one device. Never reuse a previous lens's meter readings or regions. */
internal class CameraRequests(val caps: LensCapabilities, val chars: CameraCharacteristics) {
    private var meteredIso = 200
    private var meteredNs = 16_666_666L
    private var meteredFocus = 0f
    private var lockedFocus: Float? = null
    private var autoTransform: ColorSpaceTransform? = null
    private var region: MeteringRectangle? = null

    fun clearRegion() { region = null }
    fun lockFocus(lock: Boolean) { lockedFocus = if (lock) meteredFocus else null }

    /**
     * Pass-7 generalized tap mapping: [visible] is the sensor field the preview
     * actually shows (zoom crop or loupe crop, computed by the controller via
     * [TouchMapping]). Reproduces the shipped rear-90° mapping exactly; region
     * application stays gated on maxRegions in [apply] (rear AF only here).
     */
    fun meterAt(x: Float, y: Float, visible: IntRect) {
        val rect = TouchMapping.mapToVisible(
            x, y, caps.sensorOrientation, caps.lens == CameraLens.FRONT, visible,
        )
        region = MeteringRectangle(
            Rect(rect.left, rect.top, rect.right, rect.bottom),
            MeteringRectangle.METERING_WEIGHT_MAX - 1,
        )
    }

    fun observe(result: TotalCaptureResult, push: Boolean): LiveTelemetry? {
        val iso = result[CaptureResult.SENSOR_SENSITIVITY]
        val exp = result[CaptureResult.SENSOR_EXPOSURE_TIME]
        val manual = result.request[CaptureRequest.CONTROL_AE_MODE] == Meta.CONTROL_AE_MODE_OFF
        if (!manual) {
            if (iso != null) meteredIso = caps.isoRange.clamp(iso)
            if (exp != null) meteredNs = caps.exposureTimeRangeNs.clamp(exp)
        }
        result[CaptureResult.LENS_FOCUS_DISTANCE]?.takeIf { it.isFinite() }?.let {
            meteredFocus = it.coerceIn(0f, caps.minFocusDistance)
        }
        if (result.request[CaptureRequest.CONTROL_AWB_MODE] != Meta.CONTROL_AWB_MODE_OFF) {
            result[CaptureResult.COLOR_CORRECTION_TRANSFORM]?.let { autoTransform = it }
        }
        if (!push) return null
        val af = when {
            !caps.hasAutoFocus -> "FIX"
            result.request[CaptureRequest.CONTROL_AF_MODE] == Meta.CONTROL_AF_MODE_OFF -> "MF"
            else -> when (result[CaptureResult.CONTROL_AF_STATE]) {
                Meta.CONTROL_AF_STATE_FOCUSED_LOCKED, Meta.CONTROL_AF_STATE_PASSIVE_FOCUSED -> "AF OK"
                Meta.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED -> "AF MISS"
                Meta.CONTROL_AF_STATE_ACTIVE_SCAN, Meta.CONTROL_AF_STATE_PASSIVE_SCAN -> "AF…"
                else -> "AF"
            }
        }
        val ae = if (manual) "M" else when (result[CaptureResult.CONTROL_AE_STATE]) {
            Meta.CONTROL_AE_STATE_CONVERGED -> "AE OK"
            Meta.CONTROL_AE_STATE_LOCKED -> "AE LOCK"
            Meta.CONTROL_AE_STATE_SEARCHING -> "AE…"
            else -> "AE"
        }
        return LiveTelemetry(iso ?: meteredIso, exp ?: meteredNs, meteredFocus, af, ae)
    }

    fun base(controls: ManualControlsState) = Exposure(
        caps.isoRange.clamp(controls.iso ?: meteredIso),
        caps.exposureTimeRangeNs.clamp(controls.exposureTimeNs ?: meteredNs),
    )

    fun apply(
        b: CaptureRequest.Builder,
        state: CameraEngineState,
        controls: ManualControlsState,
        still: Boolean = false,
        burst: Exposure? = null,
        trigger: Int? = null,
        precapture: Boolean = false,
        faceAeRegion: MeteringRectangle? = null,
    ) {
        val video = state.captureMode.isVideo
        val quality = if (video) state.video.format?.quality else null
        if (quality != null) {
            val fps = Range(quality.fps, quality.fps)
            check(chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.contains(fps) == true)
            b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps)
            if (state.captureMode == CaptureMode.PRO_VIDEO && state.video.flat && caps.supportsFlat) {
                val curve = flatSdrCurve()
                b.set(CaptureRequest.TONEMAP_MODE, Meta.TONEMAP_MODE_CONTRAST_CURVE)
                b.set(CaptureRequest.TONEMAP_CURVE, TonemapCurve(curve, curve, curve))
            }
            if (caps.supportsEis) {
                b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, if (state.video.eis)
                    caps.stabilizationMode else Meta.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
            }
            if (caps.hasTorch) {
                b.set(CaptureRequest.FLASH_MODE, if (state.video.torch) Meta.FLASH_MODE_TORCH else Meta.FLASH_MODE_OFF)
            }
        }
        // Pass 7 focus loupe: SCALER_CROP_REGION while active, never both with
        // CONTROL_ZOOM_RATIO (the two crop mechanisms must not combine).
        val loupe = state.focusLoupe
        if (loupe.active && caps.lens == CameraLens.MAIN) {
            val ratio = FocusLoupe.targetRatio(caps.activeArray.width, state.previewSize.width, caps.zoomMax)
            val crop = FocusLoupe.cropRect(caps.activeArray, loupe.centreX, loupe.centreY, ratio)
            b.set(CaptureRequest.SCALER_CROP_REGION, Rect(crop.left, crop.top, crop.right, crop.bottom))
        } else if (caps.zoomMax > 1f) {
            b.set(CaptureRequest.CONTROL_ZOOM_RATIO, if (state.canZoom) state.zoom else 1f)
        }
        val manual = controls.isManualExposure || burst != null
        if (manual) {
            val exposure = burst ?: base(controls)
            val ns = when {
                quality != null -> exposure.ns.coerceAtMost(quality.frameNs)
                !still -> exposure.ns.coerceAtMost(100_000_000L)
                else -> exposure.ns
            }
            b.set(CaptureRequest.CONTROL_AE_MODE, Meta.CONTROL_AE_MODE_OFF)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, exposure.iso)
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, ns)
            if (quality != null) b.set(CaptureRequest.SENSOR_FRAME_DURATION, quality.frameNs)
        } else {
            // Pass-9 rear flash (docs §4C): single stills (or the one-shot
            // precapture frame) in PHOTO/PORTRAIT map the flash pick onto
            // the AE mode; manual exposure, bursts and video never carry it.
            // The mapping itself is dump-gated in FlashPolicy (hardware +
            // advertised AE modes); OFF keeps the plain AE_ON behaviour.
            val flashAeMode = if ((still || precapture) && burst == null && !video &&
                (state.captureMode == CaptureMode.PHOTO || state.captureMode == CaptureMode.PORTRAIT)
            ) {
                FlashPolicy.aeModeOrNull(
                    state.flashMode, caps.hasFlashHardware,
                    caps.aeFlashAutoAvailable, caps.aeFlashAlwaysAvailable,
                )
            } else {
                null
            }
            b.set(CaptureRequest.CONTROL_AE_MODE, flashAeMode ?: Meta.CONTROL_AE_MODE_ON)
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, controls.evIndex)
            b.set(CaptureRequest.CONTROL_AE_LOCK, controls.aeAfLocked)
            region?.takeIf { caps.maxAeRegions > 0 }?.let { b.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(it)) }
            // Face-AE feed (docs §4C): only when no manual tap region is
            // active. Inert on SM-M556B (maxAeRegions == 0 on both lenses).
            if (region == null && faceAeRegion != null && caps.maxAeRegions > 0 && !manual) {
                b.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(faceAeRegion))
            }
        }

        val focus = controls.focusDistance ?: lockedFocus ?: meteredFocus.takeIf { burst != null }
        if (focus != null || !caps.hasAutoFocus) {
            b.set(CaptureRequest.CONTROL_AF_MODE, Meta.CONTROL_AF_MODE_OFF)
            if (caps.hasAutoFocus) b.set(CaptureRequest.LENS_FOCUS_DISTANCE, focus)
        } else {
            b.set(CaptureRequest.CONTROL_AF_MODE, if (video) Meta.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                else Meta.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            region?.takeIf { caps.maxAfRegions > 0 }?.let { b.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(it)) }
            if (trigger != null) b.set(CaptureRequest.CONTROL_AF_TRIGGER, trigger)
        }
        val wb = when (controls.wbMode) {
            WhiteBalanceMode.AUTO -> Meta.CONTROL_AWB_MODE_AUTO
            WhiteBalanceMode.DAYLIGHT -> Meta.CONTROL_AWB_MODE_DAYLIGHT
            WhiteBalanceMode.CLOUDY -> Meta.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT
            WhiteBalanceMode.TUNGSTEN -> Meta.CONTROL_AWB_MODE_INCANDESCENT
            WhiteBalanceMode.FLUORESCENT -> Meta.CONTROL_AWB_MODE_FLUORESCENT
            WhiteBalanceMode.MANUAL -> Meta.CONTROL_AWB_MODE_OFF
        }
        b.set(CaptureRequest.CONTROL_AWB_MODE, wb)
        if (wb == Meta.CONTROL_AWB_MODE_OFF) {
            b.set(CaptureRequest.COLOR_CORRECTION_MODE, Meta.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
            b.set(CaptureRequest.COLOR_CORRECTION_GAINS, ColorTemperature.kelvinToRggbGains(controls.wbKelvin))
            // Reuse the lens's last AWB colour matrix, not a matrix from the other sensor.
            val matrix = autoTransform ?: ColorSpaceTransform(IntArray(18) { i ->
                if (i % 2 == 1 || i % 8 == 0) 1 else 0
            })
            b.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, matrix)
        } else if (burst != null) {
            b.set(CaptureRequest.CONTROL_AWB_LOCK, true)
        }
        // Night/AEB renders use the per-frame lens shading map when the HAL
        // can deliver one; other modes stay on the sensor's baked-in shading.
        if (still && caps.supportsLensShadingMap &&
            (state.captureMode == CaptureMode.NIGHT || state.captureMode == CaptureMode.AEB)
        ) {
            b.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, Meta.STATISTICS_LENS_SHADING_MAP_MODE_ON)
        }
        // Pass 9 face tracking (docs §4C): SIMPLE mode wherever advertised,
        // never in bursts (frame pacing) — preview, stills and video alike.
        if (burst == null && caps.faceDetectSimpleAvailable) {
            b.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, Meta.STATISTICS_FACE_DETECT_MODE_SIMPLE)
        }
        // Pass 5: lateral-aberration correction on single-frame ISP-JPEG
        // stills only (docs/research-pass-5.md §2.4). Bursts (burst != null:
        // Night/AEB frame pacing) and preview/video requests never carry the
        // key; RAW_SENSOR output is unaffected by the ISP aberration stage.
        if (still && burst == null) {
            caps.stillAberrationMode?.let { b.set(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, it) }
        }
    }
}
