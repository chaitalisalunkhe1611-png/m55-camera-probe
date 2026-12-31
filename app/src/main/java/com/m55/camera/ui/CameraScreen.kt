package com.m55.camera.ui

import android.content.Intent
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Size
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.m55.camera.CameraViewModel
import com.m55.camera.HudOverlayState
import com.m55.camera.engine.CameraEngineState
import com.m55.camera.engine.CameraLens
import com.m55.camera.engine.ColorLook
import com.m55.camera.engine.JobState
import com.m55.camera.engine.CaptureFormat
import com.m55.camera.engine.CaptureMode
import com.m55.camera.engine.FlashMode
import com.m55.camera.engine.ScreenFlashMode
import com.m55.camera.engine.RecordingStage
import com.m55.camera.engine.SavedMediaInfo
import com.m55.camera.engine.ThermalGuardState
import com.m55.camera.ui.theme.HudPill
import com.m55.camera.ui.theme.NightCyan
import com.m55.camera.ui.theme.ProAmber
import com.m55.camera.ui.theme.ProGreen
import com.m55.camera.ui.theme.ProRed
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun CameraScreen(
    viewModel: CameraViewModel,
    hasPermission: Boolean,
    onRequestPermission: () -> Unit,
    onEnableMic: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    if (!hasPermission) {
        PermissionDeniedScreen(onRequestPermission, onOpenSettings)
        return
    }
    val state by viewModel.engineState.collectAsStateWithLifecycle()
    // Pass-9 screen flash (docs §4B): window brightness follows the engine flag.
    ScreenFlashBrightness(state.screenFlashActive)
    // Pass 7 (§6): manualControls is collected inside ManualControlsPanel /
    // Tools / EvReticleSlider only — never at the root — so dial drags do
    // not recompose the root or the preview host (see RecompositionProbe).
    val hud by viewModel.hudState.collectAsStateWithLifecycle()
    SideEffect { RecompositionProbe.root++ }
    var showReview by remember { mutableStateOf(false) }
    var showQueue by remember { mutableStateOf(false) }
    val mode = state.captureMode
    var savingPreset by remember { mutableStateOf(false) }
    if (savingPreset) SavePresetDialog(
        onDismiss = { savingPreset = false },
        onConfirm = { viewModel.saveCurrentAsPreset(it); savingPreset = false },
    )

    // 1080 px @ 450 dpi is only 384 dp. Reserve controls and insets *first*;
    // the aspect-correct finder fits the remaining space even with both drawers open.
    Column(
        Modifier.fillMaxSize().background(Color.Black).safeDrawingPadding(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (mode.isVideo) VideoSettingsRow(state, viewModel, onEnableMic)
        key(mode) { Tools(state, hud, viewModel) }
        // Pass 7: the Pro drawer and presets strip overlay the viewfinder
        // box — opening them never resizes or recreates the preview surface.
        Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
            Viewfinder(state, hud, viewModel, onOpenSettings, onOpenQueue = { showQueue = true }) {
                if (hud.showPresetsBar && mode.hasManualControls && !mode.isVideo && !state.busy) {
                    val presets by viewModel.presets.collectAsStateWithLifecycle()
                    Box(
                        Modifier.align(Alignment.TopCenter).padding(top = 48.dp),
                    ) {
                        PresetsStrip(presets, viewModel::applyPreset, viewModel::deletePreset, { savingPreset = true })
                    }
                }
                if (mode.hasManualControls) {
                    ManualControlsPanel(
                        vm = viewModel,
                        selectedTab = hud.selectedTab, capabilities = state.capabilities,
                        onSelectTab = viewModel::selectManualTab,
                        video = state.video.format?.quality?.takeIf { mode.isVideo },
                        modifier = Modifier.align(Alignment.BottomCenter),
                    )
                } else if (mode == CaptureMode.PORTRAIT) {
                    Box(Modifier.align(Alignment.BottomCenter)) {
                        ApertureSlider(state.portrait, !state.busy, viewModel)
                    }
                }
            }
        }
        ModeStrip(mode, !state.busy, viewModel::setCaptureMode, state.capabilities)
        ShutterRow(state, viewModel, onOpenReview = { showReview = true })
    }
    if (showQueue) QueueJobsDialog(viewModel) { showQueue = false }
    if (showReview) QuickReviewSheet(viewModel) { showReview = false }
}

