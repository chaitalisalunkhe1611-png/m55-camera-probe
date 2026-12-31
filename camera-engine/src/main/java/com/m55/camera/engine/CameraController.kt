package com.m55.camera.engine

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.Rect
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.DngCreator
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import com.m55.camera.night.LongExposureProcessor
import com.m55.camera.night.PreviewAnalyzer
import com.m55.camera.night.SharpnessScorer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executor
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * One serialized owner for lifecycle, surfaces, Camera2 callbacks, acquired images and recorder.
 * No waits on the main thread or blocking locks across callbacks. Only complete, detached
 * captures cross into the save worker; it has no access to camera resources.
 */
class CameraController(private val appContext: Context) {
    private val preferences = CameraPreferences(appContext)
    private val engine = MutableStateFlow(preferences.initial())
    private val manual = MutableStateFlow(ManualControlsState())
    private val live = MutableStateFlow(LiveTelemetry())
    private val analysis = MutableStateFlow(PreviewAnalysisState())
    private val meter = MutableStateFlow(RecordingMeter())
    val engineState = engine.asStateFlow()
    val manualControls = manual.asStateFlow()
    val telemetry = live.asStateFlow()
    val previewAnalysis = analysis.asStateFlow()
    val recordingMeter = meter.asStateFlow()
    private var state: CameraEngineState
        get() = engine.value
        set(value) { preferences.changed(engine.value, value); engine.value = value }

    private val thread = HandlerThread("M55Camera").apply { start() }
    private val handler = Handler(thread.looper)
    private val saves = Executors.newSingleThreadExecutor { Thread(it, "M55Save") }
    @Volatile private var released = false
    // Late platform opens must still be closed if the Activity is already destroyed.
    private val executor = Executor { work ->
        if (released || !handler.post(work)) appContext.mainExecutor.execute(work)
    }
    private val connection = CameraConnection(appContext, handler, executor, ::reconcile, ::cameraLost)
    private val thermalGuard = ThermalGuard(appContext, ::onThermal)
    private val analyzer = PreviewAnalyzer()
    private var flags = AnalysisFlags()
    private var noAnalysis = false
    private var lastAnalysis = 0L
    private var lastTelemetry = 0L
    private var resumed = false
    private var retries = 0
    private var retryBlocked = false
    private var preview: Preview? = null
    private var requests: CameraRequests? = null
    private var outputs: SessionOutputs? = null
    private var draining: SessionOutputs? = null
    private var acquiring: StillCapture? = null
    private var recorder: VideoRecorder? = null
    private var orientation = 0
    private var videoOrientation = 0
    // Pass 9 deferred-capture gates + face tracking (docs §4C); all mutated
    // only on the camera HandlerThread like every other field here.
    private val precapture = PrecaptureCoordinator()
    private val screenFlashGate = ScreenFlashCoordinator()
    private val faceTracker = FaceAeTracker()
    private var lastFaceMs = 0L
    private var focusSequence = 0L
    private var controlsQueued = false

    // Pass 7: durable Night/AEB queue + focus loupe (design doc §4/§3E).
    private val queue = DurableJobQueue(
        appContext,
        { thermalGuard.refresh() },
        onCommitted = { post { state = state.copy(statusMessage = "Captured · saving in background") } },
        onPublished = { m -> post {
            state = state.copy(
                lastSavedMedia = manifestMainMedia(m) ?: state.lastSavedMedia,
                statusMessage = if (m.kind == QueueKind.NIGHT) "Saved Night ${m.frames.size}F · DNG + JPG"
                    else "Saved AEB · HDR ready",
            )
        } },
        onUiChanged = { ui -> post {
            state = state.copy(queuePending = ui.pendingCount, queuePausedReason = ui.pausedReason)
        } },
    )
    val queueState = queue.uiState
    var queueServiceStarter: (() -> Unit)? = null
        set(value) {
            field = value
            queue.serviceStarter = value
        }
    private var loupeController: FocusLoupeController? = null
    private val loupeRestoreTask = Runnable {
        val loupe = loupeController
        if (loupe != null && loupe.dueForRestore(SystemClock.uptimeMillis())) {
            loupe.restore()
            state = state.copy(focusLoupe = FocusLoupeState())
            refreshPreview()
        }
    }

    // ---------------------------------------------------------- pass 8 state
    private val flagshipStores = FlagshipStores(appContext.noBackupFilesDir)
    private val gyroGate = GyroMovementGate()
    private val _sharpestJobs = MutableStateFlow<List<FlagshipStores.SharpestJob>>(emptyList())
    val sharpestJobs = _sharpestJobs.asStateFlow()
    private var leAccumulator: LongExposureProcessor? = null
    private var leRun: LeRun? = null
    private var bracketMachine: FocusBracketMachine? = null
    private var bracketSession: BracketSession? = null
    private var bracketSeq = 0
    private var bracketRequest: CaptureRequest? = null
    private var bracketStillRequest: CaptureRequest? = null
    private var pendingStill: PendingBracketStill? = null
    private var sharpestSession: SharpestSession? = null

    private class LeRun(
        val token: Any,
        val presetSeconds: Int,
        val trails: Boolean,
        val saveDng: Boolean,
        val startElapsedNs: Long,
        val orientation: Int,
        val exposureNs: Long,
        val iso: Int,
    ) {
        var frames: Int = 0
        var lastTsNs: Long? = null
        var lastExposureNs: Long = exposureNs
        var largestGapNs: Long = 0L
        var firstResult: TotalCaptureResult? = null
        var noiseProfileSent: Boolean = false
    }

    private class BracketSession(
        val token: Any,
        val jobId: String,
        val dir: File,
        val createdMs: Long,
        val steps: List<Float>,
        val savedManual: ManualControlsState,
        val savedZoom: Float,
    ) {
        val savedFrames: MutableList<String> = mutableListOf()
    }

    private class PendingBracketStill(val step: Int, val startedMs: Long) {
        var distance: Float? = null
        var distanceResolved: Boolean = false
        var saved: Boolean = false
        var failed: Boolean = false
        var fileName: String? = null
    }

    private class SharpestSession(
        val token: Any,
        val jobId: String,
        val dir: File,
        val createdMs: Long,
    ) {
        var arrived: Int = 0
        val frames: MutableList<String> = mutableListOf()
    }

    private val bracketTick = object : Runnable {
        override fun run() {
            if (released) return
            val machine = bracketMachine
            if (machine != null) {
                val now = SystemClock.elapsedRealtime()
                val pend = pendingStill
                if (pend != null && !pend.distanceResolved && now - pend.startedMs > 5_000L) {
                    pend.distanceResolved = true
                    if (!pend.saved) {
                        pend.saved = true
                        pend.failed = true
                    }
                    checkBracketStillComplete()
                } else if (pend == null && machine.phase == FocusBracketMachine.Phase.WAITING) {
                    machine.onTick(now)?.let { handleBracketAction(it) }
                }
                if (bracketMachine != null) handler.postDelayed(this, 100L)
            }
        }
    }

    private data class Preview(val owner: Any, val surface: Surface, val size: Size)

    init {
        DurableQueues.active = queue
        queue.recover()
        saves.execute {
            val latest = runCatching { MediaStoreSaver.latest(appContext) }.getOrNull()
            post {
                if (state.lastSavedMedia == null && latest != null) state = state.copy(lastSavedMedia = latest)
            }
        }
        saves.execute {
            runCatching {
                flagshipStores.sweepUncommittedBrackets()
                flagshipStores.sweepUncommittedSharpest()
                flagshipStores.pruneSharpest(System.currentTimeMillis())
            }.onFailure { Log.w(DeviceProfile.LOG_TAG, "Pass-8 spool sweep failed", it) }
            refreshSharpestJobs()
        }
    }

    private fun refreshSharpestJobs() {
        _sharpestJobs.value = runCatching { flagshipStores.listSharpest() }.getOrDefault(emptyList())
    }

    private fun post(block: () -> Unit) {
        if (!released) handler.post {
            if (!released) block()
        }
    }

    fun start() = post {
        if (resumed) return@post
        resumed = true
        resetRetry()
        thermalGuard.start(executor)
        thermalTick.run()
        queue.setForeground(true)
        reconcile()
    }

    fun stop() = post { suspendCamera() }

    private fun suspendCamera() {
        resumed = false
        restoreLoupe()
        queue.setForeground(false)
        resetRetry()
        handler.removeCallbacks(thermalTick)
        thermalGuard.stop()
        closeDevice()
        state = state.copy(video = state.video.copy(torch = false))
    }

    fun release() = post {
        suspendCamera()
        preview = null
        released = true
        // Already paired photos are allowed to finish and publish, even after Activity destruction.
        queue.close()
        saves.shutdown()
        thread.quitSafely()
    }

    fun onPreviewSurfaceReady(owner: Any, surface: Surface, width: Int, height: Int) = post {
        if (!surface.isValid || width <= 0 || height <= 0) return@post
        val next = Preview(owner, surface, Size(width, height))
        if (preview == next) return@post
        if (preview != null) {
            if (state.video.stage != RecordingStage.IDLE) closeDevice() else retireSession()
        }
        preview = next
        resetRetry()
        reconcile()
    }

    fun onPreviewSurfaceDestroyed(owner: Any) = post {
        if (preview?.owner !== owner) return@post
        preview = null
        closeDevice()
    }

    fun updateDeviceOrientation(degrees: Int) = post {
        orientation = degrees
        if (degrees >= 0) {
            val snapped = ((degrees % 360) + 360) % 360
            if (snapped != state.deviceOrientationDegrees) {
                state = state.copy(deviceOrientationDegrees = snapped)
            }
        }
    }

    fun retry() = post {
        if (state.busy) return@post
        resetRetry()
        state = state.copy(errorMessage = null)
        reconcile()
    }

    private val retryTask = Runnable {
        retryBlocked = false
        reconcile()
    }

    private fun resetRetry() {
        handler.removeCallbacks(retryTask)
        retryBlocked = false
        retries = 0
    }

    private fun cameraLost(message: String) {
        if (released) return
        Log.w(DeviceProfile.LOG_TAG, message)
        closeDevice()
        if (!resumed) return
        retryBlocked = true
        handler.removeCallbacks(retryTask)
        if (retries < 3) {
            state = state.copy(errorMessage = "$message · retrying")
            handler.postDelayed(retryTask, 500L shl retries++)
        } else {
            state = state.copy(errorMessage = "$message · tap to retry")
        }
    }

