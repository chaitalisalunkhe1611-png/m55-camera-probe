package com.m55.camera.engine

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import android.util.Size
import android.view.Surface
import com.m55.camera.night.NightBurstProcessor
import com.m55.camera.night.PreviewAnalyzer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.util.concurrent.Executor
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

class CameraController(
    private val appContext: Context,
) {
    private val cameraManager =
        appContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    private val thermalGuard = ThermalGuard(appContext)
    private val previewAnalyzer = PreviewAnalyzer()

    private val _engineState = MutableStateFlow(CameraEngineState())
    val engineState: StateFlow<CameraEngineState> = _engineState.asStateFlow()

    private val _manualControls = MutableStateFlow(ManualControlsState())
    val manualControls: StateFlow<ManualControlsState> = _manualControls.asStateFlow()

    private val _previewAnalysis = MutableStateFlow(PreviewAnalysisState())
    val previewAnalysis: StateFlow<PreviewAnalysisState> = _previewAnalysis.asStateFlow()

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val computeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val openCloseLock = Semaphore(1)

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var imageReaderThread: HandlerThread? = null
    private var imageReaderHandler: Handler? = null

    @Volatile
    private var isStarted = false

    @Volatile
    private var previewSurface: Surface? = null

    @Volatile
    private var deviceOrientationDeg: Int = 0

    @Volatile
    private var histogramEnabled: Boolean = false

    @Volatile
    private var focusPeakingEnabled: Boolean = false

    @Volatile
    private var analysisSupportedInSession: Boolean = true

    @Volatile
    private var lastAnalysisMs: Long = 0L

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var activeCharacteristics: CameraCharacteristics? = null
    private var activeCapabilities: LensCapabilities? = null
    private var jpegImageReader: ImageReader? = null
    private var rawImageReader: ImageReader? = null
    private var analysisImageReader: ImageReader? = null

    @Volatile
    private var activeMeteringRect: MeteringRectangle? = null

    @Volatile
    private var lastMeteredIso: Int = 200

    @Volatile
    private var lastMeteredExpNs: Long = 16_666_666L

    @Volatile
    private var lastMeteredFocusDist: Float = 0f

    @Volatile
    private var lastTelemetryPushMs: Long = 0L

    // Phase 2 Night Mode burst state (synchronized via nightLock)
    private val nightLock = Any()
    private val nightProcessor = NightBurstProcessor()
    private var nightBurstActive = false
    private var nightTargetFrames = 8
    private var nightReceivedImages = 0
    private var nightResults = mutableListOf<TotalCaptureResult>()
    private var nightBurstCameraId = DeviceProfile.MAIN_CAMERA_ID
    private var nightBurstChars: CameraCharacteristics? = null
    private var nightBurstOrientation = 90
    private var nightBurstStartMs = 0L
    private var nightBurstUseLtm = true

    // Phase 3 AEB (-2, 0, +2 EV) state (synchronized via aebLock)
    private val aebLock = Any()
    private var aebActive = false
    private val aebEvTags = listOf("M2EV", "0EV", "P2EV")
    private val aebRawBuffers = mutableListOf<ByteBuffer>()
    private var aebRawSize: Size = Size(4080, 3072)
    private val aebResults = mutableListOf<TotalCaptureResult>()
    private var aebCenterJpeg: ByteArray? = null
    private var aebCameraId = DeviceProfile.MAIN_CAMERA_ID
    private var aebChars: CameraCharacteristics? = null
    private var aebOrientation = 90

    private val framePairer: FramePairer = FramePairer { paired ->
        ioScope.launch {
            try {
                val saved = MediaStoreSaver.savePairedFrame(appContext, paired)
                _engineState.update {
                    it.copy(
                        isCapturing = false,
                        longExposureMs = 0L,
                        lastSavedMedia = saved,
                        statusMessage = if (saved.hasDng) "Saved RAW + JPG" else "Saved JPG",
                        errorMessage = null,
                    )
                }
            } catch (t: Throwable) {
                Log.e(DeviceProfile.LOG_TAG, "Failed to save capture", t)
                _engineState.update {
                    it.copy(
                        isCapturing = false,
                        longExposureMs = 0L,
                        errorMessage = "Save failed: ${t.message}",
                    )
                }
            } finally {
                framePairer.releaseRawPayload(paired.rawPayload)
            }
        }
    }

    init {
        ioScope.launch {
            val latest = MediaStoreSaver.queryLatestSavedPhoto(appContext)
            if (latest != null) {
                _engineState.update { it.copy(lastSavedMedia = latest) }
            }
        }
        ioScope.launch {
            thermalGuard.state.collectLatest { thermal ->
                _engineState.update { it.copy(thermalState = thermal) }
            }
        }
    }

    fun updateDeviceOrientation(degrees: Int) {
        deviceOrientationDeg = ((degrees % 360) + 360) % 360
    }

    fun setAnalysisFlags(histogram: Boolean, focusPeaking: Boolean) {
        val prevAny = histogramEnabled || focusPeakingEnabled
        histogramEnabled = histogram
        focusPeakingEnabled = focusPeaking
        val nowAny = histogram || focusPeaking
        if (!nowAny) {
            _previewAnalysis.value = PreviewAnalysisState()
        } else if (!focusPeaking) {
            _previewAnalysis.update { it.copy(peakingBitmap = null) }
        } else if (!histogram) {
            _previewAnalysis.update { it.copy(histogramBins = null) }
        }
        if (prevAny != nowAny) {
            cameraHandler?.post { updateRepeatingPreviewInternal() }
        }
    }

    fun start() {
        if (isStarted) return
        isStarted = true
        thermalGuard.start()
        startThreads()
        cameraHandler?.post { openActiveCameraInternal() }
    }

    fun stop() {
        isStarted = false
        thermalGuard.stop()
        cancelNightBurstLocked()
        cancelAebLocked()
        val handler = cameraHandler
        if (handler != null) {
            val latch = Semaphore(0)
            handler.post {
                closeCameraInternal()
                latch.release()
            }
            if (!latch.tryAcquire(2500L, TimeUnit.MILLISECONDS)) {
                Log.w(DeviceProfile.LOG_TAG, "Timed out waiting for camera close on CameraThread")
            }
        } else {
            closeCameraInternal()
        }
        stopThreads()
    }

    fun release() {
        stop()
        nightProcessor.close()
        ioScope.cancel()
        computeScope.cancel()
    }

    fun onPreviewSurfaceReady(surface: Surface) {
        previewSurface = surface
        if (isStarted) {
            cameraHandler?.post {
                if (cameraDevice == null) {
                    openActiveCameraInternal()
                } else if (captureSession == null) {
                    createCaptureSessionInternal()
                }
            }
        }
    }

    fun onPreviewSurfaceDestroyed() {
        previewSurface = null
        cameraHandler?.post { closeSessionOnlyInternal() }
    }

    fun setCaptureMode(mode: CaptureMode) {
        if (_engineState.value.isCapturing) return
        _engineState.update {
            val effectiveNight = minOf(it.nightFrameCount, it.thermalState.maxNightFrames)
            val msg = when (mode) {
                CaptureMode.PHOTO -> "Photo Mode"
                CaptureMode.NIGHT -> "Night Mode (${effectiveNight}x RAW + ${if (it.localToneMappingEnabled) "LTM" else "Filmic"})"
                CaptureMode.AEB -> "AEB Mode (3x RAW: -2, 0, +2 EV)"
            }
            it.copy(
                captureMode = mode,
                statusMessage = msg,
                errorMessage = null,
            )
        }
    }

    fun toggleNightFrameCount() {
        if (_engineState.value.isCapturing) return
        _engineState.update {
            val next = if (it.nightFrameCount == 8) 6 else 8
            val capped = minOf(next, it.thermalState.maxNightFrames)
            val msg = if (capped < next) {
                "Thermal guard active: capped to ${capped}F"
            } else {
                "Night Burst: ${next} frames"
            }
            it.copy(nightFrameCount = next, statusMessage = msg)
        }
    }

    fun toggleLocalToneMapping() {
        if (_engineState.value.isCapturing) return
        _engineState.update {
            val next = !it.localToneMappingEnabled
            it.copy(
                localToneMappingEnabled = next,
                statusMessage = if (next) "Local Tone Mapping: ON (4-level HDR+)" else "Local Tone Mapping: OFF (Filmic)",
            )
        }
    }

    fun applyPreset(
        name: String,
        mode: CaptureMode,
        format: CaptureFormat,
        controls: ManualControlsState,
    ) {
        if (_engineState.value.isCapturing) return
        _manualControls.value = controls
        _engineState.update {
            it.copy(
                captureMode = mode,
                captureFormat = format,
                statusMessage = "Preset applied: $name",
                errorMessage = null,
            )
        }
        cameraHandler?.post { updateRepeatingPreviewInternal() }
    }

    fun switchLens() {
        if (_engineState.value.isCapturing) return
        val nextLens = if (_engineState.value.activeLens == CameraLens.MAIN) {
            CameraLens.FRONT
        } else {
            CameraLens.MAIN
        }
        _engineState.update {
            it.copy(
                activeLens = nextLens,
                focusReticle = null,
                statusMessage = "Switching to ${nextLens.label}",
                errorMessage = null,
            )
        }
        _manualControls.value = ManualControlsState()
        activeMeteringRect = null
        analysisSupportedInSession = true

        if (isStarted) {
            cameraHandler?.post {
                closeCameraInternal()
                openActiveCameraInternal()
            }
        }
    }

    fun toggleCaptureFormat() {
        val next = if (_engineState.value.captureFormat == CaptureFormat.RAW_AND_JPEG) {
            CaptureFormat.JPEG
        } else {
            CaptureFormat.RAW_AND_JPEG
        }
        _engineState.update { it.copy(captureFormat = next) }
    }

    fun updateManualControls(transform: (ManualControlsState) -> ManualControlsState) {
        _manualControls.update(transform)
        cameraHandler?.post { updateRepeatingPreviewInternal() }
    }

    fun toggleAeAfLock() {
        _manualControls.update { it.copy(aeAfLocked = !it.aeAfLocked) }
        val locked = _manualControls.value.aeAfLocked
        _engineState.update { state ->
            state.copy(
                focusReticle = state.focusReticle?.copy(locked = locked),
                statusMessage = if (locked) "AE/AF Locked" else "AE/AF Unlocked",
            )
        }
        cameraHandler?.post { updateRepeatingPreviewInternal() }
    }

    fun tapToFocus(normX: Float, normY: Float) {
        val caps = activeCapabilities ?: return
        val chars = activeCharacteristics ?: return
        val activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return

        val rect = computeMeteringRect(
            normX = normX.coerceIn(0f, 1f),
            normY = normY.coerceIn(0f, 1f),
            activeArray = activeArray,
            sensorOrientation = caps.sensorOrientation,
            isFront = caps.lensFacing == CameraCharacteristics.LENS_FACING_FRONT,
        )
        activeMeteringRect = rect

        if (caps.hasAutoFocus && _manualControls.value.focusDistance != null) {
            _manualControls.update { it.copy(focusDistance = null) }
        }

        _engineState.update {
            it.copy(
                focusReticle = FocusReticleState(
                    normX = normX.coerceIn(0f, 1f),
                    normY = normY.coerceIn(0f, 1f),
                    locked = _manualControls.value.aeAfLocked,
                    timestampMs = System.currentTimeMillis(),
                ),
            )
        }

        cameraHandler?.post { triggerTapFocusInternal() }
    }

    fun capturePhoto() {
        if (_engineState.value.isCapturing) return
        when (_engineState.value.captureMode) {
            CaptureMode.NIGHT -> cameraHandler?.post { triggerNightBurstInternal() }
            CaptureMode.AEB -> cameraHandler?.post { triggerAebBurstInternal() }
            CaptureMode.PHOTO -> cameraHandler?.post { triggerStillCaptureInternal() }
        }
    }

    // -----------------------------------------------------------------------
    // Internal CameraThread operations
    // -----------------------------------------------------------------------

    private fun startThreads() {
        if (cameraThread == null) {
            cameraThread = HandlerThread(
                "M55CameraThread",
                Process.THREAD_PRIORITY_URGENT_DISPLAY,
            ).apply { start() }
            cameraHandler = Handler(cameraThread!!.looper)
        }
        if (imageReaderThread == null) {
            imageReaderThread = HandlerThread("M55ImageReaderThread").apply { start() }
            imageReaderHandler = Handler(imageReaderThread!!.looper)
        }
    }

    private fun stopThreads() {
        cameraThread?.quitSafely()
        try {
            cameraThread?.join(1500L)
        } catch (_: InterruptedException) {
        }
        cameraThread = null
        cameraHandler = null

        imageReaderThread?.quitSafely()
        try {
            imageReaderThread?.join(1500L)
        } catch (_: InterruptedException) {
        }
        imageReaderThread = null
        imageReaderHandler = null
    }

    @SuppressLint("MissingPermission")
    private fun openActiveCameraInternal() {
        if (!isStarted) return
        val lens = _engineState.value.activeLens
        val cameraId = lens.cameraId

        if (!openCloseLock.tryAcquire(2500L, TimeUnit.MILLISECONDS)) {
            Log.e(DeviceProfile.LOG_TAG, "Timeout acquiring openCloseLock for camera ID $cameraId")
            return
        }

        try {
            val chars = cameraManager.getCameraCharacteristics(cameraId)
            val caps = LensCapabilities.fromCharacteristics(cameraId, lens, chars)
            activeCharacteristics = chars
            activeCapabilities = caps

            _engineState.update {
                it.copy(
                    capabilities = caps,
                    previewSize = caps.previewSize,
                    errorMessage = null,
                )
            }

            Log.i(
                DeviceProfile.LOG_TAG,
                "Opening camera ID '$cameraId' (${lens.label}): preview=${caps.previewSize}, " +
                    "analysis=${caps.analysisSize}, jpeg=${caps.jpegSize}, raw=${caps.rawSize}",
            )

            cameraManager.openCamera(
                cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        Log.i(DeviceProfile.LOG_TAG, "openCamera('$cameraId') SUCCESS")
                        cameraDevice = camera
                        openCloseLock.release()
                        _engineState.update { it.copy(isCameraOpen = true, errorMessage = null) }
                        if (isStarted && previewSurface != null) {
                            createCaptureSessionInternal()
                        }
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        Log.w(DeviceProfile.LOG_TAG, "Camera ID '$cameraId' onDisconnected")
                        openCloseLock.release()
                        camera.close()
                        if (cameraDevice === camera) cameraDevice = null
                        _engineState.update {
                            it.copy(
                                isCameraOpen = false,
                                isCapturing = false,
                                burstProgress = BurstProgress(),
                                errorMessage = "Camera disconnected",
                            )
                        }
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        Log.e(DeviceProfile.LOG_TAG, "Camera ID '$cameraId' onError($error)")
                        openCloseLock.release()
                        camera.close()
                        if (cameraDevice === camera) cameraDevice = null
                        _engineState.update {
                            it.copy(
                                isCameraOpen = false,
                                isCapturing = false,
                                burstProgress = BurstProgress(),
                                errorMessage = "Camera error ($error) on ID $cameraId",
                            )
                        }
                    }
                },
                cameraHandler,
            )
        } catch (e: CameraAccessException) {
            openCloseLock.release()
            Log.e(DeviceProfile.LOG_TAG, "CameraAccessException opening ID '$cameraId'", e)
            _engineState.update { it.copy(errorMessage = "Camera access error: ${e.message}") }
        } catch (e: SecurityException) {
            openCloseLock.release()
            Log.e(DeviceProfile.LOG_TAG, "SecurityException opening ID '$cameraId'", e)
            _engineState.update { it.copy(errorMessage = "Camera permission denied") }
        } catch (e: IllegalArgumentException) {
            openCloseLock.release()
            Log.e(DeviceProfile.LOG_TAG, "IllegalArgumentException opening ID '$cameraId'", e)
            _engineState.update { it.copy(errorMessage = "Invalid camera ID '$cameraId'") }
        }
    }

    private fun createCaptureSessionInternal() {
        val device = cameraDevice ?: return
        val surface = previewSurface ?: return
        val caps = activeCapabilities ?: return
        val irHandler = imageReaderHandler ?: return

        closeSessionOnlyInternal()

        try {
            jpegImageReader = ImageReader.newInstance(
                caps.jpegSize.width,
                caps.jpegSize.height,
                ImageFormat.JPEG,
                4,
            ).apply {
                setOnImageAvailableListener({ reader ->
                    val img = reader.acquireNextImage() ?: return@setOnImageAvailableListener
                    val isAeb = synchronized(aebLock) { aebActive }
                    if (isAeb) {
                        onAebJpegImageAvailable(img)
                    } else {
                        framePairer.onJpegImageAvailable(img)
                    }
                }, irHandler)
            }

            val outputs = mutableListOf(
                OutputConfiguration(surface),
                OutputConfiguration(jpegImageReader!!.surface),
            )

            val rawSize = caps.rawSize
            if (rawSize != null) {
                rawImageReader = ImageReader.newInstance(
                    rawSize.width,
                    rawSize.height,
                    ImageFormat.RAW_SENSOR,
                    4,
                ).apply {
                    setOnImageAvailableListener({ reader ->
                        val img = reader.acquireNextImage() ?: return@setOnImageAvailableListener
                        val isNight = synchronized(nightLock) { nightBurstActive }
                        val isAeb = synchronized(aebLock) { aebActive }
                        when {
                            isNight -> onNightRawImageAvailable(img)
                            isAeb -> onAebRawImageAvailable(img)
                            else -> framePairer.onRawImageAvailable(img)
                        }
                    }, irHandler)
                }
                outputs.add(OutputConfiguration(rawImageReader!!.surface))
            }

            val analysisSize = caps.analysisSize
            val includeAnalysis = analysisSupportedInSession && analysisSize != null
            if (includeAnalysis && analysisSize != null) {
                analysisImageReader = ImageReader.newInstance(
                    analysisSize.width,
                    analysisSize.height,
                    ImageFormat.YUV_420_888,
                    2,
                ).apply {
                    setOnImageAvailableListener({ reader ->
                        val img = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                        onAnalysisYuvAvailable(img, caps)
                    }, irHandler)
                }
                outputs.add(OutputConfiguration(analysisImageReader!!.surface))
            }

            val handler = cameraHandler ?: return
            val executor = Executor { command -> handler.post(command) }

            val sessionConfig = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                outputs,
                executor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (cameraDevice == null || !isStarted) {
                            session.close()
                            return
                        }
                        Log.i(
                            DeviceProfile.LOG_TAG,
                            "CaptureSession configured for ID '${caps.cameraId}' (analysis=$includeAnalysis)",
                        )
                        captureSession = session
                        updateRepeatingPreviewInternal()
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        if (includeAnalysis) {
                            Log.w(
                                DeviceProfile.LOG_TAG,
                                "4-surface session failed on ID '${caps.cameraId}', falling back without YUV analysis",
                            )
                            analysisSupportedInSession = false
                            createCaptureSessionInternal()
                            return
                        }
                        Log.e(
                            DeviceProfile.LOG_TAG,
                            "CaptureSession configure FAILED for ID '${caps.cameraId}'",
                        )
                        _engineState.update {
                            it.copy(errorMessage = "Session configuration failed on ID ${caps.cameraId}")
                        }
                    }
                },
            )
            device.createCaptureSession(sessionConfig)
        } catch (e: CameraAccessException) {
            Log.e(DeviceProfile.LOG_TAG, "CameraAccessException creating session", e)
            _engineState.update { it.copy(errorMessage = "Session error: ${e.message}") }
        } catch (e: IllegalStateException) {
            Log.e(DeviceProfile.LOG_TAG, "IllegalStateException creating session", e)
        }
    }

    private fun onAnalysisYuvAvailable(image: Image, caps: LensCapabilities) {
        val wantHist = histogramEnabled
        val wantPeak = focusPeakingEnabled
        val now = System.currentTimeMillis()
        if ((!wantHist && !wantPeak) || _engineState.value.isCapturing || (now - lastAnalysisMs < 95L)) {
            image.close()
            return
        }
        lastAnalysisMs = now

        val result = previewAnalyzer.analyzeAndClose(
            image = image,
            sensorOrientation = caps.sensorOrientation,
            isFront = caps.lensFacing == CameraCharacteristics.LENS_FACING_FRONT,
            computeHistogram = wantHist,
            computePeaking = wantPeak,
        )
        if (result != null) {
            _previewAnalysis.value = PreviewAnalysisState(
                histogramBins = result.histogramBins,
                peakingBitmap = result.peakingBitmap,
                frameId = now,
            )
        }
    }

    private fun applyControlsToRequest(
        builder: CaptureRequest.Builder,
        caps: LensCapabilities,
        isStillCapture: Boolean,
    ) {
        val controls = _manualControls.value

        if (controls.isManualExposure) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            val iso = (controls.iso ?: lastMeteredIso)
                .coerceIn(caps.isoRange.lower, caps.isoRange.upper)
            val expNs = (controls.exposureTimeNs ?: lastMeteredExpNs)
                .coerceIn(caps.exposureTimeRangeNs.lower, caps.exposureTimeRangeNs.upper)
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, expNs)
            if (!isStillCapture && expNs > 100_000_000L) {
                builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, 100_000_000L)
            }
        } else {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            builder.set(
                CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,
                controls.evIndex.coerceIn(caps.evRange.lower, caps.evRange.upper),
            )
            builder.set(CaptureRequest.CONTROL_AE_LOCK, controls.aeAfLocked)
        }

        if (caps.hasAutoFocus) {
            val manualFocus = controls.focusDistance
            if (manualFocus != null) {
                builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                builder.set(
                    CaptureRequest.LENS_FOCUS_DISTANCE,
                    manualFocus.coerceIn(0f, caps.minFocusDistance),
                )
            } else if (controls.aeAfLocked) {
                builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
            } else {
                builder.set(
                    CaptureRequest.CONTROL_AF_MODE,
                    CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE,
                )
            }
        } else {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
        }

        val meterRect = activeMeteringRect
        if (meterRect != null) {
            if (caps.maxAfRegions > 0 && caps.hasAutoFocus && controls.focusDistance == null) {
                builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(meterRect))
            }
            if (caps.maxAeRegions > 0 && !controls.isManualExposure) {
                builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(meterRect))
            }
        }

        when (controls.wbMode) {
            WhiteBalanceMode.AUTO -> {
                builder.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)
            }
            WhiteBalanceMode.DAYLIGHT -> {
                builder.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT)
            }
            WhiteBalanceMode.CLOUDY -> {
                builder.set(
                    CaptureRequest.CONTROL_AWB_MODE,
                    CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT,
                )
            }
            WhiteBalanceMode.TUNGSTEN -> {
                builder.set(
                    CaptureRequest.CONTROL_AWB_MODE,
                    CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT,
                )
            }
            WhiteBalanceMode.FLUORESCENT -> {
                builder.set(
                    CaptureRequest.CONTROL_AWB_MODE,
                    CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT,
                )
            }
            WhiteBalanceMode.MANUAL -> {
                builder.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_OFF)
                builder.set(
                    CaptureRequest.COLOR_CORRECTION_MODE,
                    CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX,
                )
                builder.set(
                    CaptureRequest.COLOR_CORRECTION_GAINS,
                    ColorTemperature.kelvinToRggbGains(controls.wbKelvin),
                )
            }
        }
    }

    private fun updateRepeatingPreviewInternal() {
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        val surface = previewSurface ?: return
        val caps = activeCapabilities ?: return

        try {
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(surface)
                val analysisReader = analysisImageReader
                if (analysisReader != null && (histogramEnabled || focusPeakingEnabled)) {
                    addTarget(analysisReader.surface)
                }
            }
            applyControlsToRequest(builder, caps, isStillCapture = false)
            session.setRepeatingRequest(builder.build(), previewCaptureCallback, cameraHandler)
        } catch (e: CameraAccessException) {
            Log.e(DeviceProfile.LOG_TAG, "Failed to update repeating preview", e)
        } catch (e: IllegalStateException) {
            Log.w(DeviceProfile.LOG_TAG, "Session closed during preview update")
        }
    }

    private fun triggerTapFocusInternal() {
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        val surface = previewSurface ?: return
        val caps = activeCapabilities ?: return

        try {
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(surface)
            }
            applyControlsToRequest(builder, caps, isStillCapture = false)
            if (caps.hasAutoFocus && _manualControls.value.focusDistance == null) {
                builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
                builder.set(
                    CaptureRequest.CONTROL_AF_TRIGGER,
                    CameraMetadata.CONTROL_AF_TRIGGER_START,
                )
            }
            if (!_manualControls.value.isManualExposure) {
                builder.set(
                    CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER,
                    CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_START,
                )
            }
            session.capture(builder.build(), previewCaptureCallback, cameraHandler)
            updateRepeatingPreviewInternal()
        } catch (e: CameraAccessException) {
            Log.e(DeviceProfile.LOG_TAG, "Tap-to-focus failed", e)
        } catch (e: IllegalStateException) {
            Log.w(DeviceProfile.LOG_TAG, "Session closed during tap-to-focus")
        }
    }

    // -----------------------------------------------------------------------
    // Phase 1 Single Still Capture (JPEG or RAW+JPEG)
    // -----------------------------------------------------------------------

    private fun triggerStillCaptureInternal() {
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        val caps = activeCapabilities ?: return
        val chars = activeCharacteristics ?: return
        val jpegReader = jpegImageReader ?: return

        val wantRaw = _engineState.value.captureFormat == CaptureFormat.RAW_AND_JPEG &&
            rawImageReader != null
        val jpegOrientation = computeJpegOrientation(
            sensorOrientation = caps.sensorOrientation,
            deviceOrientation = deviceOrientationDeg,
            isFront = caps.lensFacing == CameraCharacteristics.LENS_FACING_FRONT,
        )

        val expectedExpMs = (_manualControls.value.exposureTimeNs ?: lastMeteredExpNs) / 1_000_000L
        _engineState.update {
            it.copy(
                isCapturing = true,
                longExposureMs = if (expectedExpMs >= 500L) expectedExpMs else 0L,
                errorMessage = null,
            )
        }

        try {
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(jpegReader.surface)
                if (wantRaw) {
                    addTarget(rawImageReader!!.surface)
                }
                set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
                set(CaptureRequest.JPEG_QUALITY, 97.toByte())
            }
            applyControlsToRequest(builder, caps, isStillCapture = true)

            val meta = FramePairer.CaptureRequestMeta(
                cameraId = caps.cameraId,
                expectRaw = wantRaw,
                jpegOrientation = jpegOrientation,
                characteristics = chars,
            )

            session.capture(
                builder.build(),
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureStarted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        timestamp: Long,
                        frameNumber: Long,
                    ) {
                        framePairer.onCaptureStarted(timestamp, meta)
                    }

                    override fun onCaptureCompleted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult,
                    ) {
                        val ts = result.get(CaptureResult.SENSOR_TIMESTAMP)
                        if (ts != null) {
                            framePairer.onCaptureCompleted(ts, result)
                        } else {
                            _engineState.update {
                                it.copy(isCapturing = false, longExposureMs = 0L)
                            }
                        }
                    }

                    override fun onCaptureFailed(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        failure: CaptureFailure,
                    ) {
                        Log.e(DeviceProfile.LOG_TAG, "Still capture failed: ${failure.reason}")
                        _engineState.update {
                            it.copy(
                                isCapturing = false,
                                longExposureMs = 0L,
                                errorMessage = "Capture failed (reason=${failure.reason})",
                            )
                        }
                    }
                },
                cameraHandler,
            )
        } catch (e: CameraAccessException) {
            Log.e(DeviceProfile.LOG_TAG, "CameraAccessException on still capture", e)
            _engineState.update {
                it.copy(
                    isCapturing = false,
                    longExposureMs = 0L,
                    errorMessage = "Capture failed: ${e.message}",
                )
            }
        } catch (e: IllegalStateException) {
            Log.e(DeviceProfile.LOG_TAG, "IllegalStateException on still capture", e)
            _engineState.update { it.copy(isCapturing = false, longExposureMs = 0L) }
        }
    }

    // -----------------------------------------------------------------------
    // Phase 2/3 Night Mode: Thermal-Guarded RAW Burst -> C++20 NEON + LTM Merge
    // -----------------------------------------------------------------------

    private fun triggerNightBurstInternal() {
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        val caps = activeCapabilities ?: return
        val chars = activeCharacteristics ?: return
        val rawReader = rawImageReader
        val rawSize = caps.rawSize
        if (rawReader == null || rawSize == null) {
            _engineState.update { it.copy(errorMessage = "RAW_SENSOR unavailable on this lens") }
            return
        }

        val thermal = thermalGuard.refresh()
        if (thermal.burstBlocked) {
            _engineState.update {
                it.copy(errorMessage = "Thermal guard: device too hot (${thermal.batteryTempC}C) for Night burst")
            }
            return
        }

        val requestedFrames = _engineState.value.nightFrameCount.coerceIn(4, 8)
        val frameCount = minOf(requestedFrames, thermal.maxNightFrames)
        val useLtm = _engineState.value.localToneMappingEnabled
        val controls = _manualControls.value

        val baseIso = controls.iso ?: lastMeteredIso
        val baseExpNs = controls.exposureTimeNs ?: lastMeteredExpNs
        val (burstIso, burstExpNs) = if (controls.isManualExposure) {
            baseIso.coerceIn(caps.isoRange.lower, caps.isoRange.upper) to
                baseExpNs.coerceIn(caps.exposureTimeRangeNs.lower, caps.exposureTimeRangeNs.upper)
        } else {
            val targetExp = (baseExpNs * 0.71).toLong()
                .coerceIn(
                    caps.exposureTimeRangeNs.lower,
                    minOf(caps.exposureTimeRangeNs.upper, DeviceProfile.NIGHT_HANDHELD_MAX_EXP_NS),
                )
            val scale = if (targetExp > 0L) (baseExpNs * 0.71) / targetExp.toDouble() else 1.0
            val targetIso = (baseIso * scale).roundToInt()
                .coerceIn(caps.isoRange.lower, caps.isoRange.upper)
            targetIso to targetExp
        }

        val orientation = computeJpegOrientation(
            sensorOrientation = caps.sensorOrientation,
            deviceOrientation = deviceOrientationDeg,
            isFront = caps.lensFacing == CameraCharacteristics.LENS_FACING_FRONT,
        )

        val estNoiseSigma = (6.0f + (burstIso / 400.0f) * 3.5f).coerceIn(8.0f, 36.0f)

        synchronized(nightLock) {
            nightProcessor.beginBurst(
                rawSize = rawSize,
                maxFrames = frameCount,
                blackLevel = caps.blackLevel,
                whiteLevel = caps.whiteLevel,
                noiseSigma = estNoiseSigma,
            )
            nightBurstActive = true
            nightTargetFrames = frameCount
            nightReceivedImages = 0
            nightResults.clear()
            nightBurstCameraId = caps.cameraId
            nightBurstChars = chars
            nightBurstOrientation = orientation
            nightBurstStartMs = System.currentTimeMillis()
            nightBurstUseLtm = useLtm
        }

        _engineState.update {
            it.copy(
                isCapturing = true,
                burstProgress = BurstProgress(
                    active = true,
                    phaseLabel = "Capturing 0/$frameCount — Hold steady",
                    framesCaptured = 0,
                    totalFrames = frameCount,
                    isAeb = false,
                ),
                errorMessage = null,
            )
        }

        try {
            val requests = List(frameCount) {
                device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(rawReader.surface)
                    set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                    set(CaptureRequest.SENSOR_SENSITIVITY, burstIso)
                    set(CaptureRequest.SENSOR_EXPOSURE_TIME, burstExpNs)
                    set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                    if (caps.hasAutoFocus) {
                        val focusDist = (controls.focusDistance ?: lastMeteredFocusDist)
                            .coerceIn(0f, caps.minFocusDistance)
                        set(CaptureRequest.LENS_FOCUS_DISTANCE, focusDist)
                    }
                    set(CaptureRequest.CONTROL_AWB_LOCK, true)
                    set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_OFF)
                    set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)
                }.build()
            }

            Log.i(
                DeviceProfile.LOG_TAG,
                "Starting Night Burst on ID '${caps.cameraId}': ${frameCount}x RAW (ltm=$useLtm), " +
                    "ISO=$burstIso, exp=${burstExpNs / 1_000_000.0}ms",
            )

            session.captureBurst(
                requests,
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult,
                    ) {
                        var shouldMerge = false
                        synchronized(nightLock) {
                            if (!nightBurstActive) return
                            nightResults.add(result)
                            if (nightResults.size >= nightTargetFrames &&
                                nightReceivedImages >= nightTargetFrames
                            ) {
                                nightBurstActive = false
                                shouldMerge = true
                            }
                        }
                        if (shouldMerge) {
                            launchNightMerge()
                        }
                    }

                    override fun onCaptureFailed(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        failure: CaptureFailure,
                    ) {
                        Log.w(DeviceProfile.LOG_TAG, "Night burst frame failed: ${failure.reason}")
                    }
                },
                cameraHandler,
            )
        } catch (e: CameraAccessException) {
            Log.e(DeviceProfile.LOG_TAG, "Night burst captureBurst failed", e)
            cancelNightBurstLocked()
            _engineState.update {
                it.copy(
                    isCapturing = false,
                    burstProgress = BurstProgress(),
                    errorMessage = "Night burst failed: ${e.message}",
                )
            }
        } catch (e: IllegalStateException) {
            Log.e(DeviceProfile.LOG_TAG, "Session closed during Night burst", e)
            cancelNightBurstLocked()
            _engineState.update {
                it.copy(isCapturing = false, burstProgress = BurstProgress())
            }
        }
    }

    private fun onNightRawImageAvailable(image: Image) {
        var count = 0
        var target = 8
        var shouldMerge = false

        synchronized(nightLock) {
            if (!nightBurstActive) {
                image.close()
                return
            }
            count = nightProcessor.addFrameAndClose(image)
            nightReceivedImages = count
            target = nightTargetFrames
            if (nightReceivedImages >= nightTargetFrames && nightResults.size >= nightTargetFrames) {
                nightBurstActive = false
                shouldMerge = true
            }
        }

        _engineState.update {
            it.copy(
                burstProgress = BurstProgress(
                    active = true,
                    phaseLabel = if (shouldMerge) {
                        "Aligning & Merging ${target}x RAW..."
                    } else {
                        "Capturing $count/$target — Hold steady"
                    },
                    framesCaptured = count,
                    totalFrames = target,
                    isAeb = false,
                ),
            )
        }

        if (shouldMerge) {
            launchNightMerge()
        }
    }

    private fun launchNightMerge() {
        val resultsSnapshot: List<TotalCaptureResult>
        val cameraId: String
        val chars: CameraCharacteristics
        val orientation: Int
        val startMs: Long
        val totalFrames: Int
        val useLtm: Boolean

        synchronized(nightLock) {
            resultsSnapshot = nightResults.toList()
            cameraId = nightBurstCameraId
            chars = nightBurstChars ?: return
            orientation = nightBurstOrientation
            startMs = nightBurstStartMs
            totalFrames = nightReceivedImages
            useLtm = nightBurstUseLtm
        }

        computeScope.launch {
            try {
                val firstResult = resultsSnapshot.firstOrNull()
                val gains = firstResult?.get(CaptureResult.COLOR_CORRECTION_GAINS)
                val rGain = gains?.red?.coerceIn(0.8f, 3.5f) ?: 1.6f
                val gGain = gains?.let { 0.5f * (it.greenEven + it.greenOdd) }?.coerceIn(0.8f, 1.5f) ?: 1.0f
                val bGain = gains?.blue?.coerceIn(0.8f, 3.5f) ?: 1.6f

                val mergeStart = System.currentTimeMillis()
                val output = nightProcessor.mergeAndFinish(rGain, gGain, bGain, useLtm)
                val mergeMs = System.currentTimeMillis() - mergeStart

                if (output == null) {
                    _engineState.update {
                        it.copy(
                            isCapturing = false,
                            burstProgress = BurstProgress(),
                            errorMessage = "Night merge returned no output",
                        )
                    }
                    return@launch
                }

                val refResult = resultsSnapshot.getOrElse(output.referenceFrameIndex) {
                    resultsSnapshot.first()
                }

                _engineState.update {
                    it.copy(
                        burstProgress = it.burstProgress.copy(phaseLabel = "Saving Night DNG + JPG..."),
                    )
                }

                val saved = MediaStoreSaver.saveNightMerge(
                    context = appContext,
                    cameraId = cameraId,
                    characteristics = chars,
                    referenceResult = refResult,
                    mergeOutput = output,
                    jpegOrientation = orientation,
                    frameCount = totalFrames,
                )

                val totalSec = (System.currentTimeMillis() - startMs) / 1000.0
                _engineState.update {
                    it.copy(
                        isCapturing = false,
                        burstProgress = BurstProgress(),
                        lastSavedMedia = saved,
                        statusMessage = String.format(
                            java.util.Locale.US,
                            "Night %dF %s saved (%.1fs)",
                            totalFrames,
                            if (useLtm) "LTM" else "Filmic",
                            totalSec,
                        ),
                        errorMessage = null,
                    )
                }
                Log.i(
                    DeviceProfile.LOG_TAG,
                    "Night merge complete: merge=${mergeMs}ms, total=${totalSec}s",
                )
            } catch (t: Throwable) {
                Log.e(DeviceProfile.LOG_TAG, "Night Mode merge/save failed", t)
                _engineState.update {
                    it.copy(
                        isCapturing = false,
                        burstProgress = BurstProgress(),
                        errorMessage = "Night merge failed: ${t.message}",
                    )
                }
            }
        }
    }

    // -----------------------------------------------------------------------
    // Phase 3 AEB: 3-Frame (-2, 0, +2 EV) RAW Bracketing Burst
    // -----------------------------------------------------------------------

    private fun triggerAebBurstInternal() {
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        val caps = activeCapabilities ?: return
        val chars = activeCharacteristics ?: return
        val rawReader = rawImageReader
        val jpegReader = jpegImageReader
        val rawSize = caps.rawSize
        if (rawReader == null || rawSize == null || jpegReader == null) {
            _engineState.update { it.copy(errorMessage = "RAW_SENSOR unavailable for AEB") }
            return
        }

        val controls = _manualControls.value
        val baseIso = (controls.iso ?: lastMeteredIso).coerceIn(caps.isoRange.lower, caps.isoRange.upper)
        val baseExpNs = (controls.exposureTimeNs ?: lastMeteredExpNs)
            .coerceIn(caps.exposureTimeRangeNs.lower, caps.exposureTimeRangeNs.upper)

        // Compute (-2 EV = 0.25x, 0 EV = 1.0x, +2 EV = 4.0x) exposure pairs
        val brackets = listOf(0.25, 1.0, 4.0).map { mult ->
            val maxExp = if (controls.isManualExposure) {
                caps.exposureTimeRangeNs.upper
            } else {
                minOf(caps.exposureTimeRangeNs.upper, DeviceProfile.AEB_MAX_EXP_NS)
            }
            val desiredExp = (baseExpNs * mult).toLong()
            val clampedExp = desiredExp.coerceIn(caps.exposureTimeRangeNs.lower, maxExp)
            val remainingMult = if (clampedExp > 0L) (baseExpNs * mult) / clampedExp.toDouble() else 1.0
            val clampedIso = (baseIso * remainingMult).roundToInt()
                .coerceIn(caps.isoRange.lower, caps.isoRange.upper)
            clampedIso to clampedExp
        }

        val orientation = computeJpegOrientation(
            sensorOrientation = caps.sensorOrientation,
            deviceOrientation = deviceOrientationDeg,
            isFront = caps.lensFacing == CameraCharacteristics.LENS_FACING_FRONT,
        )

        synchronized(aebLock) {
            aebActive = true
            aebRawBuffers.clear()
            aebResults.clear()
            aebCenterJpeg = null
            aebRawSize = rawSize
            aebCameraId = caps.cameraId
            aebChars = chars
            aebOrientation = orientation
        }

        _engineState.update {
            it.copy(
                isCapturing = true,
                burstProgress = BurstProgress(
                    active = true,
                    phaseLabel = "AEB Capturing 0/3 (-2, 0, +2 EV)...",
                    framesCaptured = 0,
                    totalFrames = 3,
                    isAeb = true,
                ),
                errorMessage = null,
            )
        }

        try {
            val requests = brackets.mapIndexed { idx, (iso, expNs) ->
                device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(rawReader.surface)
                    if (idx == 1) {
                        addTarget(jpegReader.surface)
                        set(CaptureRequest.JPEG_ORIENTATION, orientation)
                        set(CaptureRequest.JPEG_QUALITY, 95.toByte())
                    }
                    set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                    set(CaptureRequest.SENSOR_SENSITIVITY, iso)
                    set(CaptureRequest.SENSOR_EXPOSURE_TIME, expNs)
                    set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                    if (caps.hasAutoFocus) {
                        val focusDist = (controls.focusDistance ?: lastMeteredFocusDist)
                            .coerceIn(0f, caps.minFocusDistance)
                        set(CaptureRequest.LENS_FOCUS_DISTANCE, focusDist)
                    }
                    set(CaptureRequest.CONTROL_AWB_LOCK, true)
                }.build()
            }

            Log.i(
                DeviceProfile.LOG_TAG,
                "Starting AEB 3x RAW burst on ID '${caps.cameraId}': $brackets",
            )

            session.captureBurst(
                requests,
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult,
                    ) {
                        var shouldSave = false
                        synchronized(aebLock) {
                            if (!aebActive) return
                            aebResults.add(result)
                            if (aebResults.size >= 3 && aebRawBuffers.size >= 3 && aebCenterJpeg != null) {
                                aebActive = false
                                shouldSave = true
                            }
                        }
                        if (shouldSave) launchAebSave()
                    }

                    override fun onCaptureFailed(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        failure: CaptureFailure,
                    ) {
                        Log.w(DeviceProfile.LOG_TAG, "AEB frame failed: ${failure.reason}")
                    }
                },
                cameraHandler,
            )
        } catch (e: CameraAccessException) {
            Log.e(DeviceProfile.LOG_TAG, "AEB captureBurst failed", e)
            cancelAebLocked()
            _engineState.update {
                it.copy(
                    isCapturing = false,
                    burstProgress = BurstProgress(),
                    errorMessage = "AEB failed: ${e.message}",
                )
            }
        } catch (e: IllegalStateException) {
            Log.e(DeviceProfile.LOG_TAG, "Session closed during AEB", e)
            cancelAebLocked()
            _engineState.update { it.copy(isCapturing = false, burstProgress = BurstProgress()) }
        }
    }

    private fun onAebRawImageAvailable(image: Image) {
        var count = 0
        var shouldSave = false
        try {
            val plane = image.planes[0]
            val rowBytes = image.width * 2
            val packed = ByteBuffer.allocateDirect(rowBytes * image.height)
            val src = plane.buffer.duplicate()
            if (plane.rowStride == rowBytes) {
                src.rewind()
                packed.put(src)
            } else {
                val rowScratch = ByteArray(rowBytes)
                for (y in 0 until image.height) {
                    src.position(y * plane.rowStride)
                    src.get(rowScratch, 0, rowBytes)
                    packed.put(rowScratch)
                }
            }
            packed.rewind()

            synchronized(aebLock) {
                if (!aebActive) return
                aebRawBuffers.add(packed)
                count = aebRawBuffers.size
                if (aebResults.size >= 3 && aebRawBuffers.size >= 3 && aebCenterJpeg != null) {
                    aebActive = false
                    shouldSave = true
                }
            }
        } finally {
            image.close()
        }

        _engineState.update {
            it.copy(
                burstProgress = BurstProgress(
                    active = true,
                    phaseLabel = if (shouldSave) "Saving 3x AEB DNG..." else "AEB Captured $count/3...",
                    framesCaptured = count,
                    totalFrames = 3,
                    isAeb = true,
                ),
            )
        }
        if (shouldSave) launchAebSave()
    }

    private fun onAebJpegImageAvailable(image: Image) {
        var shouldSave = false
        try {
            val buf = image.planes[0].buffer
            val bytes = ByteArray(buf.remaining())
            buf.get(bytes)
            synchronized(aebLock) {
                if (!aebActive) return
                aebCenterJpeg = bytes
                if (aebResults.size >= 3 && aebRawBuffers.size >= 3) {
                    aebActive = false
                    shouldSave = true
                }
            }
        } finally {
            image.close()
        }
        if (shouldSave) launchAebSave()
    }

    private fun launchAebSave() {
        val buffers: List<ByteBuffer>
        val results: List<TotalCaptureResult>
        val centerJpeg: ByteArray?
        val cameraId: String
        val chars: CameraCharacteristics
        val orientation: Int
        val rawSize: Size

        synchronized(aebLock) {
            buffers = aebRawBuffers.toList()
            results = aebResults.toList()
            centerJpeg = aebCenterJpeg
            cameraId = aebCameraId
            chars = aebChars ?: return
            orientation = aebOrientation
            rawSize = aebRawSize
            aebRawBuffers.clear()
            aebResults.clear()
            aebCenterJpeg = null
        }

        ioScope.launch {
            try {
                val count = minOf(buffers.size, results.size, aebEvTags.size)
                val payloads = List(count) { idx ->
                    MediaStoreSaver.AebFramePayload(
                        evTag = aebEvTags[idx],
                        rawSize = rawSize,
                        rawBuffer = buffers[idx],
                        captureResult = results[idx],
                    )
                }
                val saved = MediaStoreSaver.saveAebBracket(
                    context = appContext,
                    cameraId = cameraId,
                    characteristics = chars,
                    frames = payloads,
                    centerJpegBytes = centerJpeg,
                    jpegOrientation = orientation,
                )
                _engineState.update {
                    it.copy(
                        isCapturing = false,
                        burstProgress = BurstProgress(),
                        lastSavedMedia = saved ?: it.lastSavedMedia,
                        statusMessage = "Saved 3x AEB RAW (-2, 0, +2 EV)",
                        errorMessage = null,
                    )
                }
            } catch (t: Throwable) {
                Log.e(DeviceProfile.LOG_TAG, "AEB save failed", t)
                _engineState.update {
                    it.copy(
                        isCapturing = false,
                        burstProgress = BurstProgress(),
                        errorMessage = "AEB save failed: ${t.message}",
                    )
                }
            }
        }
    }

    private fun cancelNightBurstLocked() {
        synchronized(nightLock) {
            nightBurstActive = false
            nightProcessor.cancel()
            nightResults.clear()
        }
    }

    private fun cancelAebLocked() {
        synchronized(aebLock) {
            aebActive = false
            aebRawBuffers.clear()
            aebResults.clear()
            aebCenterJpeg = null
        }
    }

    private val previewCaptureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult,
        ) {
            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
            val expNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            val focusDist = result.get(CaptureResult.LENS_FOCUS_DISTANCE)
            if (iso != null && !_manualControls.value.isManualExposure) {
                lastMeteredIso = iso
            }
            if (expNs != null && !_manualControls.value.isManualExposure) {
                lastMeteredExpNs = expNs
            }
            if (focusDist != null) {
                lastMeteredFocusDist = focusDist
            }

            val now = System.currentTimeMillis()
            if (now - lastTelemetryPushMs < 180L) return
            lastTelemetryPushMs = now

            val afState = when (result.get(CaptureResult.CONTROL_AF_STATE)) {
                CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED,
                CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED -> "AF OK"
                CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN,
                CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN -> "AF..."
                CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED -> "AF MISS"
                else -> if (_manualControls.value.focusDistance != null) "MF" else "AF"
            }

            val aeState = when (result.get(CaptureResult.CONTROL_AE_STATE)) {
                CaptureResult.CONTROL_AE_STATE_CONVERGED -> "AE OK"
                CaptureResult.CONTROL_AE_STATE_LOCKED -> "AE LOCK"
                CaptureResult.CONTROL_AE_STATE_SEARCHING -> "AE..."
                else -> if (_manualControls.value.isManualExposure) "M" else "AE"
            }

            _engineState.update {
                it.copy(
                    telemetry = LiveTelemetry(
                        iso = iso ?: it.telemetry.iso,
                        exposureTimeNs = expNs ?: it.telemetry.exposureTimeNs,
                        focusDistance = focusDist ?: it.telemetry.focusDistance,
                        afStateLabel = afState,
                        aeStateLabel = aeState,
                    ),
                )
            }
        }
    }

    private fun closeSessionOnlyInternal() {
        cancelNightBurstLocked()
        cancelAebLocked()
        try {
            captureSession?.stopRepeating()
        } catch (_: Throwable) {
        }
        try {
            captureSession?.abortCaptures()
        } catch (_: Throwable) {
        }
        try {
            captureSession?.close()
        } catch (_: Throwable) {
        }
        captureSession = null

        try {
            jpegImageReader?.close()
        } catch (_: Throwable) {
        }
        jpegImageReader = null

        try {
            rawImageReader?.close()
        } catch (_: Throwable) {
        }
        rawImageReader = null

        try {
            analysisImageReader?.close()
        } catch (_: Throwable) {
        }
        analysisImageReader = null

        framePairer.clearPending()
    }

    private fun closeCameraInternal() {
        if (!openCloseLock.tryAcquire(2500L, TimeUnit.MILLISECONDS)) {
            Log.w(DeviceProfile.LOG_TAG, "Timeout acquiring openCloseLock during close")
        }
        try {
            closeSessionOnlyInternal()
            val id = cameraDevice?.id
            try {
                cameraDevice?.close()
            } catch (_: Throwable) {
            }
            if (id != null) {
                Log.i(DeviceProfile.LOG_TAG, "Closed camera ID '$id'")
            }
            cameraDevice = null
            _engineState.update {
                it.copy(
                    isCameraOpen = false,
                    isCapturing = false,
                    longExposureMs = 0L,
                    burstProgress = BurstProgress(),
                )
            }
        } finally {
            openCloseLock.release()
        }
    }

    private fun computeJpegOrientation(
        sensorOrientation: Int,
        deviceOrientation: Int,
        isFront: Boolean,
    ): Int {
        val snapped = ((deviceOrientation + 45) / 90 * 90) % 360
        return if (isFront) {
            (sensorOrientation - snapped + 360) % 360
        } else {
            (sensorOrientation + snapped) % 360
        }
    }

    private fun computeMeteringRect(
        normX: Float,
        normY: Float,
        activeArray: Rect,
        sensorOrientation: Int,
        isFront: Boolean,
    ): MeteringRectangle {
        val u = if (isFront) 1f - normX else normX
        val v = normY

        val sensorNormX: Float
        val sensorNormY: Float
        when (sensorOrientation) {
            90 -> {
                sensorNormX = v
                sensorNormY = 1f - u
            }
            270 -> {
                sensorNormX = 1f - v
                sensorNormY = u
            }
            180 -> {
                sensorNormX = 1f - u
                sensorNormY = 1f - v
            }
            else -> {
                sensorNormX = u
                sensorNormY = v
            }
        }

        val cx = (sensorNormX * activeArray.width()).roundToInt()
        val cy = (sensorNormY * activeArray.height()).roundToInt()
        val halfW = (activeArray.width() * 0.08f).roundToInt()
        val halfH = (activeArray.height() * 0.08f).roundToInt()

        val left = (cx - halfW).coerceIn(0, activeArray.width() - 1)
        val top = (cy - halfH).coerceIn(0, activeArray.height() - 1)
        val right = (cx + halfW).coerceIn(left + 1, activeArray.width())
        val bottom = (cy + halfH).coerceIn(top + 1, activeArray.height())

        return MeteringRectangle(
            Rect(left, top, right, bottom),
            MeteringRectangle.METERING_WEIGHT_MAX - 1,
        )
    }
}