@Composable
private fun Tools(state: CameraEngineState, hud: HudOverlayState, vm: CameraViewModel) {
    val controls by vm.manualControls.collectAsStateWithLifecycle()
    val locked = controls.aeAfLocked
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val mode = state.captureMode
        when (mode) {
            CaptureMode.PHOTO -> HudToggleChip(state.captureFormat.label, state.captureFormat == CaptureFormat.RAW_AND_JPEG,
                vm::toggleCaptureFormat, enabled = !state.busy && state.capabilities?.rawSize != null)
            CaptureMode.NIGHT -> {
                val frames = minOf(state.nightFrameCount, state.thermalState.maxNightFrames)
                HudToggleChip("${frames}F RAW", true, vm::toggleNightFrameCount, enabled = !state.busy,
                    activeColor = if (state.thermalState.isThrottled) ProAmber else NightCyan)
                HudToggleChip(if (state.localToneMappingEnabled) "LTM ON" else "FILMIC", state.localToneMappingEnabled,
                    vm::toggleLocalToneMapping, activeColor = NightCyan, enabled = !state.busy)
            }
            CaptureMode.AEB -> {
                Text("±2 EV · 3F", color = ProGreen, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                HudToggleChip("HDR FUSE", state.aebFusionEnabled, vm::toggleAebFusion,
                    activeColor = NightCyan, enabled = !state.busy)
            }
            CaptureMode.PORTRAIT -> HudToggleChip(if (state.portrait.saveOriginal) "+ ORIGINAL" else "JPG ONLY",
                state.portrait.saveOriginal, vm::toggleOriginal, enabled = !state.busy)
            CaptureMode.PRO_VIDEO -> {
                BitrateChip(state, vm)
                HudToggleChip(if (state.capabilities?.supportsFlat != true) "FLAT N/A" else if (state.video.flat) "FLAT SDR" else "STANDARD", state.video.flat,
                    vm::toggleFlat, enabled = !state.busy && state.capabilities?.supportsFlat == true)
            }
            CaptureMode.LONG_EXPOSURE -> {
                listOf(4, 8, 15, 30).forEach { preset ->
                    HudToggleChip("${preset}S", state.longExposure.presetSeconds == preset,
                        { vm.setLongExposurePreset(preset) }, activeColor = NightCyan, enabled = !state.busy)
                }
                HudToggleChip("SILK", !state.longExposure.trails, { vm.setLongExposureTrails(false) },
                    activeColor = NightCyan, enabled = !state.busy)
                HudToggleChip("TRAILS", state.longExposure.trails, { vm.setLongExposureTrails(true) },
                    activeColor = NightCyan, enabled = !state.busy)
                HudToggleChip(if (state.longExposure.saveDng) "DNG ON" else "DNG OFF", state.longExposure.saveDng,
                    { vm.setLongExposureDng(!state.longExposure.saveDng) }, enabled = !state.busy)
                Text("TRIPOD", color = ProAmber, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
            }
            CaptureMode.FOCUS_BRACKET -> {
                Text("TRIPOD · STILL SUBJECT", color = ProAmber, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                HudToggleChip("${state.focusBracket.frameCount}F STEP", true, vm::cycleBracketFrameCount,
                    enabled = !state.busy, activeColor = NightCyan)
                HudToggleChip("STACK", state.bracketJobId != null, vm::enqueueFocusStack,
                    enabled = state.bracketJobId != null && !state.busy, activeColor = NightCyan)
            }
            CaptureMode.SHARPEST -> Text("8F · TAP SETS ROI", color = NightCyan, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
            CaptureMode.VIDEO -> Unit
        }
        if (state.canZoom) {
            listOf(1f, 2f, 4f).filter { it <= (state.capabilities?.zoomMax ?: 1f) }.forEach { z ->
                HudToggleChip("${z.toInt()}x", kotlin.math.abs(state.zoom-z) < .1f, { vm.setZoom(z) },
                    enabled = state.ready && !state.isCapturing)
            }
        }
        if (mode == CaptureMode.PHOTO && state.captureFormat == CaptureFormat.RAW_AND_JPEG) {
            HudToggleChip("HOT PIX", state.hotPixelCorrection, vm::toggleHotPixels, enabled = !state.busy)
        }
        if (!mode.isVideo) {
            val timer = state.timerSeconds
            HudToggleChip(if (timer == 0) "TIMER" else "${timer}s", timer != 0, vm::cycleTimer, enabled = !state.busy)
        }
        // Pass-9 flash pills (docs §4E): rear AE flash / front screen flash.
        if (mode == CaptureMode.PHOTO || mode == CaptureMode.PORTRAIT) {
            if (state.activeLens == CameraLens.MAIN) {
                val next = when (state.flashMode) {
                    FlashMode.OFF -> FlashMode.AUTO
                    FlashMode.AUTO -> FlashMode.ON
                    FlashMode.ON -> FlashMode.OFF
                }
                HudToggleChip(
                    "FLASH ${state.flashMode.name}", state.flashMode != FlashMode.OFF,
                    { vm.setFlashMode(next) }, enabled = !state.busy &&
                        state.capabilities?.hasFlashHardware == true,
                )
            } else {
                val next = when (state.screenFlashMode) {
                    ScreenFlashMode.OFF -> ScreenFlashMode.AUTO
                    ScreenFlashMode.AUTO -> ScreenFlashMode.ON
                    ScreenFlashMode.ON -> ScreenFlashMode.OFF
                }
                HudToggleChip(
                    "SCRN ${state.screenFlashMode.name}", state.screenFlashMode != ScreenFlashMode.OFF,
                    { vm.setScreenFlashMode(next) }, activeColor = NightCyan, enabled = !state.busy,
                )
            }
        }
        if (state.activeLens == CameraLens.FRONT) {
            HudToggleChip(
                if (state.mirrorFrontPhotos) "MIRROR ON" else "MIRROR OFF", state.mirrorFrontPhotos,
                { vm.setMirrorFrontPhotos(!state.mirrorFrontPhotos) },
                activeColor = NightCyan, enabled = !state.busy,
            )
        }
        if (mode.hasManualControls) HudToggleChip(if (locked) "AE/AF L" else "LOCK", locked, vm::toggleAeAfLock)
        HudToggleChip("HIST", hud.showHistogram, vm::toggleHistogram, activeColor = NightCyan, enabled = state.analysisAvailable)
        HudToggleChip("PEAK", hud.showFocusPeaking, vm::toggleFocusPeaking, activeColor = ProGreen, enabled = state.analysisAvailable)
        HudToggleChip("ZEBRA", hud.showZebras, vm::toggleZebras, activeColor = ProRed, enabled = state.analysisAvailable)
        HudToggleChip("GRID", hud.showGrid, vm::toggleGrid)
        HudToggleChip("LVL", hud.showLevel, vm::toggleLevel)
        if (mode.hasManualControls && !mode.isVideo) {
            HudToggleChip("PRESETS", hud.showPresetsBar, vm::togglePresetsBar, enabled = !state.busy)
        }
        // Pass 7: colour look picker, shutter-sound toggle, queue status, probe.
        LookChips(state, vm)
        HudToggleChip(
            "SND", state.shutterSound || vm.shutterSoundForced,
            { vm.setShutterSound(!(state.shutterSound || vm.shutterSoundForced)) },
            enabled = !vm.shutterSoundForced && !state.busy, activeColor = NightCyan,
        )
        if (state.queuePending > 0) {
            HudToggleChip("SAVING ×${state.queuePending}", true, { vm.startQueueService() },
                activeColor = NightCyan, enabled = !state.busy)
        }
        ProbeChip()
    }
}

@Composable
private fun Viewfinder(
    state: CameraEngineState,
    hud: HudOverlayState,
    vm: CameraViewModel,
    settings: () -> Unit,
    onOpenQueue: () -> Unit,
    overlay: @Composable BoxScope.() -> Unit = {},
) {
    val size = state.previewSize
    SideEffect { RecompositionProbe.previewHost++ }
    BoxWithConstraints(
        Modifier.aspectRatio(size.height.toFloat() / size.width)
            .pointerInput(vm) {
                detectTapGestures { p ->
                    if (this.size.width > 0 && this.size.height > 0) vm.tapToFocus(p.x / this.size.width, p.y / this.size.height)
                }
            }
            .pointerInput(vm, state.canZoom) {
                if (state.canZoom) detectTransformGestures { _, _, zoom, _ -> if (zoom != 1f) vm.zoomBy(zoom) }
            }
            .pointerInput(vm, state.focusLoupe.active) {
                // Pass 7 focus loupe: drag pans the punched-in crop.
                if (state.focusLoupe.active) detectDragGestures { change, amount ->
                    if (this.size.width > 0 && this.size.height > 0) {
                        vm.loupePanned(amount.x / this.size.width, amount.y / this.size.height)
                        change.consume()
                    }
                }
            },
    ) {
        CameraSurface(size, vm)
        if (hud.showFocusPeaking || hud.showZebras) AssistLayer(vm)
        if (hud.showGrid) RuleOfThirdsGrid()
        if (hud.showLevel) HorizonLevelOverlay(vm)
        FocusReticleOverlay(state.focusReticle)
        state.faceRect?.let { FaceRectOverlay(it) }
        ShutterBlackout(state.isCapturing)
        if (state.screenFlashActive) {
            // Pass-9 front screen flash (docs §4B): warm emissive fill.
            Box(Modifier.fillMaxSize().background(Color(0xFFFFF4E6)))
        }
        state.focusReticle?.let { reticle ->
            // Pass 7: vertical EV slider beside the tap reticle (hidden in manual exposure).
            Box(
                Modifier.offset(
                    x = (maxWidth * reticle.normX + 20.dp).coerceIn(0.dp, maxOf(0.dp, maxWidth - 48.dp)),
                    y = (maxHeight * reticle.normY - 70.dp).coerceIn(0.dp, maxOf(0.dp, maxHeight - 140.dp)),
                ),
            ) {
                EvReticleSlider(state, vm)
            }
        }
        LiveReadout(state.thermalState, vm, state.deviceOrientationDegrees, Modifier.align(Alignment.TopCenter).padding(top = 6.dp))
        if (state.focusLoupe.active) {
            Text(
                "Focus zoom", color = Color.White, fontSize = 11.sp, fontFamily = FontFamily.Monospace,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 34.dp)
                    .background(HudPill, RoundedCornerShape(6.dp)).padding(horizontal = 8.dp, vertical = 4.dp)
                    .semantics { contentDescription = "Focus zoom active" },
            )
        }
        if (state.queuePending > 0) {
            Text(
                "Saving ×${state.queuePending}", color = Color.White, fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.align(Alignment.TopStart).padding(top = 40.dp, start = 6.dp)
                    .background(HudPill, RoundedCornerShape(6.dp))
                    .clickable { onOpenQueue() }
                    .semantics { contentDescription = "Saving queue, ${state.queuePending} pending" }
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            )
        }
        state.queuePausedReason?.let { reason ->
            Text(
                reason, color = ProAmber, fontSize = 11.sp, fontFamily = FontFamily.Monospace,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 64.dp)
                    .background(HudPill, RoundedCornerShape(6.dp)).padding(horizontal = 8.dp, vertical = 4.dp),
            )
        }
        if (hud.showHistogram) {
            LumaHistogramOverlay(vm, Modifier.align(Alignment.TopEnd).padding(top = 40.dp, end = 6.dp))
        }
        if (state.video.active) {
            RecordingReadout(state, vm, Modifier.align(Alignment.TopStart).padding(top = 40.dp, start = 6.dp))
        }
        val message = state.errorMessage ?: state.statusMessage
        Column(
            Modifier.align(Alignment.BottomCenter).padding(horizontal = 6.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (state.zoom > 1f) {
                Text(String.format(Locale.US, "%.1f×", state.zoom), color = ProAmber, fontSize = 13.sp,
                    modifier = Modifier.background(HudPill, CircleShape).clickable { vm.zoomBy(1f / state.zoom) }.padding(8.dp))
            }
            if (state.captureMode.isVideo && state.thermalState.isThrottled) {
                Text("Thermal guard · ${state.thermalState.statusLabel}", color = ProAmber, fontSize = 12.sp,
                    modifier = Modifier.background(HudPill, RoundedCornerShape(5.dp)).padding(5.dp))
            }
            if (message != null) {
                val denied = message.startsWith("Microphone denied")
                Text(if (denied) "$message · Settings" else message,
                    color = if (state.errorMessage != null) ProRed else Color.White,
                    fontSize = 11.sp, textAlign = TextAlign.Center, fontFamily = FontFamily.Monospace,
                    modifier = Modifier.background(HudPill, RoundedCornerShape(6.dp))
                        .clickable(enabled = denied || !state.ready) { if (denied) settings() else vm.retry() }
                        .padding(horizontal = 8.dp, vertical = 5.dp))
            }
        }
        val progress = when {
            state.countdown > 0 -> "${state.countdown}"
            state.burstProgress.active -> state.burstProgress.phaseLabel
            state.longExposureMs >= 500 -> String.format(Locale.US, "Exposing %.1fs…", state.longExposureMs / 1000f)
            else -> null
        }
        if (progress != null) {
            Column(Modifier.align(Alignment.Center).background(Color.Black.copy(alpha = .8f), RoundedCornerShape(12.dp))
                .padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(progress, color = accent(state.captureMode),
                    fontSize = if (state.countdown > 0) 32.sp else 13.sp, fontWeight = FontWeight.Bold)
                state.longExposureRun?.let { run ->
                    Text(
                        String.format(
                            Locale.US, "frames ${run.frames} · %.1fs/${run.presetSeconds}s · gap %.0fms%s",
                            run.elapsedMs / 1000f, run.largestGapMs,
                            if (run.moved) " · MOVED" else "",
                        ),
                        color = if (run.moved) ProRed else Color.LightGray,
                        fontSize = 11.sp, fontFamily = FontFamily.Monospace,
                    )
                    HudToggleChip("STOP · SAVE", false, vm::stopLongExposure, activeColor = NightCyan)
                }
                if (state.canCancelCapture) HudToggleChip("CANCEL", false, vm::cancelCapture)
            }
        }
        overlay()
    }
}

@Composable
private fun LiveReadout(thermal: ThermalGuardState, vm: CameraViewModel, orientationDegrees: Int, modifier: Modifier) {
    val telemetry by vm.telemetry.collectAsStateWithLifecycle()
    TelemetryStrip(telemetry, thermal, modifier, orientationDegrees)
}

/** Pass-9 blackout pulse (~90 ms) on the capture rising edge (docs §4E). */
@Composable
private fun ShutterBlackout(capturing: Boolean) {
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(capturing) {
        if (capturing) {
            visible = true
            delay(90L)
            visible = false
        }
    }
    if (visible) Box(Modifier.fillMaxSize().background(Color.Black))
}

/**
 * Pass-9 screen-flash brightness (docs §4B): while the engine flag is set,
 * pin the window to full brightness; restore the captured prior value when
 * it clears or this composition leaves. The engine flag is single-owner;
 * process death ends the window with the system default (no stuck state).
 */
@Composable
private fun ScreenFlashBrightness(active: Boolean) {
    val activity = LocalActivity.current ?: return
    var prior by remember { mutableStateOf<Float?>(null) }
    SideEffect {
        val window = activity.window
        if (active) {
            if (prior == null) prior = window.attributes.screenBrightness
            if (window.attributes.screenBrightness != 1.0f) {
                window.attributes = window.attributes.apply { screenBrightness = 1.0f }
            }
        } else if (prior != null) {
            val restore = prior ?: -1f
            window.attributes = window.attributes.apply { screenBrightness = restore }
            prior = null
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            val restore = prior
            if (restore != null) {
                activity.window.attributes = activity.window.attributes.apply { screenBrightness = restore }
            }
        }
    }
}

@Composable
private fun CameraSurface(preview: Size, vm: CameraViewModel) {
    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { context ->
            SurfaceView(context).apply {
                holder.addCallback(object : SurfaceHolder.Callback {
                    private var owner = Any()
                    override fun surfaceCreated(holder: SurfaceHolder) { owner = Any() }
                    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                        vm.onSurfaceReady(owner, holder.surface, width, height)
                    }
                    override fun surfaceDestroyed(holder: SurfaceHolder) = vm.onSurfaceDestroyed(owner)
                })
            }
        },
        update = { view ->
            if (view.tag != preview) {
                view.tag = preview
                view.holder.setFixedSize(preview.width, preview.height)
            }
        },
    )
}