    private fun loadLens(): CameraRequests {
        requests?.let { return it }
        val lens = state.activeLens
        val chars = connection.manager.getCameraCharacteristics(lens.cameraId)
        val caps = LensCapabilities.fromCharacteristics(lens.cameraId, lens, chars)
        val format = if (caps.rawSize == null) CaptureFormat.JPEG else state.captureFormat
        state = state.copy(capabilities = caps, captureFormat = format)
        return CameraRequests(caps, chars).also { requests = it }
    }

    private fun syncProfile(r: CameraRequests) {
        var mode = state.captureMode
        if (mode == CaptureMode.FOCUS_BRACKET && !r.caps.focusBracketSupported) {
            mode = CaptureMode.PHOTO
            state = state.copy(captureMode = mode,
                statusMessage = "Focus Bracketing unavailable on this lens")
        } else if (mode == CaptureMode.LONG_EXPOSURE && !r.caps.longExposureSupported) {
            mode = CaptureMode.PHOTO
            state = state.copy(captureMode = mode,
                statusMessage = "Long Exposure unavailable on this lens")
        }
        var video = state.video
        if (mode.isVideo && video.formats.isEmpty()) {
            val formats = runCatching { VideoProfiles.query(r.chars, r.caps) }
                .onFailure { Log.e(DeviceProfile.LOG_TAG, "Encoder discovery failed", it) }
                .getOrDefault(emptyList())
            video = preferences.selected(video.copy(formats = formats, format = formats.firstOrNull()))
        }
        val size = if (mode.isVideo) r.caps.videoPreviewSize ?: r.caps.previewSize else r.caps.previewSize
        state = state.copy(video = video, previewSize = size)
        loupeController = FocusLoupeController(r.caps.activeArray.width, size.width, r.caps.zoomMax)
        if (state.focusLoupe.active) state = state.copy(focusLoupe = FocusLoupeState())
        manual.value = manual.value.limited(r.caps, mode, video.format?.quality)
        if (mode.isVideo && video.format == null) {
            state = state.copy(errorMessage = "No verified recorder format on this lens")
        }
    }

    /** The only route to an open or configure. Wait for the actual fixed-size surfaceChanged. */
    private fun reconcile() {
        if (released || !resumed || retryBlocked || draining != null || outputs != null) return
        if (state.video.stage == RecordingStage.STOPPING) finishRecorder(save = true)
        try {
            val r = loadLens()
            syncProfile(r)
            val target = preview ?: return
            if (!target.surface.isValid || target.size != state.previewSize) return
            val device = connection.ensureOpen(state.activeLens) ?: return
            if (state.video.stage == RecordingStage.PREPARING && recorder == null) {
                if (!prepareRecorder(r)) return
            }
            configure(device, target.surface, r)
        } catch (failure: Throwable) {
            Log.e(DeviceProfile.LOG_TAG, "Camera setup failed", failure)
            cameraLost(failure.message ?: "Camera setup failed")
        }
    }

