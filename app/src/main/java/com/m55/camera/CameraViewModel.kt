package com.m55.camera

import android.content.Context
import android.graphics.Bitmap
import android.view.Surface
import com.m55.camera.engine.AnalysisFlags
import com.m55.camera.engine.VideoQuality
import com.m55.camera.engine.CameraController
import com.m55.camera.engine.CameraEngineState
import com.m55.camera.engine.CaptureMode
import com.m55.camera.engine.ManualControlsState
import com.m55.camera.engine.PreviewAnalysisState
import com.m55.camera.engine.WhiteBalanceMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class ManualTab(val label: String) {
    ISO("ISO"),
    SHUTTER("S"),
    FOCUS("MF"),
    EV("EV"),
    WB("WB"),
}

data class HudOverlayState(
    val showGrid: Boolean = true,
    val showLevel: Boolean = true,
    val showHistogram: Boolean = false,
    val showFocusPeaking: Boolean = false,
    val showPresetsBar: Boolean = false,
    val selectedTab: ManualTab? = null,
    val showZebras: Boolean = false,
)

class CameraViewModel(appContext: Context, private val shutterFeedback: () -> Unit = {}) {
    private val controller = CameraController(appContext)
    private val presetRepo = ProPresetRepository(appContext)

    val engineState: StateFlow<CameraEngineState> = controller.engineState
    val manualControls: StateFlow<ManualControlsState> = controller.manualControls
    val previewAnalysis: StateFlow<PreviewAnalysisState> = controller.previewAnalysis

    val telemetry = controller.telemetry
    val recordingMeter = controller.recordingMeter
    private val roll = MutableStateFlow(0f)
    val rollDegrees = roll.asStateFlow()
    fun copyMaskTo(bitmap: Bitmap) = controller.copyMaskTo(bitmap)

    private val hudPrefs = appContext.getSharedPreferences("hud_preferences_v2", Context.MODE_PRIVATE)
    private val _hudState = MutableStateFlow(HudOverlayState(
        showGrid = hudPrefs.getBoolean("grid", true), showLevel = hudPrefs.getBoolean("level", true),
        showHistogram = hudPrefs.getBoolean("hist", false), showFocusPeaking = hudPrefs.getBoolean("peak", false),
        showZebras = hudPrefs.getBoolean("zebra", false),
    ))
    init {
        val h = _hudState.value
        controller.setAnalysisFlags(AnalysisFlags(h.showHistogram, h.showFocusPeaking, h.showZebras))
    }
    private fun saveHud() {
        val h = _hudState.value
        hudPrefs.edit().putBoolean("grid", h.showGrid).putBoolean("level", h.showLevel)
            .putBoolean("hist", h.showHistogram).putBoolean("peak", h.showFocusPeaking)
            .putBoolean("zebra", h.showZebras).apply()
    }
    val hudState: StateFlow<HudOverlayState> = _hudState.asStateFlow()

    private val _presets = MutableStateFlow(presetRepo.loadAll())
    val presets: StateFlow<List<ProPreset>> = _presets.asStateFlow()

    fun onResumeWithPermission() = controller.start()

    fun onPause() = controller.stop()

    fun onDestroy() = controller.release()

    fun onSurfaceReady(owner: Any, surface: Surface, width: Int, height: Int) =
        controller.onPreviewSurfaceReady(owner, surface, width, height)

    fun onSurfaceDestroyed(owner: Any) = controller.onPreviewSurfaceDestroyed(owner)

    fun onDeviceOrientationChanged(degrees: Int) = controller.updateDeviceOrientation(degrees)

    fun onRollDegreesChanged(rollDeg: Float) {
        if (rollDeg.isFinite()) roll.value = rollDeg
    }