private fun accent(mode: CaptureMode) = when (mode) {
    CaptureMode.NIGHT -> NightCyan
    CaptureMode.AEB -> ProGreen
    CaptureMode.LONG_EXPOSURE -> NightCyan
    CaptureMode.FOCUS_BRACKET, CaptureMode.SHARPEST -> ProAmber
    CaptureMode.VIDEO, CaptureMode.PRO_VIDEO -> ProRed
    else -> ProAmber
}

@Composable
private fun ModeStrip(
    mode: CaptureMode, enabled: Boolean, onMode: (CaptureMode) -> Unit,
    caps: com.m55.camera.engine.LensCapabilities?,
) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterHorizontally)) {
        CaptureMode.entries.forEach { option ->
            // Pass 8: modes a lens cannot run are hidden, never stubbed on.
            if (option == CaptureMode.LONG_EXPOSURE && caps?.longExposureSupported != true) return@forEach
            if (option == CaptureMode.FOCUS_BRACKET && caps?.focusBracketSupported != true) return@forEach
            val active = mode == option
            val color = if (active) accent(option) else if (enabled) Color.LightGray else Color.Gray
            Column(
                Modifier.clickable(enabled = enabled) { onMode(option) }.padding(horizontal = 7.dp, vertical = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(option.label, color = color, fontSize = 11.sp, fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace, maxLines = 1)
                Box(Modifier.size(16.dp, 2.dp).background(if (active) color else Color.Transparent, CircleShape))
            }
        }
    }
}

