package com.m55.camera.engine

import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.util.Range
import android.util.Size

/**
 * Verified hardware capabilities for Samsung Galaxy M55 5G (SM-M556B, Android 16).
 * Phase 0 proved only public IDs "0" (Main 12.5MP) and "1" (Front 12.5MP) open.
 */
object DeviceProfile {
    const val LOG_TAG = "M55Camera"
    const val MAIN_CAMERA_ID = "0"
    const val FRONT_CAMERA_ID = "1"

    val PREFERRED_PREVIEW_SIZE = Size(1440, 1080)

    const val DEFAULT_MIN_ISO = 100
    const val DEFAULT_MAX_ISO = 6400
    const val DEFAULT_MAIN_MIN_EXP_NS = 22_800L
    const val DEFAULT_MAIN_MAX_EXP_NS = 6_176_000_000L
    const val DEFAULT_FRONT_MIN_EXP_NS = 93_390L
    const val DEFAULT_FRONT_MAX_EXP_NS = 317_648_145L

    // Conservative handheld Night Mode ceiling (1/15s) to prevent hand-shake blur
    const val NIGHT_HANDHELD_MAX_EXP_NS = 66_666_666L

    // AEB +2 EV max handheld shutter before pushing ISO (1/4s)
    const val AEB_MAX_EXP_NS = 250_000_000L
}

/**
 * Per-lens SENSOR_FORWARD_MATRIX{1,2} as 9 row-major floats (XYZ D50), or
 * null when the characteristic is absent. ColorSpaceTransform.getElement
 * is (column, row); the renderers expect row-major, matching the per-shot
 * transform flattening in MediaStoreSaver.renderColorMatrix.
 */
internal fun readForwardMatrix(
    chars: CameraCharacteristics,
    key: CameraCharacteristics.Key<android.hardware.camera2.params.ColorSpaceTransform>,
): List<Float>? {
    val matrix = chars.get(key) ?: return null
    return List(9) { i -> matrix.getElement(i % 3, i / 3).toFloat() }
}

