package com.m55.camera.engine

import android.graphics.Bitmap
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
    val jpegUri: Uri,
    val displayName: String,
    val hasDng: Boolean,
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
    val peakingBitmap: Bitmap? = null,
    val frameId: Long = 0L,
)

data class CameraEngineState(
    val activeLens: CameraLens = CameraLens.MAIN,
    val captureMode: CaptureMode = CaptureMode.PHOTO,
    val nightFrameCount: Int = 8,
    val localToneMappingEnabled: Boolean = true,
    val captureFormat: CaptureFormat = CaptureFormat.RAW_AND_JPEG,
    val isCameraOpen: Boolean = false,
    val isCapturing: Boolean = false,
    val longExposureMs: Long = 0L,
    val burstProgress: BurstProgress = BurstProgress(),
    val thermalState: ThermalGuardState = ThermalGuardState(),
    val previewSize: Size = DeviceProfile.PREFERRED_PREVIEW_SIZE,
    val capabilities: LensCapabilities? = null,
    val telemetry: LiveTelemetry = LiveTelemetry(),
    val focusReticle: FocusReticleState? = null,
    val lastSavedMedia: SavedMediaInfo? = null,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
)
