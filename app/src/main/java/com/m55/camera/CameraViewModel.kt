package com.m55.camera

import android.content.Context
import android.view.Surface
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
    val rollDegrees: Float = 0f,
)

class CameraViewModel(appContext: Context) {
    private val controller = CameraController(appContext)
    private val presetRepo = ProPresetRepository(appContext)

    val engineState: StateFlow<CameraEngineState> = controller.engineState
    val manualControls: StateFlow<ManualControlsState> = controller.manualControls
    val previewAnalysis: StateFlow<PreviewAnalysisState> = controller.previewAnalysis

    private val _hudState = MutableStateFlow(HudOverlayState())
    val hudState: StateFlow<HudOverlayState> = _hudState.asStateFlow()

    private val _presets = MutableStateFlow(presetRepo.loadAll())
    val presets: StateFlow<List<ProPreset>> = _presets.asStateFlow()

    fun onResumeWithPermission() = controller.start()

    fun onPause() = controller.stop()

    fun onDestroy() = controller.release()

    fun onSurfaceReady(surface: Surface) = controller.onPreviewSurfaceReady(surface)

    fun onSurfaceDestroyed() = controller.onPreviewSurfaceDestroyed()

    fun onDeviceOrientationChanged(degrees: Int) = controller.updateDeviceOrientation(degrees)

    fun onRollDegreesChanged(rollDeg: Float) {
        _hudState.update { it.copy(rollDegrees = rollDeg) }
    }

    fun capturePhoto() = controller.capturePhoto()

    fun switchLens() = controller.switchLens()

    fun setCaptureMode(mode: CaptureMode) = controller.setCaptureMode(mode)

    fun toggleNightFrameCount() = controller.toggleNightFrameCount()

    fun toggleLocalToneMapping() = controller.toggleLocalToneMapping()

    fun toggleCaptureFormat() = controller.toggleCaptureFormat()

    fun toggleAeAfLock() = controller.toggleAeAfLock()

    fun tapToFocus(normX: Float, normY: Float) = controller.tapToFocus(normX, normY)

    fun toggleGrid() {
        _hudState.update { it.copy(showGrid = !it.showGrid) }
    }

    fun toggleLevel() {
        _hudState.update { it.copy(showLevel = !it.showLevel) }
    }

    fun toggleHistogram() {
        val next = !_hudState.value.showHistogram
        _hudState.update { it.copy(showHistogram = next) }
        controller.setAnalysisFlags(next, _hudState.value.showFocusPeaking)
    }

    fun toggleFocusPeaking() {
        val next = !_hudState.value.showFocusPeaking
        _hudState.update { it.copy(showFocusPeaking = next) }
        controller.setAnalysisFlags(_hudState.value.showHistogram, next)
    }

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