@Composable
private fun ShutterRow(state: CameraEngineState, vm: CameraViewModel, onOpenReview: () -> Unit) {
    val mode = state.captureMode
    val active = state.video.active
    val accent = accent(mode)
    val canShoot = state.ready && !state.busy && (!mode.isVideo || state.video.format != null)
    val enabled = active || state.countdown > 0 || canShoot
    val action = when {
        active -> "Stop recording"
        state.countdown > 0 -> "Cancel timer"
        mode.isVideo -> "Start recording"
        else -> "Take ${mode.label} photo"
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 25.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        GalleryThumbnail(state.lastSavedMedia, !state.busy, onOpenReview)
        val shutterScale by animateFloatAsState(
            targetValue = if (state.isCapturing) 0.92f else 1f,
            animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium),
            label = "shutterSpring",
        )
        Box(
            Modifier.size(74.dp).scale(shutterScale).clip(CircleShape).border(3.dp, if (enabled) Color.White else Color.DarkGray, CircleShape)
                .semantics { contentDescription = action }.clickable(enabled = enabled, onClick = vm::shutter),
            contentAlignment = Alignment.Center,
        ) {
            when {
                active -> Box(Modifier.size(31.dp).background(ProRed, RoundedCornerShape(6.dp)))
                state.countdown > 0 -> Text("CANCEL", color = ProAmber, fontSize = 12.sp)
                state.busy -> CircularProgressIndicator(Modifier.size(40.dp), color = accent, strokeWidth = 3.dp)
                else -> Box(Modifier.size(58.dp).background(if (enabled) accent else Color.DarkGray, CircleShape))
            }
        }
        Box(
            Modifier.size(54.dp).clip(CircleShape).background(HudPill).border(1.dp, accent, CircleShape)
                .semantics { contentDescription = if (active) "Pause or resume recording" else "Switch lens" }
                .clickable(enabled = active || !state.busy) { if (active) vm.pauseOrResume() else vm.switchLens() },
            contentAlignment = Alignment.Center,
        ) {
            val label = when {
                state.video.stage == RecordingStage.PAUSED -> "RESUME"
                active -> "PAUSE"
                state.activeLens == CameraLens.MAIN -> "REAR"
                else -> "FRONT"
            }
            Text(label, color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
        }
    }
}