data class LensCapabilities(
    val cameraId: String,
    val lens: CameraLens,
    val lensFacing: Int,
    val sensorOrientation: Int,
    val previewSize: Size,
    val analysisSize: Size?,
    val videoPreviewSize: Size?,
    val videoAnalysisSize: Size?,
    val hasTorch: Boolean,
    val supportsEis: Boolean,
    val stabilizationMode: Int = CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF,
    val supportsFlat: Boolean = false,
    val zoomMax: Float,
    val jpegSize: Size,
    val rawSize: Size?,
    val isoRange: Range<Int>,
    val exposureTimeRangeNs: Range<Long>,
    val evRange: Range<Int>,
    val evStep: Float,
    val minFocusDistance: Float,
    val hasAutoFocus: Boolean,
    val maxAfRegions: Int,
    val maxAeRegions: Int,
    val blackLevel: Int,
    val whiteLevel: Int,
    /** STATISTICS_LENS_SHADING_MAP_MODE ON is available and can be requested. */
    val supportsLensShadingMap: Boolean = false,
    /**
     * Aberration mode to request on single-frame stills (CaptureMetadata
     * constants 2=HIGH_QUALITY / 1=FAST), or null to leave the HAL default.
     * Resolved once per lens; bursts and preview/video never set the key.
     */
    val stillAberrationMode: Int? = null,
    /** Active array in sensor coordinates (for touch mapping / focus loupe). */
    val activeArray: IntRect = IntRect(0, 0, 4096, 3072),
    /** CFA pattern string, e.g. "GBRG" — dump-verified for both public IDs (report lines 2466/3309). */
    val cfaPattern: String = "GBRG",
    // Pass 8: runtime gates read from characteristics (UNKNOWN = absent key).
    val focusDistanceCalibration: Int = 0,
    val supportsManualSensor: Boolean = false,
    val supportsRawCapability: Boolean = false,
    val lensFocusDistanceInRequests: Boolean = false,
    val lensFocusDistanceInResults: Boolean = false,
    val lensStateInResults: Boolean = false,
    val rawMinFrameDurationNs: Long = 0L,
    val focalLengthMm: Float = 0f,
    val aperture: Float = 0f,
    val sensorPhysicalWidthMm: Float = 0f,
    val sensorPhysicalHeightMm: Float = 0f,
    val blackLevels: List<Int> = listOf(64, 64, 64, 64),
    // Pass 9 runtime gates (docs/research-pass-9.md §1/§3): per-lens forward
    // matrices and flash/ZSL/face/ISP-mode availability, all read from the
    // live characteristics — absent key means unavailable, never assumed.
    val forwardMatrixD65: List<Float>? = null,
    val forwardMatrixStdA: List<Float>? = null,
    val hasFlashHardware: Boolean = false,
    val aeFlashAutoAvailable: Boolean = false,
    val aeFlashAlwaysAvailable: Boolean = false,
    val precaptureTriggerAvailable: Boolean = false,
    val enableZslAvailable: Boolean = false,
    val faceDetectSimpleAvailable: Boolean = false,
    val facesInResults: Boolean = false,
    val edgeHighQualityMode: Int? = null,
    val noiseHighQualityMode: Int? = null,
    val edgeKeyAvailable: Boolean = false,
    val noiseKeyAvailable: Boolean = false,
) {
    val pixelPitchM: Float
        get() = if (sensorPhysicalWidthMm > 0f && rawSize != null) {
            sensorPhysicalWidthMm / 1000f / rawSize.width
        } else 0f

    /** Pass 8A gate: RAW + manual sensor on this lens (runtime values). */
    val longExposureSupported: Boolean
        get() = rawSize != null && supportsRawCapability && supportsManualSensor

    /** Pass 8B gate: camera 0 only, with every required key present. */
    val focusBracketSupported: Boolean
        get() = lens == CameraLens.MAIN && supportsManualSensor &&
            lensFocusDistanceInRequests && lensFocusDistanceInResults && minFocusDistance > 0f
    companion object {
        fun fromCharacteristics(
            cameraId: String,
            lens: CameraLens,
            chars: CameraCharacteristics,
        ): LensCapabilities {
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val jpegSizes = map?.getOutputSizes(ImageFormat.JPEG).orEmpty()
            val rawSizes = map?.getOutputSizes(ImageFormat.RAW_SENSOR).orEmpty()
            val yuvSizes = map?.getOutputSizes(ImageFormat.YUV_420_888).orEmpty()
            val previewSizes = map?.getOutputSizes(android.view.SurfaceHolder::class.java).orEmpty()

            val jpeg = jpegSizes.firstOrNull { it == Size(4080, 3060) }
                ?: error("M55 JPEG stream not available")
            val rawWidth = if (lens == CameraLens.MAIN) 4080 else 4096
            val raw = rawSizes.firstOrNull { it == Size(rawWidth, 3072) }
            val videoPreview = previewSizes.filter { it == Size(1280, 720) || it == Size(1920, 1080) }
                .minByOrNull { it.width }
            val videoAnalysis = yuvSizes.firstOrNull { it == Size(640, 360) }
            val zoom = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            val keys = chars.availableCaptureRequestKeys.orEmpty()
            val stabilization = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES) ?: intArrayOf()
            val eisMode = when {
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE !in keys -> CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
                CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION in stabilization ->
                    CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION
                CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON in stabilization -> CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
                else -> CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            }
            val chosenPreview = choose4x3PreviewSize(previewSizes)
            val chosenAnalysis = chooseAnalysisYuvSize(yuvSizes)

            val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
                ?: Range(DeviceProfile.DEFAULT_MIN_ISO, DeviceProfile.DEFAULT_MAX_ISO)
            val defaultExpRange = if (lens == CameraLens.MAIN) {
                Range(DeviceProfile.DEFAULT_MAIN_MIN_EXP_NS, DeviceProfile.DEFAULT_MAIN_MAX_EXP_NS)
            } else {
                Range(DeviceProfile.DEFAULT_FRONT_MIN_EXP_NS, DeviceProfile.DEFAULT_FRONT_MAX_EXP_NS)
            }
            val expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
                ?: defaultExpRange

            val evRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
                ?: Range(-12, 12)
            val evStep = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat()
                ?: (1f / 6f)

            val minFocusDist = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
            val afModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
            val hasAf = lens == CameraLens.MAIN && minFocusDist > 0f && afModes.any {
                it == CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE ||
                    it == CameraMetadata.CONTROL_AF_MODE_AUTO
            }

            val blackPattern = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
            val blackLevel = blackPattern?.getOffsetForIndex(0, 0) ?: 64
            val whiteLevel = chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023

            // Pass 8 runtime evidence: absent key = UNKNOWN (0/false), and the
            // dependent modes stay hidden (docs/research-pass-8.md §1.3/§4).
            val capabilities = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                ?: intArrayOf()
            val resultKeys = chars.availableCaptureResultKeys.orEmpty()
            val physical = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            val rawMinFrameNs = raw?.let { size ->
                runCatching { map?.getOutputMinFrameDuration(ImageFormat.RAW_SENSOR, size) }
                    .getOrNull() ?: 0L
            } ?: 0L
            val aeModes = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES) ?: intArrayOf()
            val faceModes = chars.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES)
            val blackLevels = if (blackPattern != null) {
                listOf(
                    blackPattern.getOffsetForIndex(0, 0),
                    blackPattern.getOffsetForIndex(1, 0),
                    blackPattern.getOffsetForIndex(0, 1),
                    blackPattern.getOffsetForIndex(1, 1),
                )
            } else listOf(64, 64, 64, 64)

            return LensCapabilities(
                cameraId = cameraId,
                lens = lens,
                lensFacing = chars.get(CameraCharacteristics.LENS_FACING)
                    ?: CameraCharacteristics.LENS_FACING_BACK,
                sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90,
                previewSize = chosenPreview,
                analysisSize = chosenAnalysis,
                videoPreviewSize = videoPreview,
                videoAnalysisSize = videoAnalysis,
                hasTorch = lens == CameraLens.MAIN &&
                    chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true && CaptureRequest.FLASH_MODE in keys,
                supportsEis = eisMode != CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF,
                stabilizationMode = eisMode,
                supportsFlat = CaptureRequest.TONEMAP_MODE in keys && CaptureRequest.TONEMAP_CURVE in keys &&
                    (chars.get(CameraCharacteristics.TONEMAP_MAX_CURVE_POINTS) ?: 0) >= 5 &&
                    chars.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES)
                        ?.contains(CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE) == true,
                zoomMax = if (zoom != null && CaptureRequest.CONTROL_ZOOM_RATIO in keys && zoom.contains(1f)) {
                    zoom.upper.coerceIn(1f, 10f)
                } else 1f,
                jpegSize = jpeg,
                rawSize = raw,
                isoRange = isoRange,
                exposureTimeRangeNs = expRange,
                evRange = evRange,
                evStep = evStep,
                minFocusDistance = if (hasAf) minFocusDist.coerceAtMost(10f) else 0f,
                hasAutoFocus = hasAf,
                maxAfRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0,
                maxAeRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0,
                blackLevel = blackLevel,
                whiteLevel = whiteLevel,
                supportsLensShadingMap = CaptureMetadata.lensShadingMapSupported(
                    chars.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_LENS_SHADING_MAP_MODES),
                    CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE in keys,
                ),
                stillAberrationMode = CaptureMetadata.aberrationMode(
                    chars.get(CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES),
                    CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE in keys,
                    singleFrameStill = true,
                ),
                activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)?.let {
                    IntRect(it.left, it.top, it.right, it.bottom)
                } ?: IntRect(0, 0, if (lens == CameraLens.MAIN) 4080 else 4096, 3072),
                cfaPattern = "GBRG",
                focusDistanceCalibration = chars.get(
                    CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION,
                ) ?: 0,
                supportsManualSensor = capabilities.contains(
                    CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR,
                ),
                supportsRawCapability = capabilities.contains(
                    CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW,
                ),
                lensFocusDistanceInRequests = CaptureRequest.LENS_FOCUS_DISTANCE in keys,
                lensFocusDistanceInResults = CaptureResult.LENS_FOCUS_DISTANCE in resultKeys,
                lensStateInResults = CaptureResult.LENS_STATE in resultKeys,
                rawMinFrameDurationNs = rawMinFrameNs,
                focalLengthMm = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                    ?.firstOrNull() ?: 0f,
                aperture = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)
                    ?.firstOrNull() ?: 0f,
                sensorPhysicalWidthMm = physical?.width ?: 0f,
                sensorPhysicalHeightMm = physical?.height ?: 0f,
                blackLevels = blackLevels,
                forwardMatrixD65 = readForwardMatrix(chars, CameraCharacteristics.SENSOR_FORWARD_MATRIX1),
                forwardMatrixStdA = readForwardMatrix(chars, CameraCharacteristics.SENSOR_FORWARD_MATRIX2),
                hasFlashHardware = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true,
                aeFlashAutoAvailable = aeModes.contains(CameraMetadata.CONTROL_AE_MODE_ON_AUTO_FLASH),
                aeFlashAlwaysAvailable = aeModes.contains(CameraMetadata.CONTROL_AE_MODE_ON_ALWAYS_FLASH),
                precaptureTriggerAvailable = CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER in keys,
                enableZslAvailable = CaptureRequest.CONTROL_ENABLE_ZSL in keys,
                faceDetectSimpleAvailable = CaptureRequest.STATISTICS_FACE_DETECT_MODE in keys &&
                    faceModes?.contains(CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE) == true,
                facesInResults = CaptureResult.STATISTICS_FACES in resultKeys,
                edgeHighQualityMode = CaptureMetadata.highQualityMode(
                    chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES),
                    CaptureRequest.EDGE_MODE in keys,
                ),
                noiseHighQualityMode = CaptureMetadata.highQualityMode(
                    chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES),
                    CaptureRequest.NOISE_REDUCTION_MODE in keys,
                ),
                edgeKeyAvailable = CaptureRequest.EDGE_MODE in keys,
                noiseKeyAvailable = CaptureRequest.NOISE_REDUCTION_MODE in keys,
            )
        }

        private fun choose4x3PreviewSize(sizes: Array<out Size>): Size {
            if (sizes.isEmpty()) return DeviceProfile.PREFERRED_PREVIEW_SIZE
            val targetRatio = 4.0 / 3.0
            val matching = sizes.filter { s ->
                val ratio = s.width.toDouble() / s.height.toDouble()
                kotlin.math.abs(ratio - targetRatio) < 0.02 && s.width <= 1920 && s.height <= 1440
            }
            val exact = matching.firstOrNull {
                it.width == DeviceProfile.PREFERRED_PREVIEW_SIZE.width &&
                    it.height == DeviceProfile.PREFERRED_PREVIEW_SIZE.height
            }
            if (exact != null) return exact
            return matching.maxByOrNull { it.width * it.height }
                ?: sizes.filter { it.width <= 1920 }.maxByOrNull { it.width * it.height }
                ?: DeviceProfile.PREFERRED_PREVIEW_SIZE
        }

        private fun chooseAnalysisYuvSize(sizes: Array<out Size>): Size? {
            if (sizes.isEmpty()) return null
            val targetRatio = 4.0 / 3.0
            val matching = sizes.filter { s ->
                val ratio = s.width.toDouble() / s.height.toDouble()
                kotlin.math.abs(ratio - targetRatio) < 0.03 && s.width in 320..640
            }
            return matching.minByOrNull { it.width * it.height }
                ?: sizes.filter { it.width in 320..640 }.minByOrNull { it.width * it.height }
        }
    }
}
