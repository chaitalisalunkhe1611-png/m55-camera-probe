package com.m55.camera.engine

import android.net.Uri
import android.util.Size

enum class CameraLens(val cameraId: String, val label: String) {
    MAIN(DeviceProfile.MAIN_CAMERA_ID, "1x"),
    FRONT(DeviceProfile.FRONT_CAMERA_ID, "Front"),
}

enum class CaptureMode(val label: String) {
    PHOTO("PHOTO"),
    NIGHT("NIGHT"),
    AEB("AEB"),
    PORTRAIT("PORTRAIT"),
    VIDEO("VIDEO"),
    PRO_VIDEO("PRO VIDEO"),
    LONG_EXPOSURE("LONG EXP"),
    FOCUS_BRACKET("FOCUS BRK"),
    SHARPEST("SHARPEST");

    val isVideo get() = this == VIDEO || this == PRO_VIDEO
    val hasManualControls get() = this != VIDEO && this != PORTRAIT && this != SHARPEST
}

enum class CaptureFormat(val label: String) {
    JPEG("JPG"),
    RAW_AND_JPEG("RAW+JPG"),
}

enum class WhiteBalanceMode(val label: String) {
    AUTO("AUTO"),
    DAYLIGHT("DAY"),
    CLOUDY("CLD"),
    TUNGSTEN("TUNG"),
    FLUORESCENT("FLUO"),
    MANUAL("KELVIN"),
}

data class ManualControlsState(
    val iso: Int? = null,
    val exposureTimeNs: Long? = null,
    val focusDistance: Float? = null,
    val evIndex: Int = 0,
    val wbMode: WhiteBalanceMode = WhiteBalanceMode.AUTO,
    val wbKelvin: Int = 5200,
    val aeAfLocked: Boolean = false,
) {
    val isManualExposure: Boolean
        get() = iso != null || exposureTimeNs != null
}

data class LiveTelemetry(
    val iso: Int = 0,
    val exposureTimeNs: Long = 0L,
    val focusDistance: Float = 0f,
    val afStateLabel: String = "AF",
    val aeStateLabel: String = "AE",
)

data class FocusReticleState(
    val normX: Float,
    val normY: Float,
    val locked: Boolean,
    val timestampMs: Long,
)

data class SavedMediaInfo(
    val uri: Uri,
    val displayName: String,
    val mimeType: String,
    val savedAtMs: Long,
)

data class BurstProgress(
    val active: Boolean = false,
    val phaseLabel: String = "",
    val framesCaptured: Int = 0,
    val totalFrames: Int = 8,
    val isAeb: Boolean = false,
)

data class PreviewAnalysisState(
    val histogramBins: FloatArray? = null,
    val hasMask: Boolean = false,
    val frameId: Long = 0L,
)

data class AnalysisFlags(
    val histogram: Boolean = false,
    val peaking: Boolean = false,
    val zebras: Boolean = false,
) {
    val enabled get() = histogram || peaking || zebras
}

data class PortraitSettings(val aperture: Float = 2.8f, val saveOriginal: Boolean = false)

/** Pass 8A settings: preset is the total run duration in seconds. */
data class LongExposureSettings(
    val presetSeconds: Int = 8,
    val trails: Boolean = false,
    val saveDng: Boolean = true,
)

/** Pass 8B settings; null near/far mean "use the lens limits". */
data class FocusBracketSettings(
    val frameCount: Int = 5,
    val nearDioptres: Float? = null,
    val farDioptres: Float? = null,
)

/** Live pass-8A run readout shown while accumulating. */
data class LongExposureRunUi(
    val frames: Int = 0,
    val elapsedMs: Long = 0L,
    val presetSeconds: Int = 8,
    val trails: Boolean = false,
    val largestGapMs: Float = 0f,
    val moved: Boolean = false,
)

data class CameraEngineState(
    val activeLens: CameraLens = CameraLens.MAIN,
    val captureMode: CaptureMode = CaptureMode.PHOTO,
    val nightFrameCount: Int = 8,
    val localToneMappingEnabled: Boolean = true,
    val hotPixelCorrection: Boolean = false,
    val aebFusionEnabled: Boolean = true,
    val captureFormat: CaptureFormat = CaptureFormat.RAW_AND_JPEG,
    val ready: Boolean = false, // Set only after a successful repeating request.
    val analysisAvailable: Boolean = false,
    val video: VideoState = VideoState(),
    val portrait: PortraitSettings = PortraitSettings(),
    val zoom: Float = 1f,
    val timerSeconds: Int = 0,
    val countdown: Int = 0,
    val canCancelCapture: Boolean = false,
    val isCapturing: Boolean = false,
    val longExposureMs: Long = 0L,
    val burstProgress: BurstProgress = BurstProgress(),
    val thermalState: ThermalGuardState = ThermalGuardState(),
    val previewSize: Size = DeviceProfile.PREFERRED_PREVIEW_SIZE,
    val capabilities: LensCapabilities? = null,
    val longExposure: LongExposureSettings = LongExposureSettings(),
    val focusBracket: FocusBracketSettings = FocusBracketSettings(),
    val longExposureRun: LongExposureRunUi? = null,
    val bracketJobId: String? = null,
    val bracketStatus: String? = null,
    val sharpestBestName: String? = null,
    val colorLook: ColorLook = ColorLook.ORIGINAL,
    val customLookName: String? = null,
    val shutterSound: Boolean = true,
    val focusLoupe: FocusLoupeState = FocusLoupeState(),
    val queuePending: Int = 0,
    val queuePausedReason: String? = null,
    val focusReticle: FocusReticleState? = null,
    // Pass 9 (docs §4B/§4C): session-only flash + screen-flash picks,
    // persisted selfie-mirror preference, live face overlay rect, and the
    // snapped device orientation for HUD rotation.
    val flashMode: FlashMode = FlashMode.OFF,
    val screenFlashMode: ScreenFlashMode = ScreenFlashMode.AUTO,
    val mirrorFrontPhotos: Boolean = true,
    val screenFlashActive: Boolean = false,
    val faceRect: NormalizedRect? = null,
    val deviceOrientationDegrees: Int = 0,
    val lastSavedMedia: SavedMediaInfo? = null,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
) {
    val busy get() = isCapturing || countdown > 0 || video.stage != RecordingStage.IDLE
    val canZoom get() = captureMode.isVideo || captureMode == CaptureMode.PORTRAIT ||
        (captureMode == CaptureMode.PHOTO && captureFormat == CaptureFormat.JPEG)
}