@Composable
private fun GalleryThumbnail(media: SavedMediaInfo?, enabled: Boolean, onOpenReview: () -> Unit) {
    val context = LocalContext.current
    var bitmap by remember(media?.uri) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(media?.uri) {
        if (media != null) bitmap = withContext(Dispatchers.IO) {
            runCatching { context.contentResolver.loadThumbnail(media.uri, Size(160, 160), null) }.getOrNull()
        }
    }
    Box(Modifier.size(54.dp).clip(RoundedCornerShape(10.dp)).background(HudPill)
        .clickable(enabled = enabled && media != null) {
            if (media != null) onOpenReview()
        }, contentAlignment = Alignment.Center) {
        val thumbnail = bitmap
        if (thumbnail != null) {
            Image(thumbnail.asImageBitmap(), "Last capture", Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        } else Text("LAST", color = Color.LightGray, fontSize = 11.sp)
        if (media?.mimeType == "video/mp4") Text("▶", color = Color.White, fontSize = 20.sp)
    }
}

/**
 * Pass 7: vertical EV slider beside the tap reticle. Hidden when AE is off
 * (manual exposure). Collects manual controls locally so dragging it does
 * not recompose the preview host; commits are throttled to 60 Hz.
 */
@Composable
private fun EvReticleSlider(state: CameraEngineState, vm: CameraViewModel) {
    val caps = state.capabilities ?: return
    val controls by vm.manualControls.collectAsStateWithLifecycle()
    if (controls.isManualExposure) return
    val minEv = caps.evRange.lower
    val maxEv = caps.evRange.upper
    if (maxEv <= minEv) return
    val fraction = (controls.evIndex - minEv).toFloat() / (maxEv - minEv).toFloat()
    var localFraction by remember { mutableFloatStateOf(fraction) }
    LaunchedEffect(fraction) { localFraction = fraction }
    var lastSentMs by remember { mutableLongStateOf(0L) }
    val zeroFraction = -minEv.toFloat() / (maxEv - minEv).toFloat()
    Box(
        Modifier.size(28.dp, 140.dp)
            .semantics {
                contentDescription = "Exposure compensation ${controls.evIndex * caps.evStep} EV"
            }
            .pointerInput(caps) {
                detectVerticalDragGestures { change, amount ->
                    change.consume()
                    localFraction = (localFraction - amount / size.height).coerceIn(0f, 1f)
                    val now = SystemClock.uptimeMillis()
                    if (now - lastSentMs >= 16L) {
                        lastSentMs = now
                        vm.setEvIndex(
                            (minEv + (localFraction * (maxEv - minEv)).roundToInt()).coerceIn(minEv, maxEv),
                        )
                    }
                }
            },
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val cx = size.width / 2f
            val top = 6.dp.toPx()
            val bottom = size.height - 6.dp.toPx()
            drawLine(
                Color.White.copy(alpha = 0.6f), Offset(cx, top), Offset(cx, bottom),
                strokeWidth = 3.dp.toPx(), cap = StrokeCap.Round,
            )
            val zeroY = top + zeroFraction * (bottom - top)
            drawLine(
                ProAmber, Offset(cx - 7.dp.toPx(), zeroY), Offset(cx + 7.dp.toPx(), zeroY),
                strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round,
            )
            val thumbY = top + localFraction * (bottom - top)
            drawCircle(ProAmber, radius = 6.dp.toPx(), center = Offset(cx, thumbY))
            drawCircle(Color.White, radius = 2.5.dp.toPx(), center = Offset(cx, thumbY))
        }
    }
}