    fun shutter() {
        val state = engineState.value
        if (state.ready && (!state.busy || state.video.active || state.countdown > 0 || state.canCancelCapture)) shutterFeedback()
        controller.shutter()
    }
    fun cancelCapture() = controller.cancelCapture()
    fun retry() = controller.retry()
    fun setZoom(ratio: Float) = controller.setZoom(ratio)
    fun toggleFlat() = controller.toggleFlat()
    fun toggleHotPixels() = controller.toggleHotPixels()
    fun toggleAebFusion() = controller.toggleAebFusion()
    fun zoomBy(factor: Float) = controller.zoomBy(factor)
    fun cycleTimer() = controller.cycleTimer()
    fun setVideoQuality(quality: VideoQuality) = controller.setVideoQuality(quality)
    fun toggleCodec() = controller.toggleCodec()
    fun toggleEis() = controller.toggleEis()
    fun toggleTorch() = controller.toggleTorch()
    fun cycleBitrate() = controller.cycleBitrate()
    fun microphone(enabled: Boolean, denied: Boolean = false) = controller.microphone(enabled, denied)
    fun toggleUnprocessedAudio() = controller.toggleUnprocessedAudio()
    fun pauseOrResume() = controller.pauseOrResume()
    fun setAperture(f: Float) = controller.setAperture(f)
    fun toggleOriginal() = controller.toggleOriginal()

    fun switchLens() = controller.switchLens()

    fun setCaptureMode(mode: CaptureMode) {
        _hudState.update { it.copy(showPresetsBar = false, selectedTab = null) }
        controller.setCaptureMode(mode)
    }

    fun toggleNightFrameCount() = controller.toggleNightFrameCount()

    fun toggleLocalToneMapping() = controller.toggleLocalToneMapping()

    fun toggleCaptureFormat() = controller.toggleCaptureFormat()

    fun toggleAeAfLock() = controller.toggleAeAfLock()

    fun tapToFocus(normX: Float, normY: Float) = controller.tapToFocus(normX, normY)

    fun toggleGrid() {
        _hudState.update { it.copy(showGrid = !it.showGrid) }; saveHud()
    }

    fun toggleLevel() {
        _hudState.update { it.copy(showLevel = !it.showLevel) }; saveHud()
    }

    private fun updateAnalysis(transform: (HudOverlayState) -> HudOverlayState) {
        _hudState.update(transform)
        saveHud()
        val hud = _hudState.value
        controller.setAnalysisFlags(AnalysisFlags(hud.showHistogram, hud.showFocusPeaking, hud.showZebras))
    }

    fun toggleHistogram() = updateAnalysis { it.copy(showHistogram = !it.showHistogram) }
    fun toggleFocusPeaking() = updateAnalysis { it.copy(showFocusPeaking = !it.showFocusPeaking) }
    fun toggleZebras() = updateAnalysis { it.copy(showZebras = !it.showZebras) }

    fun togglePresetsBar() {
        _hudState.update { it.copy(showPresetsBar = !it.showPresetsBar) }
    }

    fun applyPreset(preset: ProPreset) {
        controller.applyPreset(
            name = preset.name,
            mode = preset.captureMode,
            format = preset.captureFormat,
            controls = preset.controls,
        )
        _hudState.update { it.copy(showPresetsBar = false) }
    }

    fun saveCurrentAsPreset(name: String) {
        val eng = engineState.value
        val man = manualControls.value
        _presets.value = presetRepo.saveCustomPreset(
            name = name,
            captureMode = eng.captureMode,
            captureFormat = eng.captureFormat,
            controls = man,
        )
    }

    fun deletePreset(id: String) {
        _presets.value = presetRepo.deleteCustomPreset(id)
    }

    fun selectManualTab(tab: ManualTab) {
        _hudState.update {
            it.copy(selectedTab = if (it.selectedTab == tab) null else tab)
        }
    }

    fun setIso(iso: Int?) = controller.updateManualControls { it.copy(iso = iso) }

    fun setExposureTimeNs(expNs: Long?) =
        controller.updateManualControls { it.copy(exposureTimeNs = expNs) }

    fun setFocusDistance(diopters: Float?) =
        controller.updateManualControls { it.copy(focusDistance = diopters) }

    fun setEvIndex(evIndex: Int) = controller.updateManualControls { it.copy(evIndex = evIndex) }

    fun setWhiteBalanceMode(mode: WhiteBalanceMode) =
        controller.updateManualControls { it.copy(wbMode = mode) }

    fun setWhiteBalanceKelvin(kelvin: Int) = controller.updateManualControls {
        it.copy(wbMode = WhiteBalanceMode.MANUAL, wbKelvin = kelvin.coerceIn(2500, 8500))
    }

    fun resetAllManual() = controller.updateManualControls { ManualControlsState() }
}
