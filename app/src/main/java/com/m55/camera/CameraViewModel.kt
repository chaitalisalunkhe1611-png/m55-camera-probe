package com.m55.camera

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaActionSound
import android.os.SystemClock
import android.view.Surface
import androidx.core.content.ContextCompat
import com.m55.camera.engine.AnalysisFlags
import com.m55.camera.engine.ColorLook
import com.m55.camera.engine.CubeLutParser
import com.m55.camera.engine.HapticEngine
import com.m55.camera.engine.LevelSnapGate
import com.m55.camera.engine.LookResolver
import com.m55.camera.engine.VideoQuality
import com.m55.camera.engine.CameraController
import com.m55.camera.engine.CameraEngineState
import com.m55.camera.engine.CaptureMode
import com.m55.camera.engine.FlashMode
import com.m55.camera.engine.ScreenFlashMode
import com.m55.camera.engine.ManualControlsState
import com.m55.camera.engine.PreviewAnalysisState
import com.m55.camera.engine.WhiteBalanceMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.InputStream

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

class CameraViewModel(private val appContext: Context, private val haptics: HapticEngine) {
    private val controller = CameraController(appContext)
    private val presetRepo = ProPresetRepository(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val shutterSoundPlayer = MediaActionSound()
    private val levelGate = LevelSnapGate()

    /** Regional shutter-sound mandate: when true the sound cannot be disabled (pass 7 §3B). */
    val shutterSoundForced: Boolean =
        runCatching { MediaActionSound.mustPlayShutterSound() }.getOrDefault(false)

    val queueState = controller.queueState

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
        controller.queueServiceStarter = { startQueueService() }
        scope.launch(Dispatchers.IO) {
            runCatching { shutterSoundPlayer.load(MediaActionSound.SHUTTER_CLICK) }
        }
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

    fun onResumeWithPermission() {
        controller.start()
        if (controller.queueState.value.pendingCount > 0) startQueueService()
    }

    /** Foreground service for the durable queue; refusal is fine (in-process + recovery cover it). */
    fun startQueueService() {
        runCatching {
            ContextCompat.startForegroundService(
                appContext, Intent(appContext, MediaProcessingService::class.java),
            )
        }
    }

    fun onPause() = controller.stop()

    fun onDestroy() = controller.release()

    fun onSurfaceReady(owner: Any, surface: Surface, width: Int, height: Int) =
        controller.onPreviewSurfaceReady(owner, surface, width, height)

    fun onSurfaceDestroyed(owner: Any) = controller.onPreviewSurfaceDestroyed(owner)

    fun onDeviceOrientationChanged(degrees: Int) = controller.updateDeviceOrientation(degrees)

    fun onRollDegreesChanged(rollDeg: Float) {
        if (!rollDeg.isFinite()) return
        roll.value = rollDeg
        val st = engineState.value
        // Pass 7 §3B: one CONFIRM on entering ±0.5° (pure gate, host-tested);
        // never while capturing or recording.
        if (!st.isCapturing && !st.video.active && _hudState.value.showLevel &&
            levelGate.onRoll(rollDeg, SystemClock.uptimeMillis())
        ) {
            haptics.levelSnap()
        }
    }

    fun shutter() {
        val state = engineState.value
        val capture = state.ready &&
            (!state.busy || state.video.active || state.countdown > 0 || state.canCancelCapture)
        // No haptics or shutter sound during an exposure or video recording.
        val quiet = state.isCapturing || state.video.active
        val playSound = capture && !quiet && (state.shutterSound || shutterSoundForced)
        if (capture && !quiet) {
            val awaitClick = state.captureMode == CaptureMode.NIGHT || state.captureMode == CaptureMode.AEB
            if (awaitClick) {
                // Night/AEB: click first, wait for it to finish, then expose.
                scope.launch {
                    haptics.shutterClickAndAwait()
                    if (playSound) runCatching { shutterSoundPlayer.play(MediaActionSound.SHUTTER_CLICK) }
                    controller.shutter()
                }
                return
            }
            haptics.shutterClick()
            if (playSound) runCatching { shutterSoundPlayer.play(MediaActionSound.SHUTTER_CLICK) }
        }
        controller.shutter()
    }

    /** Dial detent tick (the dial owns the pure [com.m55.camera.engine.DetentTracker]). */
    fun detentTick(dense: Boolean) {
        val st = engineState.value
        if (!st.isCapturing && !st.video.active) haptics.detent(dense)
    }

    fun loupeFocusMoved() = controller.loupeFocusMoved()
    fun loupePanned(viewDx: Float, viewDy: Float) = controller.loupePanned(viewDx, viewDy)

    val sharpestJobs = controller.sharpestJobs

    // Pass 8 passthroughs.
    fun setLongExposurePreset(seconds: Int) = controller.setLongExposurePreset(seconds)
    fun setLongExposureTrails(trails: Boolean) = controller.setLongExposureTrails(trails)
    fun setLongExposureDng(save: Boolean) = controller.setLongExposureDng(save)
    fun stopLongExposure() = controller.stopLongExposure()
    fun cycleBracketFrameCount() {
        val cur = engineState.value.focusBracket.frameCount
        controller.setBracketFrameCount(if (cur >= 10) 3 else cur + 1)
    }
    fun enqueueFocusStack() = controller.enqueueFocusStack()
    fun confirmSharpest(jobId: String) = controller.confirmSharpest(jobId)

    fun retryQueueJob(jobId: String) = controller.retryQueueJob(jobId)
    fun deleteQueueJob(jobId: String) = controller.deleteQueueJob(jobId)

    fun setColorLook(look: ColorLook) = controller.setColorLook(look, null)
    fun setCustomLook(name: String?) = controller.setColorLook(engineState.value.colorLook, name)
    fun setShutterSound(enabled: Boolean) = controller.setShutterSound(enabled)

    fun customLooks(): List<String> =
        runCatching { LookResolver.listCustom(appContext.filesDir) }.getOrDefault(emptyList())

    /**
     * Copy a picked .cube into private storage (≤16 MB), validate it, and
     * select it. Returns an error message, or null on success. Runs on the
     * caller's thread — the picker callback should invoke it off-main.
     */
    fun importCube(displayName: String, input: InputStream): String? {
        val safe = LookResolver.sanitize(displayName)
        val bytes = runCatching {
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > 16L * 1024 * 1024) throw IllegalArgumentException("File is over 16 MB")
                out.write(buf, 0, n)
            }
            out.toByteArray()
        }.getOrElse { return it.message ?: "Cannot read file" }
        val error = runCatching { CubeLutParser.parseCanonical(String(bytes, Charsets.UTF_8)) }.exceptionOrNull()
        if (error != null) return error.message ?: "Invalid .cube file"
        return runCatching {
            val dir = LookResolver.customDir(appContext.filesDir).apply { mkdirs() }
            java.io.File(dir, safe).writeBytes(bytes)
            controller.setColorLook(engineState.value.colorLook, safe)
        }.exceptionOrNull()?.let { it.message ?: "Cannot store look" }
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

    // Pass-9 passthroughs (docs §4B/§4C).
    fun setFlashMode(mode: FlashMode) = controller.setFlashMode(mode)
    fun setScreenFlashMode(mode: ScreenFlashMode) = controller.setScreenFlashMode(mode)
    fun setMirrorFrontPhotos(enabled: Boolean) = controller.setMirrorFrontPhotos(enabled)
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