/** Pass 7 colour-look picker + `.cube` import (system picker, private copy). */
@Composable
private fun androidx.compose.foundation.layout.RowScope.LookChips(state: CameraEngineState, vm: CameraViewModel) {
    val context = LocalContext.current
    var customNames by remember { mutableStateOf(vm.customLooks()) }
    var importError by remember { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val name = runCatching {
                context.contentResolver.query(
                    uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null,
                )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
            }.getOrNull() ?: "custom.cube"
            Thread {
                val error = runCatching {
                    context.contentResolver.openInputStream(uri)?.use { vm.importCube(name, it) }
                        ?: "Cannot open file"
                }.getOrElse { it.message ?: "Import failed" }
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    importError = error
                    customNames = vm.customLooks()
                }
            }.start()
        }
    }
    ColorLook.entries.forEach { look ->
        HudToggleChip(
            look.label.uppercase(Locale.US), state.customLookName == null && state.colorLook == look,
            { vm.setColorLook(look) }, enabled = !state.busy, activeColor = NightCyan,
        )
    }
    customNames.forEach { name ->
        HudToggleChip(
            name.removeSuffix(".cube").uppercase(Locale.US), state.customLookName == name,
            { vm.setCustomLook(name) }, enabled = !state.busy, activeColor = NightCyan,
        )
    }
    HudToggleChip("IMPORT .CUBE", false, { picker.launch(arrayOf("*/*")) }, enabled = !state.busy)
    importError?.let { error ->
        Text(
            error, color = ProRed, fontSize = 10.sp, fontFamily = FontFamily.Monospace,
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp),
        )
    }
}

