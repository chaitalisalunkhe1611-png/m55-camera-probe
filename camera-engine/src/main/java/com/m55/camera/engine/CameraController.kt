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
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import android.view.Surface
import com.m55.camera.night.NightBurstProcessor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.Executor
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import kotlin.math.sqrt

class CameraController(
    private val appContext: Context,
) {
    private val cameraManager =
        appContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    private val _engineState = MutableStateFlow(CameraEngineState())
    val engineState: StateFlow<CameraEngineState> = _engineState.asStateFlow()

    private val _manualControls = MutableStateFlow(ManualControlsState())
    val manualControls: StateFlow<ManualControlsState> = _manualControls.asStateFlow()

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

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var activeCharacteristics: CameraCharacteristics? = null
    private var activeCapabilities: LensCapabilities? = null
    private var jpegImageReader: ImageReader? = null
    private var rawImageReader: ImageReader? = null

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
    }

    fun updateDeviceOrientation(degrees: Int) {
        deviceOrientationDeg = ((degrees % 360) + 360) % 360
    }

    fun start() {
        if (isStarted) return
        isStarted = true
        startThreads()
        cameraHandler?.post { openActiveCameraInternal() }
    }

    fun stop() {
        isStarted = false
        cancelNightBurstLocked()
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
            it.copy(
                captureMode = mode,
                statusMessage = if (mode == CaptureMode.NIGHT) {
                    "Night Mode (${it.nightFrameCount}x RAW Align & Merge)"
                } else {
                    "Photo Mode"
                },
                errorMessage = null,
            )
        }
    }

    fun toggleNightFrameCount() {
        if (_engineState.value.isCapturing) return
        _engineState.update {
            val next = if (it.nightFrameCount == 8) 6 else 8
            it.copy(nightFrameCount = next, statusMessage = "Night Burst: ${next} frames")
        }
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
        if (_engineState.value.captureMode == CaptureMode.NIGHT) {
            cameraHandler?.post { triggerNightBurstInternal() }
        } else {
            cameraHandler?.post { triggerStillCaptureInternal() }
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
                    "jpeg=${caps.jpegSize}, raw=${caps.rawSize}, black=${caps.blackLevel}, " +
                    "white=${caps.whiteLevel}",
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
                                nightProgress = NightProgress(),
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
                                nightProgress = NightProgress(),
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
                3,
            ).apply {
                setOnImageAvailableListener({ reader ->
                    val img = reader.acquireNextImage() ?: return@setOnImageAvailableListener
                    framePairer.onJpegImageAvailable(img)
                }, irHandler)
            }

            val outputs = mutableListOf(
                OutputConfiguration(surface),
                OutputConfiguration(jpegImageReader!!.surface),
            )

            val rawSize = caps.rawSize
            if (rawSize != null) {
                // maxImages=4 (~100 MB DMA-BUF cap) keeps 8-frame streaming Night bursts stall-free
                rawImageReader = ImageReader.newInstance(
                    rawSize.width,
                    rawSize.height,
                    ImageFormat.RAW_SENSOR,
                    4,
                ).apply {
                    setOnImageAvailableListener({ reader ->
                        val img = reader.acquireNextImage() ?: return@setOnImageAvailableListener
                        val isNight = synchronized(nightLock) { nightBurstActive }
                        if (isNight) {
                            onNightRawImageAvailable(img)
                        } else {
                            framePairer.onRawImageAvailable(img)
                        }
                    }, irHandler)
                }
                outputs.add(OutputConfiguration(rawImageReader!!.surface))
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
                            "CaptureSession configured for ID '${caps.cameraId}'",
                        )
                        captureSession = session
                        updateRepeatingPreviewInternal()
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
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

            Log.i(
                DeviceProfile.LOG_TAG,
                "Capturing ID '${caps.cameraId}' (RAW=$wantRaw, orient=$jpegOrientation)",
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
    // Phase 2 Night Mode: Constant-Exposure RAW Burst -> C++20 NEON Merge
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

        val frameCount = _engineState.value.nightFrameCount.coerceIn(6, 8)
        val controls = _manualControls.value

        // Constant exposure across all frames with -0.5 EV highlight protection when Auto
        val baseIso = controls.iso ?: lastMeteredIso
        val baseExpNs = controls.exposureTimeNs ?: lastMeteredExpNs
        val (burstIso, burstExpNs) = if (controls.isManualExposure) {
            baseIso.coerceIn(caps.isoRange.lower, caps.isoRange.upper) to
                baseExpNs.coerceIn(caps.exposureTimeRangeNs.lower, caps.exposureTimeRangeNs.upper)
        } else {
            // Protect highlights by -0.5 EV (~0.71x exposure), cap handheld at 1/15s (66.6ms)
            val targetExp = (baseExpNs * 0.71).toLong()
                .coerceIn(caps.exposureTimeRangeNs.lower, minOf(caps.exposureTimeRangeNs.upper, DeviceProfile.NIGHT_HANDHELD_MAX_EXP_NS))
            // Compensate ISO if we capped shutter speed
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

        // Approximate 10-bit noise sigma from ISO for robust ghost rejection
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
        }

        _engineState.update {
            it.copy(
                isCapturing = true,
                nightProgress = NightProgress(
                    active = true,
                    phaseLabel = "Capturing 0/$frameCount — Hold steady",
                    framesCaptured = 0,
                    totalFrames = frameCount,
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
                    // Lock focus at current distance so lens doesn't hunt mid-burst
                    set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                    if (caps.hasAutoFocus) {
                        val focusDist = (controls.focusDistance ?: lastMeteredFocusDist)
                            .coerceIn(0f, caps.minFocusDistance)
                        set(CaptureRequest.LENS_FOCUS_DISTANCE, focusDist)
                    }
                    // Lock WB consistently across all frames
                    set(CaptureRequest.CONTROL_AWB_LOCK, true)
                    // Disable HAL noise reduction / edge enhancement (raw sensor burst)
                    set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_OFF)
                    set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)
                }.build()
            }

            Log.i(
                DeviceProfile.LOG_TAG,
                "Starting Night Burst on ID '${caps.cameraId}': ${frameCount}x RAW, " +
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
                    nightProgress = NightProgress(),
                    errorMessage = "Night burst failed: ${e.message}",
                )
            }
        } catch (e: IllegalStateException) {
            Log.e(DeviceProfile.LOG_TAG, "Session closed during Night burst", e)
            cancelNightBurstLocked()
            _engineState.update {
                it.copy(isCapturing = false, nightProgress = NightProgress())
            }
        }
    }

    private fun onNightRawImageAvailable(image: android.media.Image) {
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
                nightProgress = NightProgress(
                    active = true,
                    phaseLabel = if (shouldMerge) {
                        "Aligning & Merging ${target}x RAW (C++ NEON)..."
                    } else {
                        "Capturing $count/$target — Hold steady"
                    },
                    framesCaptured = count,
                    totalFrames = target,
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

        synchronized(nightLock) {
            resultsSnapshot = nightResults.toList()
            cameraId = nightBurstCameraId
            chars = nightBurstChars ?: return
            orientation = nightBurstOrientation
            startMs = nightBurstStartMs
            totalFrames = nightReceivedImages
        }

        computeScope.launch {
            try {
                // Read WB gains from first result for tone-mapped preview JPEG
                val firstResult = resultsSnapshot.firstOrNull()
                val gains = firstResult?.get(CaptureResult.COLOR_CORRECTION_GAINS)
                val rGain = gains?.red?.coerceIn(0.8f, 3.5f) ?: 1.6f
                val gGain = gains?.let { 0.5f * (it.greenEven + it.greenOdd) }?.coerceIn(0.8f, 1.5f) ?: 1.0f
                val bGain = gains?.blue?.coerceIn(0.8f, 3.5f) ?: 1.6f

                val mergeStart = System.currentTimeMillis()
                val output = nightProcessor.mergeAndFinish(rGain, gGain, bGain)
                val mergeMs = System.currentTimeMillis() - mergeStart

                if (output == null) {
                    _engineState.update {
                        it.copy(
                            isCapturing = false,
                            nightProgress = NightProgress(),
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
                        nightProgress = it.nightProgress.copy(phaseLabel = "Saving Night DNG + JPG..."),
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
                        nightProgress = NightProgress(),
                        lastSavedMedia = saved,
                        statusMessage = String.format(
                            java.util.Locale.US,
                            "Night %dF saved (merge %.1fs, total %.1fs)",
                            totalFrames,
                            mergeMs / 1000.0,
                            totalSec,
                        ),
                        errorMessage = null,
                    )
                }
            } catch (t: Throwable) {
                Log.e(DeviceProfile.LOG_TAG, "Night Mode merge/save failed", t)
                _engineState.update {
                    it.copy(
                        isCapturing = false,
                        nightProgress = NightProgress(),
                        errorMessage = "Night merge failed: ${t.message}",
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
                    nightProgress = NightProgress(),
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