    private fun configure(device: CameraDevice, surface: Surface, r: CameraRequests) {
        val video = state.captureMode.isVideo
        val analysisSize = when {
            noAnalysis -> null
            !video -> r.caps.analysisSize
            state.video.format?.analysisSupported == true -> r.caps.videoAnalysisSize
            else -> null
        }
        val target = SessionOutputs(surface, video, recorder?.surface, analysisSize)
        outputs = target
        try {
            val streams = target.build(r.caps, handler) { reader -> imageAvailable(target, reader) }
            val config = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, streams, executor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (released || target !== outputs || device !== connection.device || !resumed) {
                            runCatching { session.close() }
                            return
                        }
                        target.session = session
                        if (!surface.isValid) {
                            closeDevice()
                            return
                        }
                        if (!repeatPreview(target)) return
                        if (target.movie != null) startRecorder()
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        runCatching { session.close() }
                        if (target === outputs) configurationFailed(target, "Stream combination rejected")
                    }

                    override fun onClosed(session: CameraCaptureSession) {
                        if (target === draining) {
                            draining = null
                            target.closeReaders()
                            reconcile()
                        } else if (target === outputs && target.session === session) {
                            cameraLost("Preview session closed")
                        }
                    }
                },
            )
            if (video) state.video.format?.quality?.let { q ->
                val params = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                params.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(q.fps, q.fps))
                config.sessionParameters = params.build()
            }
            device.createCaptureSession(config)
            handler.postDelayed({
                if (target === outputs && !state.ready) cameraLost("Preview timed out")
            }, 8_000L)
        } catch (failure: Throwable) {
            Log.w(DeviceProfile.LOG_TAG, "Cannot configure camera", failure)
            configurationFailed(target, "Session configuration failed")
        }
    }

    private fun configurationFailed(target: SessionOutputs, message: String) {
        if (target !== outputs) return
        val fallback = target.analysisSize != null && !state.video.active
        if (target.session == null) {
            outputs = null
            target.closeReaders()
        } else retireSession()
        when {
            fallback -> {
                noAnalysis = true
                state = state.copy(statusMessage = "Preview analysis unavailable for this stream set")
                reconcile()
            }
            recorder != null -> recorderFailed(message)
            else -> cameraLost(message)
        }
    }

    private fun detachRequests() {
        stopFlagshipForTeardown()
        focusSequence++
        handler.removeCallbacks(countdownTick)
        cancelDeferredCaptureGates()
        val shot = acquiring
        acquiring = null
        if (shot != null) {
            handler.removeCallbacksAndMessages(shot)
            shot.close()
            clearCapture()
        }
        state = state.copy(ready = false, countdown = 0, analysisAvailable = false, focusReticle = null,
            screenFlashActive = false, faceRect = null)
        analysis.value = PreviewAnalysisState()
    }

    /** No new surface set is installed until the previous session drains. */
    private fun retireSession() {
        detachRequests()
        val old = outputs ?: return
        outputs = null
        if (old.session == null) {
            // Camera2 has no cancel-configure API. Invalidate the device and any late callbacks.
            connection.close()
            old.closeReaders()
            return
        }
        draining = old
        old.stop()
        handler.postDelayed({
            if (draining === old) {
                Log.w(DeviceProfile.LOG_TAG, "Session drain timed out; reopening device")
                connection.close()
                draining = null
                old.closeReaders()
                reconcile()
            }
        }, 2_500L)
    }

    /** Pause, loss and destruction must not depend on a callback from an abandoned surface. */
    private fun closeDevice(saveVideo: Boolean = true) {
        detachRequests()
        val current = outputs
        outputs = null
        current?.stop()
        connection.close()
        current?.closeReaders()
        draining?.closeReaders()
        draining = null
        if (recorder != null || state.video.stage != RecordingStage.IDLE) finishRecorder(saveVideo)
        live.value = LiveTelemetry()
    }

    private fun buildLiveRequest(target: SessionOutputs, trigger: Int? = null): CaptureRequest {
        val device = checkNotNull(connection.device)
        val template = if (target.video) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW
        val b = device.createCaptureRequest(template)
        b.addTarget(target.preview)
        target.movie?.let { b.addTarget(it) }
        val req = checkNotNull(requests)
        if (leRun != null && leAccumulator != null) {
            // Pass 8A: repeating RAW stream into the native accumulator.
            target.raw?.let { b.addTarget(it.surface) }
            applyLongExposureSettings(b, req)
        } else {
            if (flags.enabled) target.analysis?.let { b.addTarget(it.surface) }
            // Pass-9 face-AE region (docs §4C): tracker-gated; null on
            // SM-M556B where CONTROL_MAX_REGIONS_AE == 0 on both lenses.
            val faceRegion = faceTracker.aeRegionSensor(
                maxAeRegions = req.caps.maxAeRegions,
                manualExposure = manual.value.isManualExposure,
                nowMs = SystemClock.elapsedRealtime(),
                active = req.caps.activeArray,
            )?.let {
                MeteringRectangle(
                    Rect(it.left, it.top, it.right, it.bottom),
                    MeteringRectangle.METERING_WEIGHT_MAX - 1,
                )
            }
            req.apply(b, state, manual.value, trigger = trigger, faceAeRegion = faceRegion)
        }
        return b.build()
    }

    private fun repeatPreview(target: SessionOutputs): Boolean {
        val session = target.session ?: return false
        return try {
            session.setRepeatingRequest(buildLiveRequest(target), previewCallback, handler)
            true
        } catch (failure: Throwable) {
            Log.e(DeviceProfile.LOG_TAG, "Repeating request rejected", failure)
            configurationFailed(target, "Preview request rejected")
            false
        }
    }

    private val previewCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            val target = outputs ?: return
            if (target.session !== session) return
            if (!state.ready) {
                resetRetry()
                state = state.copy(ready = true, analysisAvailable = target.analysis != null,
                    errorMessage = state.errorMessage?.takeUnless { it.endsWith("· retrying") })
            }
            val now = SystemClock.elapsedRealtime()
            requests?.observe(result, now - lastTelemetry >= 220L)?.let {
                lastTelemetry = now
                live.value = it
            }
            if (leRun != null) onLeResult(result)
            val machine = bracketMachine
            if (machine != null && request === bracketRequest) {
                machine.onResult(
                    bracketSeq,
                    result[CaptureResult.LENS_FOCUS_DISTANCE],
                    result[CaptureResult.LENS_STATE],
                    now,
                )?.let { handleBracketAction(it) }
            }
            val pend = pendingStill
            if (pend != null && request === bracketStillRequest) {
                pend.distance = result[CaptureResult.LENS_FOCUS_DISTANCE]
                pend.distanceResolved = true
                checkBracketStillComplete()
            }
            // Pass-9 precapture completion (docs §4C): this callback is the
            // preview callback, already guarded by session identity above.
            val tag = request.tag as? Int
            if (tag != null && tag >= PrecaptureCoordinator.TOKEN_BASE && precapture.isAwaiting) {
                when (result[CaptureResult.CONTROL_AE_STATE]) {
                    CameraMetadata.CONTROL_AE_STATE_CONVERGED,
                    CameraMetadata.CONTROL_AE_STATE_LOCKED,
                    CameraMetadata.CONTROL_AE_STATE_FLASH_REQUIRED,
                    -> if (precapture.consume(tag)) {
                        handler.removeCallbacks(precaptureTimeout)
                        takeStill(skipDeferredGates = true)
                    }
                }
            }
            if (now - lastFaceMs >= 220L) {
                lastFaceMs = now
                updateFaceRect(result)
            }
        }

        override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
            val target = outputs ?: return
            if (session === target.session && failure.reason != CaptureFailure.REASON_FLUSHED) {
                configurationFailed(target, "Preview frame failed")
            }
        }
    }

    private fun refreshPreview() {
        if (controlsQueued) return
        controlsQueued = true
        handler.postDelayed({
            controlsQueued = false
            outputs?.takeIf { it.session != null && acquiring == null }?.let { repeatPreview(it) }
        }, 16L)
    }

    fun setAnalysisFlags(value: AnalysisFlags) = post {
        val targetChanged = value.enabled != flags.enabled
        flags = value
        analysis.value = PreviewAnalysisState()
        if (targetChanged) refreshPreview()
    }

    fun copyMaskTo(bitmap: Bitmap) = analyzer.copyMaskTo(bitmap)

    private fun imageAvailable(target: SessionOutputs, reader: ImageReader) {
        // All reader acquisition, copying and closure (including on teardown) use this queue.
        if (outputs !== target) return
        val yuv = reader === target.analysis
        val shot = acquiring
        try {
            val image = if (yuv) reader.acquireLatestImage() else reader.acquireNextImage()
            image?.use {
                when {
                    yuv -> analyze(it)
                    leRun != null && reader === target.raw -> onLeImage(it)
                    pendingStill != null && reader === target.jpeg -> onBracketStillImage(it)
                    sharpestSession != null && reader === target.jpeg -> onSharpestImage(it)
                    else -> shot?.image(it)
                }
            } ?: return
            if (!yuv && shot != null) checkCapture(shot)
        } catch (failure: Throwable) {
            Log.e(DeviceProfile.LOG_TAG, "Image acquisition failed", failure)
            if (yuv) {
                flags = AnalysisFlags()
                analysis.value = PreviewAnalysisState()
                state = state.copy(analysisAvailable = false, statusMessage = "Analysis paused")
                refreshPreview()
            } else if (leRun != null) {
                Log.e(DeviceProfile.LOG_TAG, "Long Exposure frame failed", failure)
                finishLongExposure(save = false, message = "Long Exposure frame failed")
            } else if (bracketMachine != null) {
                Log.e(DeviceProfile.LOG_TAG, "Bracket still failed", failure)
                bracketMachine?.onCancel()?.let { handleBracketAction(it) }
            } else if (sharpestSession != null) {
                Log.e(DeviceProfile.LOG_TAG, "Sharpest frame failed", failure)
                cancelSharpest()
                state = state.copy(errorMessage = "Sharpest capture failed")
            } else if (shot != null) abortCapture(shot, "Failed to read image")
        }
    }

    private fun analyze(image: Image) {
        val caps = requests?.caps ?: return
        val now = SystemClock.elapsedRealtime()
        if (!flags.enabled || state.isCapturing || now - lastAnalysis < 100L) return
        lastAnalysis = now
        val bins = analyzer.analyze(image, caps.sensorOrientation, caps.lens == CameraLens.FRONT,
            flags.histogram, flags.peaking, flags.zebras)
        analysis.value = PreviewAnalysisState(bins, flags.peaking || flags.zebras, now)
    }

    companion object {
        const val MASK_WIDTH = PreviewAnalyzer.WIDTH
        const val MASK_HEIGHT = PreviewAnalyzer.HEIGHT
    }

    // All UI actions re-check state *on the camera queue*, not against a stale UI snapshot.
    fun switchLens() = post {
        if (state.busy) return@post
        val next = if (state.activeLens == CameraLens.MAIN) CameraLens.FRONT else CameraLens.MAIN
        closeDevice()
        resetRetry()
        requests = null
        noAnalysis = false
        manual.value = ManualControlsState()
        state = state.copy(
            activeLens = next, capabilities = null, zoom = 1f, focusLoupe = FocusLoupeState(), errorMessage = null,
            statusMessage = next.label, video = VideoState(microphone = state.video.microphone),
        )
        reconcile()
    }

    fun setCaptureMode(mode: CaptureMode) = post {
        if (state.busy || state.captureMode == mode) return@post
        val caps = requests?.caps
        if (mode == CaptureMode.FOCUS_BRACKET && caps != null && !caps.focusBracketSupported) {
            state = state.copy(errorMessage = "Focus Bracketing unavailable on this lens")
            return@post
        }
        if (mode == CaptureMode.LONG_EXPOSURE && caps != null && !caps.longExposureSupported) {
            state = state.copy(errorMessage = "Long Exposure unavailable on this lens")
            return@post
        }
        changeMode(mode, state.captureFormat, manual.value, mode.label)
        if (mode == CaptureMode.LONG_EXPOSURE && state.timerSeconds == 0) {
            state = state.copy(timerSeconds = 2)
        }
    }

    fun applyPreset(name: String, mode: CaptureMode, format: CaptureFormat, controls: ManualControlsState) = post {
        if (!state.busy) changeMode(mode, format, controls, "Preset · $name")
    }

    private fun changeMode(mode: CaptureMode, format: CaptureFormat, controls: ManualControlsState, message: String) {
        val previous = state.captureMode
        val rebuild = previous.isVideo != mode.isVideo || (previous.isVideo && previous != mode)
        if (rebuild) {
            retireSession()
            noAnalysis = false
        }
        resetRetry()
        handler.removeCallbacks(loupeRestoreTask)
        loupeController?.restore()
        requests?.clearRegion()
        focusSequence++
        state = state.copy(captureMode = mode, captureFormat = format, statusMessage = message,
            errorMessage = null, focusReticle = null, focusLoupe = FocusLoupeState(), zoom = 1f,
            video = state.video.copy(torch = false, bitrate = if (mode == CaptureMode.VIDEO) Bitrate.STANDARD else state.video.bitrate))
        manual.value = if (!mode.hasManualControls || (mode.isVideo != previous.isVideo)) ManualControlsState() else controls
        requests?.let {
            syncProfile(it)
            it.lockFocus(manual.value.aeAfLocked)
        }
        if (outputs == null) reconcile() else refreshPreview()
    }

    fun toggleNightFrameCount() = post {
        if (!state.busy) state = state.copy(nightFrameCount = if (state.nightFrameCount == 8) 6 else 8)
    }
    fun toggleLocalToneMapping() = post {
        if (!state.busy) state = state.copy(localToneMappingEnabled = !state.localToneMappingEnabled)
    }
    fun toggleCaptureFormat() = post {
        if (state.busy || state.captureMode != CaptureMode.PHOTO || requests?.caps?.rawSize == null) return@post
        val format = if (state.captureFormat == CaptureFormat.JPEG) CaptureFormat.RAW_AND_JPEG else CaptureFormat.JPEG
        state = state.copy(captureFormat = format, zoom = 1f)
        refreshPreview()
    }
    fun setAperture(value: Float) = post {
        if (!state.busy && value.isFinite()) state = state.copy(portrait = state.portrait.copy(aperture = value.coerceIn(1.4f, 8f)))
    }
    fun toggleOriginal() = post {
        if (!state.busy) state = state.copy(portrait = state.portrait.copy(saveOriginal = !state.portrait.saveOriginal))
    }
    fun zoomBy(factor: Float) = post {
        val caps = requests?.caps ?: return@post
        if (state.canZoom && state.ready && !state.isCapturing && factor.isFinite() && factor > 0f) {
            val ratio = (state.zoom * factor).coerceIn(1f, caps.zoomMax)
            if (ratio != state.zoom) {
                requests?.clearRegion()
                state = state.copy(zoom = ratio, focusReticle = null)
                refreshPreview()
            }
        }
    }

    fun updateManualControls(transform: (ManualControlsState) -> ManualControlsState) = post {
        val r = requests ?: return@post
        if (!state.captureMode.hasManualControls || state.isCapturing) return@post
        val next = transform(manual.value).limited(r.caps, state.captureMode, state.video.format?.quality)
        if (next.aeAfLocked != manual.value.aeAfLocked) {
            r.lockFocus(next.aeAfLocked)
            state = state.copy(focusReticle = state.focusReticle?.copy(locked = next.aeAfLocked))
        }
        manual.value = next
        refreshPreview()
    }

    fun toggleAeAfLock() = updateManualControls { it.copy(aeAfLocked = !it.aeAfLocked) }

    fun tapToFocus(x: Float, y: Float) = post {
        val r = requests ?: return@post
        val target = outputs ?: return@post
        if (!state.ready || state.isCapturing || !x.isFinite() || !y.isFinite()) return@post
        val u = x.coerceIn(0f, 1f)
        val v = y.coerceIn(0f, 1f)
        r.meterAt(u, v, visibleRectForTap(r.caps))
        faceTracker.onManualTap(SystemClock.elapsedRealtime())
        manual.value = manual.value.copy(focusDistance = null, aeAfLocked = false)
        r.lockFocus(false)
        val sequence = ++focusSequence
        state = state.copy(focusReticle = FocusReticleState(u, v, false, SystemClock.elapsedRealtime()))
        if (r.caps.hasAutoFocus) triggerFocus(target, CameraMetadata.CONTROL_AF_TRIGGER_START)
        refreshPreview()
        handler.postDelayed({
            if (sequence == focusSequence && outputs === target && !manual.value.aeAfLocked) {
                if (r.caps.hasAutoFocus && manual.value.focusDistance == null && acquiring == null) {
                    triggerFocus(target, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
                }
                r.clearRegion()
                state = state.copy(focusReticle = null)
                refreshPreview()
            }
        }, 2_500L)
    }

    private fun triggerFocus(target: SessionOutputs, trigger: Int) {
        runCatching { target.session?.capture(buildLiveRequest(target, trigger), null, handler) }
            .onFailure { Log.w(DeviceProfile.LOG_TAG, "AF trigger failed", it) }
    }

    // ------------------------------------------------------------ pass 7: loupe, looks, queue

    /** Visible sensor field for tap metering: loupe crop while active, else zoom crop. */
    private fun visibleRectForTap(caps: LensCapabilities): IntRect {
        val loupe = state.focusLoupe
        if (loupe.active && caps.lens == CameraLens.MAIN) {
            val ratio = FocusLoupe.targetRatio(caps.activeArray.width, state.previewSize.width, caps.zoomMax)
            return FocusLoupe.cropRect(caps.activeArray, loupe.centreX, loupe.centreY, ratio)
        }
        return TouchMapping.visibleRect(caps.activeArray, state.previewSize.width, state.previewSize.height, state.zoom)
    }

    /** MF dial moved: punch in (rear lens only) and (re)start the 800 ms restore timer. */
    fun loupeFocusMoved() = post {
        val loupe = loupeController ?: return@post
        if (state.activeLens != CameraLens.MAIN || state.isCapturing) return@post
        loupe.onFocusMoved(SystemClock.uptimeMillis())
        state = state.copy(focusLoupe = loupe.state)
        handler.removeCallbacks(loupeRestoreTask)
        handler.postDelayed(loupeRestoreTask, FocusLoupe.RESTORE_DELAY_MS)
        refreshPreview()
    }

    /** Drag pan while the loupe is punched in; deltas are view-normalized. */
    fun loupePanned(viewDx: Float, viewDy: Float) = post {
        val loupe = loupeController ?: return@post
        if (!loupe.state.active || state.isCapturing) return@post
        val caps = requests?.caps ?: return@post
        val (dx, dy) = TouchMapping.rotateDelta(viewDx, viewDy, caps.sensorOrientation)
        loupe.onPan(dx, dy, SystemClock.uptimeMillis())
        state = state.copy(focusLoupe = loupe.state)
        handler.removeCallbacks(loupeRestoreTask)
        handler.postDelayed(loupeRestoreTask, FocusLoupe.RESTORE_DELAY_MS)
        refreshPreview()
    }

    /** Immediate loupe restore (pause / mode or lens change / before capture). */
    private fun restoreLoupe() {
        handler.removeCallbacks(loupeRestoreTask)
        val loupe = loupeController
        if (loupe != null && loupe.state.active) {
            loupe.restore()
            state = state.copy(focusLoupe = FocusLoupeState())
        } else if (state.focusLoupe.active) {
            state = state.copy(focusLoupe = FocusLoupeState())
        }
    }

    fun setColorLook(look: ColorLook, customName: String?) = post {
        if (!state.busy) state = state.copy(colorLook = look, customLookName = customName)
    }

    fun setShutterSound(enabled: Boolean) = post {
        state = state.copy(shutterSound = enabled)
    }

    fun retryQueueJob(jobId: String) = queue.retryJob(jobId)
    fun deleteQueueJob(jobId: String) = queue.deleteJob(jobId)

    private fun plannedFrameCount() = when (state.captureMode) {
        CaptureMode.NIGHT -> minOf(state.nightFrameCount, state.thermalState.maxNightFrames)
        CaptureMode.AEB -> 3
        else -> 1
    }

    private fun manifestMainMedia(m: QueueManifest): SavedMediaInfo? {
        val jpeg = m.outputs.firstOrNull { it.name == "${m.outputBase}.jpg" && it.complete }
            ?: m.outputs.firstOrNull { it.name.endsWith("_HDR.jpg") && it.complete }
            ?: m.outputs.firstOrNull { it.name == "${m.outputBase}_0EV.jpg" && it.complete }
            ?: m.outputs.firstOrNull { it.complete && it.mime == "image/jpeg" }
            ?: return null
        val uri = jpeg.uri ?: return null
        return SavedMediaInfo(android.net.Uri.parse(uri), jpeg.name, jpeg.mime, System.currentTimeMillis())
    }

    fun cycleTimer() = post {
        if (!state.busy) state = state.copy(timerSeconds = when (state.timerSeconds) { 0 -> 3; 3 -> 10; else -> 0 })
    }

    fun shutter() = post {
        if (!resumed) return@post
        when {
            state.video.active -> stopVideo()
            state.countdown > 0 -> {
                handler.removeCallbacks(countdownTick)
                state = state.copy(countdown = 0)
            }
            !state.ready || state.busy -> Unit
            state.captureMode.isVideo -> beginVideo()
            state.timerSeconds > 0 -> {
                state = state.copy(countdown = state.timerSeconds)
                handler.postDelayed(countdownTick, 1000L)
            }
            else -> takeStill()
        }
    }

    private val countdownTick = object : Runnable {
        override fun run() {
            if (!resumed || state.countdown == 0) return
            state = state.copy(countdown = state.countdown - 1)
            if (state.countdown == 0) takeStill() else handler.postDelayed(this, 1000L)
        }
    }

    private fun outputOrientation(r: CameraRequests) =
        imageOrientation(r.caps.sensorOrientation, orientation, r.caps.lens == CameraLens.FRONT)

    private fun takeStill(skipDeferredGates: Boolean = false) {
        val r = requests ?: return
        val device = connection.device ?: return
        val target = outputs ?: return
        val session = target.session ?: return
        if (target.video || state.busy || !state.ready) return
        // Pass 8 modes have their own sequential capture engines.
        when (state.captureMode) {
            CaptureMode.LONG_EXPOSURE -> { startLongExposure(); return }
            CaptureMode.FOCUS_BRACKET -> { startBracket(); return }
            CaptureMode.SHARPEST -> { startSharpest(); return }
            else -> Unit
        }
        // Pass 7: the focus loupe is always restored before a still capture.
        restoreLoupe()
        // Pass-9 deferred gates (docs §4C/§4B): rear flash runs a bounded
        // precapture; front screen-flash settles ~300 ms. Either gate
        // re-enters takeStill() exactly once when it completes (with
        // skipDeferredGates = true, so the still-firing request conditions
        // cannot re-arm the gate and starve the capture); a second shutter
        // while a gate is pending is ignored.
        if (state.captureMode == CaptureMode.PHOTO || state.captureMode == CaptureMode.PORTRAIT) {
            if (precapture.isAwaiting || screenFlashGate.isAwaiting) return
            val manualExposure = manual.value.isManualExposure
            if (DeferredGatePolicy.shouldRunPrecapture(
                    skipGates = skipDeferredGates,
                    awaiting = false,
                    manualExposure = manualExposure,
                    mainLens = r.caps.lens == CameraLens.MAIN,
                    flashMode = state.flashMode,
                    precaptureAvailable = r.caps.precaptureTriggerAvailable,
                    aeModeAvailable = FlashPolicy.aeModeOrNull(
                        state.flashMode, r.caps.hasFlashHardware,
                        r.caps.aeFlashAutoAvailable, r.caps.aeFlashAlwaysAvailable,
                    ) != null,
                )
            ) {
                val token = precapture.begin()
                if (submitPrecapture(token)) {
                    handler.postDelayed(precaptureTimeout, PrecaptureCoordinator.TIMEOUT_MS)
                    return
                }
                precapture.cancel()
            }
            if (DeferredGatePolicy.shouldRunScreenFlash(
                    skipGates = skipDeferredGates,
                    awaiting = false,
                    manualExposure = manualExposure,
                    frontLens = r.caps.lens == CameraLens.FRONT,
                    requested = StillRequestPolicy.screenFlashRequested(
                        state.screenFlashMode, true, state.captureMode, manualExposure,
                        live.value.iso, live.value.exposureTimeNs,
                    ),
                )
            ) {
                val token = screenFlashGate.begin()
                state = state.copy(screenFlashActive = true)
                handler.postDelayed({ settleScreenFlash(token) }, ScreenFlashCoordinator.SETTLE_MS)
                return
            }
        }
        var spoolSession: SpoolSession? = null
        if (state.captureMode == CaptureMode.NIGHT || state.captureMode == CaptureMode.AEB) {
            val rawSize = r.caps.rawSize
            val verdict = if (rawSize != null) {
                queue.acceptCheck(plannedFrameCount(), rawSize.width, rawSize.height)
            } else {
                QueuePolicy.Accept.QueueFull
            }
            when (verdict) {
                QueuePolicy.Accept.Ok -> {
                    spoolSession = runCatching { queue.newSpoolSession() }
                        .onFailure { Log.e(DeviceProfile.LOG_TAG, "Cannot open durable spool", it) }
                        .getOrNull()
                    if (spoolSession == null) {
                        state = state.copy(errorMessage = "Storage unavailable · ${state.captureMode.label} disabled")
                        return
                    }
                }
                QueuePolicy.Accept.QueueFull -> {
                    state = state.copy(errorMessage = "Saving queue full · previous photo still processing")
                    return
                }
                is QueuePolicy.Accept.LowDisk -> {
                    state = state.copy(errorMessage = "Not enough free space for ${state.captureMode.label} " +
                        "(${verdict.free / 1_000_000L} MB free, needs ${verdict.needed / 1_000_000L} MB)")
                    return
                }
            }
        }
        try {
            state = state.copy(thermalState = thermalGuard.refresh(), errorMessage = null, statusMessage = null)
            val shot = StillCapture(state, manual.value, r, outputOrientation(r), spoolSession)
            acquiring = shot
            val list = shot.build(device, r, state, checkNotNull(target.jpeg).surface, target.raw?.surface)
            state = state.copy(isCapturing = true, canCancelCapture = shot.count > 1 || shot.exposureMs >= 500L,
                longExposureMs = if (shot.count == 1) shot.exposureMs else 0L, burstProgress = progress(shot, 0))
            analysis.value = PreviewAnalysisState()
            handler.postAtTime({
                if (acquiring === shot && shot.pairer.expire(SystemClock.uptimeMillis())) {
                    abortCapture(shot, "Capture timed out")
                }
            }, shot, shot.pairer.deadlineMs)
            val callback = stillCallback(shot)
            if (list.size == 1) session.capture(list.single(), callback, handler)
            else session.captureBurst(list, callback, handler)
        } catch (failure: Throwable) {
            Log.e(DeviceProfile.LOG_TAG, "Cannot start still capture", failure)
            val message = failure.message ?: "Capture failed"
            val shot = acquiring
            if (shot != null) abortCapture(shot, message) else state = state.copy(errorMessage = message)
        }
    }

    private fun stillCallback(shot: StillCapture) = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            if (acquiring !== shot || session !== outputs?.session) return
            try {
                shot.result(request, result)
                checkCapture(shot)
            } catch (failure: Throwable) {
                abortCapture(shot, failure.message ?: "Capture metadata error")
            }
        }
        override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
            abortCapture(shot, "${shot.mode.label} frame failed (${failure.reason})")
        }
        override fun onCaptureSequenceAborted(session: CameraCaptureSession, sequenceId: Int) {
            abortCapture(shot, "Capture interrupted")
        }
        override fun onCaptureBufferLost(session: CameraCaptureSession, request: CaptureRequest, target: Surface, frameNumber: Long) {
            abortCapture(shot, "Camera dropped a frame")
        }
    }

    fun cancelCapture() = post {
        when {
            precapture.isAwaiting || screenFlashGate.isAwaiting -> {
                cancelDeferredCaptureGates()
                state = state.copy(statusMessage = "Capture cancelled")
            }
            leRun != null -> finishLongExposure(save = false, message = "Long Exposure cancelled")
            bracketMachine != null -> {
                bracketMachine?.onCancel()?.let { handleBracketAction(it) }
            }
            sharpestSession != null -> cancelSharpest()
            else -> acquiring?.let { abortCapture(it, null) }
        }
    }

    /** Pass 8 settings (UI calls; ignored while a run is active). */
    fun setLongExposurePreset(seconds: Int) = post {
        if (leRun == null) state = state.copy(longExposure = state.longExposure.copy(presetSeconds = seconds.coerceIn(1, 30)))
    }

    fun setLongExposureTrails(trails: Boolean) = post {
        if (leRun == null) state = state.copy(longExposure = state.longExposure.copy(trails = trails))
    }

    fun setLongExposureDng(save: Boolean) = post {
        if (leRun == null) state = state.copy(longExposure = state.longExposure.copy(saveDng = save))
    }

    fun setBracketFrameCount(count: Int) = post {
        if (bracketMachine == null) state = state.copy(focusBracket = state.focusBracket.copy(frameCount = count.coerceIn(3, 10)))
    }

    fun stopLongExposure() = post {
        if (leRun != null) finishLongExposure(save = true, message = null)
    }

    private fun abortCapture(shot: StillCapture, failure: String?) {
        if (acquiring !== shot) return
        // Invalidate the entire output set: delayed images from an aborted burst have no request tags.
        retireSession()
        state = state.copy(errorMessage = failure, statusMessage = if (failure == null) "Capture cancelled" else null)
        reconcile()
    }

    private fun progress(shot: StillCapture, captured: Int): BurstProgress {
        if (shot.count == 1) return BurstProgress()
        val label = "${shot.mode.label} · $captured/${shot.count} · Hold steady"
        return BurstProgress(true, label, captured, shot.count, shot.mode == CaptureMode.AEB)
    }

    private fun checkCapture(shot: StillCapture) {
        val frames = shot.pairer.takeReady(SystemClock.uptimeMillis())
        if (frames == null) {
            state = state.copy(burstProgress = progress(shot, shot.pairer.captured))
            return
        }
        val label = when (shot.mode) {
            CaptureMode.NIGHT -> "Aligning ${shot.count} RAW frames…"
            CaptureMode.AEB -> "Saving 3 DNGs + JPG…"
            CaptureMode.PORTRAIT -> "Rendering portrait…"
            else -> "Saving…"
        }
        state = state.copy(canCancelCapture = false, longExposureMs = 0L,
            burstProgress = BurstProgress(shot.mode != CaptureMode.PHOTO, label, shot.count, shot.count, shot.mode == CaptureMode.AEB))
        handler.removeCallbacksAndMessages(shot)
        if (shot.spool != null) {
            // Pass-7 durable path: commit (incl. AEB phase-1 DNGs) on the save
            // thread; the merge itself continues in the queue worker.
            saves.execute {
                val committed = runCatching { shot.use { queue.commitCapture(it, frames) } }
                val wasCommitted = committed.isFailure && shot.spool?.committed == true
                committed.exceptionOrNull()?.let { Log.e(DeviceProfile.LOG_TAG, "Durable commit failed", it) }
                val manifest = committed.getOrNull()
                post {
                    clearCapture()
                    state = when {
                        manifest != null -> state.copy(
                            statusMessage = if (manifest.kind == QueueKind.AEB)
                                "Captured · 3 DNG + JPG saved · HDR queued"
                            else "Captured · Night saving in background")
                        wasCommitted -> state.copy(statusMessage = "Captured · finishing in background")
                        else -> state.copy(errorMessage = "Save failed: ${committed.exceptionOrNull()?.message ?: "storage unavailable"}")
                    }
                    refreshPreview()
                }
            }
            acquiring = null
            return
        }
        // Transfer ownership only after successful submission. A pause can cancel acquisition,
        // never free a token under a native merge or start a second large job concurrently.
        saves.execute {
            val result = runCatching { shot.use { MediaStoreSaver.save(appContext, it, frames) } }
            result.exceptionOrNull()?.let { Log.e(DeviceProfile.LOG_TAG, "Still processing failed", it) }
            post {
                clearCapture()
                val saved = result.getOrNull()
                state = if (saved != null) state.copy(lastSavedMedia = saved.media, statusMessage = saved.message)
                else state.copy(errorMessage = "Save failed: ${result.exceptionOrNull()?.message ?: "storage unavailable"}")
                refreshPreview()
            }
        }
        acquiring = null
    }

    private fun clearCapture() {
        cancelDeferredCaptureGates()
        state = state.copy(isCapturing = false, canCancelCapture = false, longExposureMs = 0L, burstProgress = BurstProgress())
    }

    // ---------------------------------------------------------- pass 9: deferred gates + faces

    private val precaptureTimeout = Runnable {
        val token = precapture.awaitingToken
        if (token != null && precapture.consume(token)) takeStill(skipDeferredGates = true)
    }

    /** Invalidate both deferred gates and their runnables; restores the screen flag. */
    private fun cancelDeferredCaptureGates() {
        precapture.cancel()
        screenFlashGate.cancel()
        handler.removeCallbacks(precaptureTimeout)
        faceTracker.reset()
        if (state.screenFlashActive) state = state.copy(screenFlashActive = false)
    }

    /**
     * One-shot AE precapture frame on the preview target (docs §4C). The
     * repeating preview request carries the flash AE mode via
     * [CameraRequests.apply]; this frame only adds the trigger. The result
     * arrives through [previewCallback], tagged with the gate token.
     */
    private fun submitPrecapture(token: Int): Boolean {
        val device = connection.device ?: return false
        val target = outputs ?: return false
        val session = target.session ?: return false
        val r = requests ?: return false
        return try {
            val b = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(target.preview)
            r.apply(b, state, manual.value, still = false, burst = null, precapture = true)
            b.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_START)
            b.setTag(token)
            session.capture(b.build(), previewCallback, handler)
            true
        } catch (failure: Throwable) {
            Log.w(DeviceProfile.LOG_TAG, "Precapture submit failed", failure)
            false
        }
    }

    /** Screen-flash settle elapsed: submit the still under the lit screen. */
    private fun settleScreenFlash(token: Int) {
        if (!screenFlashGate.consume(token)) return
        takeStill(skipDeferredGates = true)
        // Guards in takeStill may have refused the capture; never strand the flash.
        if (acquiring == null && !state.isCapturing) {
            state = state.copy(screenFlashActive = false)
        }
    }

    /** Read STATISTICS_FACES into the tracker and publish the overlay rect (docs §4C). */
    private fun updateFaceRect(result: TotalCaptureResult) {
        val caps = requests?.caps ?: return
        if (!caps.faceDetectSimpleAvailable || !caps.facesInResults || state.focusLoupe.active) {
            if (state.faceRect != null) state = state.copy(faceRect = null)
            return
        }
        val faces = result[CaptureResult.STATISTICS_FACES].orEmpty().map { face ->
            FaceAeTracker.SensorFace(
                IntRect(face.bounds.left, face.bounds.top, face.bounds.right, face.bounds.bottom),
                face.score,
            )
        }
        faceTracker.onFaces(faces, SystemClock.elapsedRealtime())
        val zoom = if (state.canZoom) state.zoom else 1f
        val visible = TouchMapping.visibleRect(
            caps.activeArray, state.previewSize.width, state.previewSize.height, zoom,
        )
        val rect = faceTracker.viewRect(visible, caps.sensorOrientation, caps.lens == CameraLens.FRONT)
        if (rect != state.faceRect) state = state.copy(faceRect = rect)
    }

    /** Pass-9 rear flash pick (session-only, docs §4C). */
    fun setFlashMode(mode: FlashMode) = post {
        if (!state.busy && state.flashMode != mode) {
            state = state.copy(flashMode = mode)
            refreshPreview()
        }
    }

    /** Pass-9 front screen-flash pick (session-only, docs §4B). */
    fun setScreenFlashMode(mode: ScreenFlashMode) = post {
        if (state.screenFlashMode != mode) state = state.copy(screenFlashMode = mode)
    }

    /** Pass-9 selfie-mirror preference (persisted, docs §4B). */
    fun setMirrorFrontPhotos(enabled: Boolean) = post {
        if (state.mirrorFrontPhotos != enabled) state = state.copy(mirrorFrontPhotos = enabled)
    }


    // ---------------------------------------------------------- pass 8A: Long Exposure

    private val sensorManager: SensorManager? =
        appContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val gyroListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (leRun == null) return
            val v = event.values
            val rate = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])
            if (gyroGate.onRate(rate, SystemClock.elapsedRealtime())) {
                state = state.copy(longExposureRun = state.longExposureRun?.copy(moved = true))
            }
        }
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    private fun applyLongExposureSettings(b: CaptureRequest.Builder, req: CameraRequests) {
        val run = leRun ?: return
        val caps = req.caps
        b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
        b.set(CaptureRequest.SENSOR_SENSITIVITY, run.iso)
        b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, run.exposureNs)
        b.set(CaptureRequest.SENSOR_FRAME_DURATION,
            LongExposurePolicy.frameDurationNs(run.exposureNs, caps.rawMinFrameDurationNs))
        b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
        if (caps.hasAutoFocus) {
            val focus = (manual.value.focusDistance ?: live.value.focusDistance)
                .coerceIn(0f, caps.minFocusDistance)
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, focus)
        }
        // WB locked too: manual gains from the dial kelvin (same construction
        // as the manual path in CameraRequests.apply).
        val controls = manual.value
        b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_OFF)
        b.set(CaptureRequest.COLOR_CORRECTION_MODE, CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
        b.set(CaptureRequest.COLOR_CORRECTION_GAINS, ColorTemperature.kelvinToRggbGains(controls.wbKelvin))
        b.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, ColorSpaceTransform(IntArray(18) { i ->
            if (i % 2 == 1 || i % 8 == 0) 1 else 0
        }))
    }

    private fun startLongExposure() {
        val req = requests ?: return
        val caps = req.caps
        val size = caps.rawSize
        if (size == null || !caps.longExposureSupported) {
            state = state.copy(errorMessage = "Long Exposure unavailable on this lens")
            return
        }
        val settings = state.longExposure
        val base = req.base(manual.value)
        val expNs = LongExposurePolicy.frameExposureNs(
            settings.presetSeconds, settings.trails, base.ns,
            caps.exposureTimeRangeNs.lower, caps.exposureTimeRangeNs.upper,
        )
        val iso = if (settings.trails) {
            LongExposurePolicy.trailsIso(manual.value.iso ?: base.iso, caps.isoRange.lower, caps.isoRange.upper)
        } else {
            base.iso
        }
        val acc = LongExposureProcessor()
        try {
            acc.begin(
                size = size,
                trails = settings.trails,
                blacks = FloatArray(4) { caps.blackLevels.getOrElse(it) { caps.blackLevel }.toFloat() },
                white = caps.whiteLevel,
                noiseProfile = FloatArray(8) { Float.NaN },
                fallbackSigma = (6f + iso / 400f * 3.5f).coerceIn(8f, 36f),
            )
        } catch (failure: Throwable) {
            Log.e(DeviceProfile.LOG_TAG, "Long Exposure begin failed", failure)
            acc.cancel()
            state = state.copy(errorMessage = "Long Exposure unavailable · ${failure.message ?: "session failed"}")
            return
        }
        val run = LeRun(
            token = Any(),
            presetSeconds = settings.presetSeconds.coerceIn(1, 30),
            trails = settings.trails,
            saveDng = settings.saveDng,
            startElapsedNs = SystemClock.elapsedRealtimeNanos(),
            orientation = outputOrientation(req),
            exposureNs = expNs,
            iso = iso,
        )
        leAccumulator = acc
        leRun = run
        gyroGate.reset()
        runCatching {
            sensorManager?.registerListener(
                gyroListener, sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE),
                SensorManager.SENSOR_DELAY_GAME, handler,
            )
        }
        state = state.copy(
            isCapturing = true, canCancelCapture = true, errorMessage = null, statusMessage = null,
            longExposureRun = LongExposureRunUi(
                frames = 0, elapsedMs = 0L, presetSeconds = run.presetSeconds, trails = run.trails,
            ),
            burstProgress = BurstProgress(true, "Long Exposure · accumulating", 0, LongExposurePolicy.MAX_FRAMES, false),
        )
        analysis.value = PreviewAnalysisState()
        refreshPreview()
    }

    private fun onLeResult(result: TotalCaptureResult) {
        val run = leRun ?: return
        if (run.firstResult == null) run.firstResult = result
        val ts = result[CaptureResult.SENSOR_TIMESTAMP] ?: return
        val prev = run.lastTsNs
        if (prev != null) {
            val gap = LongExposurePolicy.gapNs(prev, ts, run.lastExposureNs)
            if (gap > run.largestGapNs) run.largestGapNs = gap
        }
        run.lastTsNs = ts
        result[CaptureResult.SENSOR_EXPOSURE_TIME]?.let { run.lastExposureNs = it }
        val elapsedNs = SystemClock.elapsedRealtimeNanos() - run.startElapsedNs
        state = state.copy(
            longExposureRun = LongExposureRunUi(
                frames = run.frames,
                elapsedMs = elapsedNs / 1_000_000L,
                presetSeconds = run.presetSeconds,
                trails = run.trails,
                largestGapMs = run.largestGapNs / 1_000_000f,
                moved = gyroGate.moved,
            ),
        )
        if (LongExposurePolicy.shouldFinish(run.frames, elapsedNs, run.presetSeconds)) {
            finishLongExposure(save = true, message = null)
        }
    }

    private fun onLeImage(image: Image) {
        val acc = leAccumulator ?: return
        val run = leRun ?: return
        run.frames = acc.addFrame(image)
        state = state.copy(
            longExposureRun = (state.longExposureRun ?: LongExposureRunUi(
                presetSeconds = run.presetSeconds, trails = run.trails,
            )).copy(frames = run.frames, moved = gyroGate.moved),
            burstProgress = BurstProgress(
                true, "Long Exposure · ${run.frames} frames", run.frames, LongExposurePolicy.MAX_FRAMES, false,
            ),
        )
    }

    private fun finishLongExposure(save: Boolean, message: String?) {
        val run = leRun ?: return
        val acc = leAccumulator
        leRun = null
        leAccumulator = null
        runCatching { sensorManager?.unregisterListener(gyroListener) }
        gyroGate.reset()
        if (!save || acc == null || run.frames < 4) {
            acc?.cancel()
            state = state.copy(
                isCapturing = false, canCancelCapture = false, longExposureRun = null,
                burstProgress = BurstProgress(),
                statusMessage = message,
                errorMessage = if (save && run.frames < 4)
                    "Long Exposure discarded · need at least 4 frames (${run.frames})" else null,
            )
            refreshPreview()
            return
        }
        val req = requests
        val caps = req?.caps
        val chars = req?.chars
        val first = run.firstResult
        val wb = first?.let { MediaStoreSaver.renderWb(it) } ?: floatArrayOf(1f, 1f, 1f, 1f)
        val frames = run.frames
        val moved = gyroGate.moved
        val presetLabel = if (run.trails) "TRAILS" else "LONGEXP"
        val mirrorFront = state.mirrorFrontPhotos && state.activeLens == CameraLens.FRONT
        saves.execute {
            val saved = runCatching {
                val out = checkNotNull(acc.finish(wb[0], wb[1], wb[3])) { "Long Exposure render failed" }
                if (mirrorFront) {
                    SelfieMirror.flipBuffer(
                        out.previewRgbaBuffer, out.previewSize.width, out.previewSize.height,
                        SelfieMirror.storedFlipIsVertical(run.orientation),
                    )
                }
                val base = mediaName(caps?.cameraId ?: "0", presetLabel)
                PendingMedia(appContext).use { batch ->
                    if (run.saveDng && first != null && chars != null && caps?.rawSize != null) {
                        batch.write("$base.dng", "image/x-adobe-dng") { stream ->
                            DngCreator(chars, first).use { creator ->
                                creator.setOrientation(MediaStoreSaver.degreesToExifOrientation(run.orientation))
                                creator.writeByteBuffer(stream, out.rawSize, out.mosaicBuffer.slice(), 0L)
                            }
                        }
                    }
                    val bitmap = Bitmap.createBitmap(
                        out.previewSize.width, out.previewSize.height, Bitmap.Config.ARGB_8888,
                    )
                    try {
                        bitmap.copyPixelsFromBuffer(out.previewRgbaBuffer)
                        val upright = if (run.orientation == 0) bitmap else Bitmap.createBitmap(
                            bitmap, 0, 0, bitmap.width, bitmap.height,
                            Matrix().apply { postRotate(run.orientation.toFloat()) }, true,
                        )
                        try {
                            val jpeg = batch.write("$base.jpg", "image/jpeg") { stream ->
                                check(upright.compress(Bitmap.CompressFormat.JPEG, 95, stream)) { "JPEG encoding failed" }
                            }
                            batch.publish()
                            jpeg
                        } finally {
                            if (upright !== bitmap) upright.recycle()
                        }
                    } finally {
                        bitmap.recycle()
                    }
                }
            }
            saved.exceptionOrNull()?.let { Log.e(DeviceProfile.LOG_TAG, "Long Exposure save failed", it) }
            post {
                val info = saved.getOrNull()
                state = state.copy(
                    isCapturing = false, canCancelCapture = false, longExposureRun = null,
                    burstProgress = BurstProgress(),
                    lastSavedMedia = info ?: state.lastSavedMedia,
                    statusMessage = if (info != null)
                        message ?: ("Saved Long Exposure · $frames frames" + if (moved) " · camera moved" else "")
                    else null,
                    errorMessage = if (info == null)
                        "Long Exposure save failed: ${saved.exceptionOrNull()?.message ?: "render failed"}" else null,
                )
                refreshPreview()
            }
        }
    }

    // ---------------------------------------------------------- pass 8B: Focus Bracketing

    private fun startBracket() {
        val req = requests ?: return
        val caps = req.caps
        if (!caps.focusBracketSupported) {
            state = state.copy(errorMessage = "Focus Bracketing unavailable on this lens")
            return
        }
        restoreLoupe()
        val settings = state.focusBracket
        val maxD = caps.minFocusDistance
        var near = (settings.nearDioptres ?: maxD).coerceIn(0f, maxD)
        var far = (settings.farDioptres ?: 0f).coerceIn(0f, maxD)
        if (far > near) {
            val tmp = near; near = far; far = tmp
        }
        val steps = FocusBracketPolicy.steps(near, far, settings.frameCount)
        val tolerance = FocusBracketPolicy.tolerance(
            abs(near - far), FocusBracketPolicy.stepSize(near, far, settings.frameCount),
        )
        val nowMs = System.currentTimeMillis()
        val jobId = flagshipStores.newJobId(nowMs)
        val dir = runCatching { flagshipStores.newBracketDir(jobId) }.getOrElse {
            state = state.copy(errorMessage = "Storage unavailable · Focus Bracketing disabled")
            return
        }
        bracketSession = BracketSession(
            token = Any(), jobId = jobId, dir = dir, createdMs = nowMs,
            steps = steps, savedManual = manual.value, savedZoom = state.zoom,
        )
        val machine = FocusBracketMachine(steps, tolerance, caps.lensStateInResults)
        bracketMachine = machine
        state = state.copy(
            isCapturing = true, canCancelCapture = true, zoom = 1f,
            errorMessage = null, statusMessage = null, bracketJobId = null,
            bracketStatus = "Focus Bracketing · 0/${steps.size}",
            burstProgress = BurstProgress(true, "Focus Bracketing · 0/${steps.size}", 0, steps.size, false),
        )
        handler.removeCallbacks(bracketTick)
        handler.postDelayed(bracketTick, 50L)
        handleBracketAction(machine.start(SystemClock.elapsedRealtime()))
    }

    private fun handleBracketAction(action: BracketAction) {
        val machine = bracketMachine ?: return
        val session = bracketSession ?: return
        when (action) {
            is BracketAction.SetFocus -> {
                bracketSeq = action.seq
                state = state.copy(
                    bracketStatus = "Focus Bracketing · step ${machine.stepIndex + 1}/${session.steps.size}",
                    burstProgress = BurstProgress(
                        true, "Focus Bracketing · settle ${machine.stepIndex + 1}/${session.steps.size}",
                        machine.capturedSteps.size, session.steps.size, false,
                    ),
                )
                issueBracketPreview(action.seq, action.distance)
            }
            is BracketAction.CaptureStill -> captureBracketStill(action.step)
            is BracketAction.Done -> finishBracket(
                "Focus Bracketing · ${action.capturedSteps.size} frames captured · tap Stack to merge",
                keepDir = action.capturedSteps.isNotEmpty(),
            )
            is BracketAction.Abort -> finishBracket(
                "${action.reason} · kept ${action.capturedSteps.size} frame(s)",
                keepDir = action.capturedSteps.isNotEmpty(),
            )
        }
    }

    private fun issueBracketPreview(seq: Int, distance: Float) {
        val session = bracketSession ?: return
        val req = requests ?: return
        val target = outputs ?: return
        val device = connection.device ?: return
        val sess = target.session ?: return
        try {
            val b = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(target.preview)
            val saved = session.savedManual
            req.apply(b, state, saved, still = false, burst = req.base(saved))
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, distance)
            bracketSeq = seq
            val built = b.build()
            bracketRequest = built
            sess.setRepeatingRequest(built, previewCallback, handler)
        } catch (failure: Throwable) {
            Log.e(DeviceProfile.LOG_TAG, "Bracket preview request failed", failure)
            bracketMachine?.onCameraLost()?.let { handleBracketAction(it) }
        }
    }

    private fun captureBracketStill(step: Int) {
        val session = bracketSession ?: return
        val req = requests ?: return
        val target = outputs ?: return
        val device = connection.device ?: return
        val sess = target.session ?: return
        val pend = PendingBracketStill(step, SystemClock.elapsedRealtime())
        pendingStill = pend
        try {
            val b = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            b.addTarget(checkNotNull(target.jpeg).surface)
            b.set(CaptureRequest.JPEG_ORIENTATION, outputOrientation(req))
            b.set(CaptureRequest.JPEG_QUALITY, 100.toByte())
            val saved = session.savedManual
            req.apply(b, state, saved, still = true, burst = req.base(saved))
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, session.steps[step])
            val builtStill = b.build()
            bracketStillRequest = builtStill
            val callback = object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult,
                ) {
                    if (pendingStill !== pend) return
                    pend.distance = result[CaptureResult.LENS_FOCUS_DISTANCE]
                    pend.distanceResolved = true
                    checkBracketStillComplete()
                }
                override fun onCaptureFailed(
                    session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure,
                ) {
                    if (pendingStill !== pend) return
                    pend.failed = true
                    pend.distanceResolved = true
                    checkBracketStillComplete()
                }
                override fun onCaptureSequenceAborted(session: CameraCaptureSession, sequenceId: Int) {
                    if (pendingStill !== pend) return
                    pend.failed = true
                    pend.distanceResolved = true
                    checkBracketStillComplete()
                }
            }
            sess.capture(builtStill, callback, handler)
        } catch (failure: Throwable) {
            Log.e(DeviceProfile.LOG_TAG, "Bracket still failed to submit", failure)
            pend.failed = true
            pend.saved = true
            checkBracketStillComplete()
        }
    }

    private fun onBracketStillImage(image: Image) {
        val pend = pendingStill ?: return
        val session = bracketSession ?: return
        val name = "frame${pend.step}.jpg"
        val buffer = image.planes.single().buffer.slice()
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)
        flagshipStores.writeBytes(File(session.dir, name), bytes)
        if (name !in session.savedFrames) session.savedFrames += name
        pend.fileName = name
        pend.saved = true
        checkBracketStillComplete()
    }

    private fun checkBracketStillComplete() {
        val pend = pendingStill ?: return
        val machine = bracketMachine ?: return
        if (!pend.saved || !pend.distanceResolved) return
        pendingStill = null
        if (pend.failed || pend.fileName == null) {
            handleBracketAction(machine.onCancel())
            return
        }
        handleBracketAction(machine.onStillResult(pend.distance, SystemClock.elapsedRealtime()))
    }

    private fun finishBracket(message: String, keepDir: Boolean) {
        val machine = bracketMachine
        val session = bracketSession
        bracketMachine = null
        bracketSession = null
        pendingStill = null
        bracketRequest = null
        bracketStillRequest = null
        handler.removeCallbacks(bracketTick)
        var committedJobId: String? = null
        if (session != null) {
            if (keepDir && machine != null && machine.capturedSteps.isNotEmpty()) {
                val logs = machine.logs.filter { it.captured }
                val frames = logs.map { "frame${it.step}.jpg" }.filter { File(session.dir, it).isFile }
                if (frames.isNotEmpty()) {
                    flagshipStores.commitManifest(
                        session.dir, "bracket.txt",
                        flagshipStores.bracketManifest(
                            session.jobId, session.createdMs, logs.map { it.targetDioptres }, frames,
                        ),
                    )
                    committedJobId = session.jobId
                } else {
                    flagshipStores.deleteJob(session.dir)
                }
            } else {
                flagshipStores.deleteJob(session.dir)
            }
            // Restore the prior focus dial + zoom on every exit path.
            manual.value = session.savedManual
        }
        state = state.copy(
            isCapturing = false, canCancelCapture = false, zoom = session?.savedZoom ?: state.zoom,
            burstProgress = BurstProgress(),
            bracketJobId = committedJobId, bracketStatus = message, statusMessage = message,
        )
        refreshPreview()
    }

    /** Pass 8C enqueue: hand the committed bracket to the durable queue. */
    fun enqueueFocusStack() = post {
        val jobId = state.bracketJobId ?: return@post
        val caps = requests?.caps ?: state.capabilities ?: return@post
        val job = runCatching { flagshipStores.readBracket(File(flagshipStores.bracketsRoot, jobId)) }.getOrNull()
        if (job == null || job.frames.size < 2) {
            state = state.copy(errorMessage = "Bracket unavailable for stacking")
            return@post
        }
        val jpegSize = caps.jpegSize
        val orientationDeg = requests?.let { outputOrientation(it) } ?: 0
        val cameraId = caps.cameraId
        state = state.copy(
            bracketJobId = null,
            bracketStatus = "Focus stack queued · ${job.frames.size} frames · tripod + still subjects only",
        )
        saves.execute {
            val committed = runCatching {
                queue.commitFocusStack(
                    sourceDir = job.dir, frameNames = job.frames,
                    width = jpegSize.width, height = jpegSize.height,
                    cameraId = cameraId, orientationDeg = orientationDeg, createdMs = job.createdMs,
                )
            }
            committed.exceptionOrNull()?.let { Log.e(DeviceProfile.LOG_TAG, "Focus stack commit failed", it) }
            post {
                if (committed.isSuccess) {
                    state = state.copy(statusMessage = "Focus stack queued · results in the saving queue")
                } else {
                    state = state.copy(
                        errorMessage = "Focus stack failed to queue · bracket kept",
                        bracketJobId = jobId,
                    )
                }
            }
        }
    }

    // ---------------------------------------------------------- pass 8D: Sharpest burst picker

    private fun startSharpest() {
        val req = requests ?: return
        val target = outputs ?: return
        if (target.video) return
        restoreLoupe()
        val nowMs = System.currentTimeMillis()
        val jobId = flagshipStores.newJobId(nowMs)
        val dir = runCatching { flagshipStores.newSharpestDir(jobId) }.getOrElse {
            state = state.copy(errorMessage = "Storage unavailable · Sharpest disabled")
            return
        }
        sharpestSession = SharpestSession(token = Any(), jobId = jobId, dir = dir, createdMs = nowMs)
        state = state.copy(
            isCapturing = true, canCancelCapture = true, errorMessage = null, sharpestBestName = null,
            burstProgress = BurstProgress(true, "Sharpest · 0/8", 0, 8, false),
        )
        captureSharpestFrame()
    }

    private fun captureSharpestFrame() {
        val session = sharpestSession ?: return
        val req = requests ?: return
        val target = outputs ?: return
        val device = connection.device ?: return
        val sess = target.session ?: return
        try {
            val b = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            b.addTarget(checkNotNull(target.jpeg).surface)
            b.set(CaptureRequest.JPEG_ORIENTATION, outputOrientation(req))
            b.set(CaptureRequest.JPEG_QUALITY, 97.toByte())
            req.apply(b, state, manual.value, still = true)
            sess.capture(b.build(), previewCallback, handler)
        } catch (failure: Throwable) {
            Log.e(DeviceProfile.LOG_TAG, "Sharpest frame failed", failure)
            cancelSharpest()
            state = state.copy(errorMessage = "Sharpest capture failed · ${failure.message ?: "unknown"}")
        }
    }

    private fun onSharpestImage(image: Image) {
        val session = sharpestSession ?: return
        val buffer = image.planes.single().buffer.slice()
        require(buffer.remaining() in 1..(32 * 1024 * 1024)) { "Invalid JPEG" }
        val name = "frame${session.arrived}.jpg"
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)
        flagshipStores.writeBytes(File(session.dir, name), bytes)
        session.frames += name
        session.arrived++
        state = state.copy(
            burstProgress = BurstProgress(true, "Sharpest · ${session.arrived}/8", session.arrived, 8, false),
        )
        if (session.arrived >= 8) finishSharpestScoring() else captureSharpestFrame()
    }

    private fun finishSharpestScoring() {
        val session = sharpestSession ?: return
        sharpestSession = null
        state = state.copy(isCapturing = false, canCancelCapture = false, burstProgress = BurstProgress())
        saves.execute {
            val scores = scoreSharpestFrames(session.dir, session.frames)
            val best = scores.maxByOrNull { it.value }?.key
            runCatching {
                flagshipStores.commitManifest(
                    session.dir, "sharpest.txt",
                    flagshipStores.sharpestManifest(session.jobId, session.createdMs, session.frames, best, scores),
                )
                flagshipStores.pruneSharpest(System.currentTimeMillis())
            }.onFailure { Log.w(DeviceProfile.LOG_TAG, "Sharpest commit failed", it) }
            refreshSharpestJobs()
            post {
                state = state.copy(
                    sharpestBestName = best,
                    statusMessage = if (best != null) "Sharpest ready · review to keep the best frame" else null,
                )
                refreshPreview()
            }
        }
    }

    private fun cancelSharpest() {
        val session = sharpestSession ?: return
        sharpestSession = null
        runCatching { flagshipStores.deleteJob(session.dir) }
        state = state.copy(
            isCapturing = false, canCancelCapture = false, burstProgress = BurstProgress(),
            statusMessage = "Sharpest cancelled",
        )
        refreshSharpestJobs()
        refreshPreview()
    }

    private fun scoreSharpestFrames(dir: File, names: List<String>): Map<String, Float> {
        val reticle = state.focusReticle
        val centreX = (reticle?.normX ?: 0.5f).coerceIn(0f, 1f)
        val centreY = (reticle?.normY ?: 0.5f).coerceIn(0f, 1f)
        val out = mutableMapOf<String, Float>()
        for (name in names) {
            out[name] = runCatching {
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = 4
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                val bitmap = BitmapFactory.decodeFile(File(dir, name).path, opts) ?: return@runCatching 0f
                try {
                    val w = bitmap.width
                    val h = bitmap.height
                    if (w < 8 || h < 8) return@runCatching 0f
                    val pixels = IntArray(w * h)
                    bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
                    val luma = ByteBuffer.allocateDirect(w * h)
                    for (c in pixels) {
                        val y = (0.299f * ((c shr 16) and 0xFF) +
                            0.587f * ((c shr 8) and 0xFF) +
                            0.114f * (c and 0xFF)).toInt().coerceIn(0, 255)
                        luma.put(y.toByte())
                    }
                    luma.flip()
                    val rw = max(8, w / 5)
                    val rh = max(8, h / 5)
                    val roiL = (centreX * w - rw / 2).toInt().coerceIn(0, w - 1)
                    val roiT = (centreY * h - rh / 2).toInt().coerceIn(0, h - 1)
                    val roiR = (roiL + rw).coerceAtMost(w)
                    val roiB = (roiT + rh).coerceAtMost(h)
                    SharpnessScorer.score(luma, w, h, roiL, roiT, roiR, roiB)
                } finally {
                    bitmap.recycle()
                }
            }.getOrDefault(0f)
        }
        return out
    }

    /** Pass 8D confirm: publish the preselected sharpest frame, delete the rest. */
    fun confirmSharpest(jobId: String) = post {
        val cameraId = requests?.caps?.cameraId ?: state.capabilities?.cameraId ?: "0"
        val mirrorFront = state.mirrorFrontPhotos && state.activeLens == CameraLens.FRONT
        saves.execute {
            val saved = runCatching {
                val job = flagshipStores.listSharpest().firstOrNull { it.jobId == jobId }
                    ?: throw IOException("Sharpest job no longer available")
                val best = job.bestName ?: job.frames.first()
                val base = mediaName(cameraId, "SHARPEST")
                val info = PendingMedia(appContext).use { batch ->
                    val item = batch.write("$base.jpg", "image/jpeg") { out ->
                        // Pass-9 selfie mirror at publish (spool bytes stay untouched).
                        val bytes = File(job.dir, best).readBytes()
                        val buffer = MediaStoreSaver.mirrorJpegBytes(
                            appContext, mirrorFront, ByteBuffer.wrap(bytes),
                        )
                        val arr = ByteArray(buffer.remaining())
                        buffer.duplicate().get(arr)
                        out.write(arr)
                    }
                    batch.publish()
                    item
                }
                flagshipStores.deleteJob(job.dir)
                info
            }
            saved.exceptionOrNull()?.let { Log.e(DeviceProfile.LOG_TAG, "Sharpest confirm failed", it) }
            refreshSharpestJobs()
            post {
                val info = saved.getOrNull()
                state = state.copy(
                    lastSavedMedia = info ?: state.lastSavedMedia,
                    sharpestBestName = if (info != null) null else state.sharpestBestName,
                    statusMessage = if (info != null) "Saved sharpest frame · rest deleted" else null,
                    errorMessage = if (info == null)
                        "Sharpest save failed: ${saved.exceptionOrNull()?.message ?: "job missing"}" else null,
                )
            }
        }
    }

    private fun stopFlagshipForTeardown() {
        handler.removeCallbacks(bracketTick)
        runCatching { sensorManager?.unregisterListener(gyroListener) }
        gyroGate.reset()
        leRun = null
        leAccumulator?.cancel()
        leAccumulator = null
        bracketMachine = null
        bracketSession?.let { runCatching { flagshipStores.deleteJob(it.dir) } }
        bracketSession = null
        pendingStill = null
        bracketRequest = null
        bracketStillRequest = null
        sharpestSession?.let { runCatching { flagshipStores.deleteJob(it.dir) } }
        sharpestSession = null
    }

    fun setZoom(ratio: Float) = post {
        val max = state.capabilities?.zoomMax ?: return@post
        if (!state.canZoom || !ratio.isFinite() || state.isCapturing) return@post
        state = state.copy(zoom = ratio.coerceIn(1f, max))
        refreshPreview()
    }

    fun toggleHotPixels() = post {
        if (!state.busy) state = state.copy(hotPixelCorrection = !state.hotPixelCorrection)
    }

    fun toggleAebFusion() = post {
        if (!state.busy) state = state.copy(aebFusionEnabled = !state.aebFusionEnabled)
    }

    fun toggleFlat() = post {
        if (state.busy || state.captureMode != CaptureMode.PRO_VIDEO || state.capabilities?.supportsFlat != true) return@post
        state = state.copy(video = state.video.copy(flat = !state.video.flat))
        refreshPreview()
    }

    fun setVideoQuality(quality: VideoQuality) = post {
        if (!state.captureMode.isVideo || state.busy || quality !in state.video.qualities) return@post
        val next = state.video.select(quality, state.video.format?.codec)
        if (next == state.video) return@post
        retireSession()
        noAnalysis = false
        state = state.copy(video = next, errorMessage = null, statusMessage = quality.label)
        reconcile()
    }

    fun toggleCodec() = post {
        if (!state.captureMode.isVideo || state.busy) return@post
        val current = state.video.format ?: return@post
        val codec = state.video.codecs.firstOrNull { it != current.codec } ?: return@post
        state = state.copy(video = state.video.select(current.quality, codec), errorMessage = null)
    }

    fun cycleBitrate() = post {
        if (state.captureMode != CaptureMode.PRO_VIDEO || state.busy) return@post
        val level = Bitrate.entries[(state.video.bitrate.ordinal + 1) % Bitrate.entries.size]
        state = state.copy(video = state.video.copy(bitrate = level))
    }

    fun toggleUnprocessedAudio() = post {
        if (!state.busy && state.captureMode.isVideo) {
            state = state.copy(video = state.video.copy(unprocessedAudio = !state.video.unprocessedAudio))
        }
    }

    fun toggleEis() = post {
        if (state.captureMode.isVideo && !state.busy && requests?.caps?.supportsEis == true) {
            state = state.copy(video = state.video.copy(eis = !state.video.eis))
            refreshPreview()
        }
    }

    fun toggleTorch() = post {
        if (state.captureMode.isVideo && state.ready && requests?.caps?.hasTorch == true) {
            state = state.copy(video = state.video.copy(torch = !state.video.torch))
            refreshPreview()
        }
    }

    private fun micPermission() = appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun microphone(enabled: Boolean, denied: Boolean = false) = post {
        if (state.busy) return@post
        val use = enabled && micPermission()
        state = state.copy(video = state.video.copy(microphone = use),
            statusMessage = when {
                use -> "Microphone on"
                denied -> "Microphone denied · recording muted"
                else -> "Recording muted"
            })
    }

    private fun beginVideo() {
        if (CaptureMemoryLane.busy) {
            state = state.copy(errorMessage = "Previous capture is still finishing")
            return
        }
        val r = requests ?: return
        val quality = state.video.format?.quality ?: return
        val thermal = thermalGuard.refresh()
        state = state.copy(thermalState = thermal)
        if (thermal.blocksVideo(quality)) {
            state = state.copy(errorMessage = "Too hot for ${quality.label} · cool down first")
            return
        }
        videoOrientation = outputOrientation(r)
        val mic = state.video.microphone && micPermission()
        state = state.copy(video = state.video.copy(stage = RecordingStage.PREPARING, microphone = mic),
            statusMessage = "Preparing ${quality.label}…", errorMessage = null)
        retireSession()
        reconcile()
    }

    private fun prepareRecorder(r: CameraRequests): Boolean {
        val clip = VideoRecorder(appContext, state.video)
        recorder = clip
        return try {
            clip.prepare(r.caps.cameraId, videoOrientation) { message ->
                post { if (recorder === clip) recorderFailed(message) }
            }
            true
        } catch (failure: Throwable) {
            Log.e(DeviceProfile.LOG_TAG, "Recorder preparation failed", failure)
            recorderFailed(if (state.video.microphone) "Recording unavailable · try muted" else "Cannot prepare recording")
            false
        }
    }

    private fun startRecorder() {
        try {
            val format = checkNotNull(state.video.format)
            if (thermalGuard.refresh().blocksVideo(format.quality)) {
                recorderFailed("Too hot to start recording")
                return
            }
            checkNotNull(recorder).start()
            state = state.copy(video = state.video.copy(stage = RecordingStage.RECORDING), statusMessage = null)
            meterTick.run()
        } catch (failure: Throwable) {
            Log.e(DeviceProfile.LOG_TAG, "Recorder start failed", failure)
            recorderFailed("Cannot start recording")
        }
    }

    fun pauseOrResume() = post {
        if (!state.video.active) return@post
        try {
            checkNotNull(recorder).pauseOrResume()
            val stage = if (state.video.stage == RecordingStage.RECORDING) RecordingStage.PAUSED else RecordingStage.RECORDING
            state = state.copy(video = state.video.copy(stage = stage))
            handler.removeCallbacks(meterTick)
            meterTick.run()
        } catch (failure: Throwable) {
            Log.w(DeviceProfile.LOG_TAG, "Pause/resume failed", failure)
            stopVideo("Pause failed · recording stopped")
        }
    }

    private fun stopVideo(reason: String? = null) {
        if (!state.video.active) return
        handler.removeCallbacks(meterTick)
        state = state.copy(video = state.video.copy(stage = RecordingStage.STOPPING, torch = false),
            errorMessage = reason, statusMessage = "Finishing video…")
        retireSession()
        reconcile() // finishRecorder runs after onClosed, or immediately on pause/device loss
    }

    private fun recorderFailed(message: String) {
        // Drop every unpublishable file and recorder surface, including asynchronous prepare failures.
        closeDevice(saveVideo = false)
        state = state.copy(errorMessage = message, video = state.video.copy(torch = false))
        reconcile()
    }

    private fun finishRecorder(save: Boolean) {
        handler.removeCallbacks(meterTick)
        val clip = recorder
        recorder = null
        val result = runCatching { clip?.finish(save) }
        val media = result.getOrNull()
        meter.value = RecordingMeter()
        state = state.copy(video = state.video.copy(stage = RecordingStage.IDLE, torch = false),
            lastSavedMedia = media ?: state.lastSavedMedia,
            statusMessage = if (media != null) "Saved video" else null,
            errorMessage = if (result.isFailure) "Recording could not be saved" else state.errorMessage)
        result.exceptionOrNull()?.let { Log.w(DeviceProfile.LOG_TAG, "Discarded recording", it) }
    }

    private val meterTick = object : Runnable {
        override fun run() {
            val clip = recorder ?: return
            if (!state.video.active || !resumed) return
            meter.value = clip.meter()
            if (state.video.stage == RecordingStage.RECORDING) handler.postDelayed(this, 125L)
        }
    }

    private val thermalTick = object : Runnable {
        override fun run() {
            if (!resumed || released) return
            onThermal(thermalGuard.refresh())
            handler.postDelayed(this, 5_000L)
        }
    }

    private fun onThermal(thermal: ThermalGuardState) {
        if (!resumed || released) return
        state = state.copy(thermalState = thermal)
        val format = state.video.format
        if (state.video.active && format != null && thermal.blocksVideo(format.quality)) {
            stopVideo("Thermal guard · recording stopped")
        }
        if (thermal.burstBlocked) acquiring?.takeIf { it.mode == CaptureMode.NIGHT }?.let {
            abortCapture(it, "Thermal guard · burst cancelled")
        }
        if (leRun != null && (thermal.thermalStatus >= android.os.PowerManager.THERMAL_STATUS_SEVERE ||
                thermal.batteryTempC >= 43f)) {
            finishLongExposure(save = true, message = "Thermal guard · saving Long Exposure")
        }
        if (bracketMachine != null && thermal.burstBlocked) {
            bracketMachine?.onCancel()?.let { handleBracketAction(it) }
        }
    }
}