/** Snapshot of the plain-variant recomposition counters; tap to refresh. */
@Composable
private fun androidx.compose.foundation.layout.RowScope.ProbeChip() {
    var tick by remember { mutableIntStateOf(0) }
    val refresh = tick
    Text(
        "DBG R${RecompositionProbe.root} P${RecompositionProbe.previewHost} D${RecompositionProbe.dialDraws}",
        color = Color.Gray, fontSize = 9.sp, fontFamily = FontFamily.Monospace,
        modifier = Modifier.clickable { tick++ }
            .semantics { contentDescription = "Recomposition counters, refresh $refresh" }
            .padding(horizontal = 4.dp, vertical = 6.dp),
    )
}

/** Pending/failed durable jobs with Retry/Delete (never silently deleted). */
@Composable
private fun QueueJobsDialog(vm: CameraViewModel, onDismiss: () -> Unit) {
    val queue by vm.queueState.collectAsStateWithLifecycle()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Saving queue", fontFamily = FontFamily.Monospace) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (queue.pending.isEmpty()) {
                    Text("No jobs waiting.", color = Color.LightGray, fontSize = 13.sp)
                }
                queue.pending.forEach { job ->
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                "${job.kindLabel} · ${job.state.name} · try ${job.attempts}",
                                color = Color.White, fontSize = 13.sp, fontFamily = FontFamily.Monospace,
                            )
                            Text(job.outputBase, color = Color.Gray, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                            job.lastError?.let { error ->
                                Text(error, color = ProRed, fontSize = 11.sp)
                            }
                        }
                        if (job.state == JobState.FAILED) {
                            TextButton(onClick = { vm.retryQueueJob(job.jobId) }) { Text("Retry") }
                            TextButton(onClick = { vm.deleteQueueJob(job.jobId) }) { Text("Delete") }
                        }
                    }
                }
                queue.pausedReason?.let { reason ->
                    Text(reason, color = ProAmber, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
                }
                if (queue.serviceBlocked) {
                    Text(
                        "Background saving paused (service timeout). Reopening the app resumes.",
                        color = ProAmber, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp),
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

@Composable
private fun PermissionDeniedScreen(onRequestPermission: () -> Unit, onOpenSettings: () -> Unit) {
    Column(Modifier.fillMaxSize().background(Color.Black).safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Text("Camera access required", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(12.dp))
        Text("Allow camera access to take photos and record video. The microphone is optional and off until you enable it.",
            color = Color.LightGray, fontSize = 14.sp, textAlign = TextAlign.Center)
        Spacer(Modifier.height(20.dp))
        Button(onClick = onRequestPermission) { Text("Allow camera") }
        Spacer(Modifier.height(10.dp))
        HudToggleChip("Open app settings", false, onOpenSettings)
    }
}
