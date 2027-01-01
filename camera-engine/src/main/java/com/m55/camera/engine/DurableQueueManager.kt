package com.m55.camera.engine

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.params.ColorSpaceTransform
import android.net.Uri
import android.os.PowerManager
import android.os.StatFs
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns
import android.util.Log
import android.util.Size
import com.m55.camera.night.AebFusion
import com.m55.camera.night.FocusStackProcessor
import com.m55.camera.night.NightBurstProcessor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

data class QueueJobSummary(
    val jobId: String,
    val kindLabel: String,
    val state: JobState,
    val attempts: Int,
    val createdAtMs: Long,
    val outputBase: String,
    val lastError: String?,
)

data class QueueUiState(
    val pending: List<QueueJobSummary> = emptyList(),
    val pausedReason: String? = null,
    val serviceBlocked: Boolean = false,
) {
    val pendingCount: Int
        get() = pending.count { it.state == JobState.COMMITTED || it.state == JobState.PROCESSING }
}

/** Process-wide handle so the app's foreground service can reach the queue. */
object DurableQueues {
    @Volatile var active: DurableJobQueue? = null
}

/**
 * Application-scoped durable Night/AEB queue (pass 7 §3A, design §4).
 * Capture spools RAW planes to app-private disk and commits a versioned
 * manifest; a single IO worker then merges/publishes under [HeavyWorkGate].
 * AEB phase 1 (3 DNGs + centre JPEG via live results) runs inside
 * [commitCapture] on the caller's save thread; only the HDR companion is
 * deferred. Publish protocol per output: create IS_PENDING row, record the
 * URI in the manifest, write bytes, flip IS_PENDING, mark complete —
 * recovery deletes unfinished URIs instead of duplicating files.
 */
class DurableJobQueue(
    private val context: Context,
    private val thermalProvider: () -> ThermalGuardState,
    private val onCommitted: (String) -> Unit = {},
    private val onPublished: (QueueManifest) -> Unit = {},
    private val onUiChanged: (QueueUiState) -> Unit = {},
) {
    val store: SpoolStore = SpoolStore(context.noBackupFilesDir)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _uiState = MutableStateFlow(QueueUiState())
    val uiState: StateFlow<QueueUiState> = _uiState.asStateFlow()

    /** Installed by the app module: starts the foreground service. Failures are caught there. */
    @Volatile var serviceStarter: (() -> Unit)? = null
    @Volatile private var timeoutBlocked = false
    @Volatile private var workerRunning = false
    @Volatile private var recoveryPending = false
    @Volatile private var closed = false
    @Volatile private var pausedReason: String? = null

    fun pendingCount(): Int = _uiState.value.pendingCount

    fun freeBytes(): Long =
        runCatching { StatFs(context.noBackupFilesDir.path).availableBytes }.getOrDefault(0L)

    fun acceptCheck(frameCount: Int, width: Int, height: Int): QueuePolicy.Accept =
        QueuePolicy.canAccept(
            pendingCount(), freeBytes(),
            QueuePolicy.requiredBytes(frameCount, width, height),
        )

    fun newSpoolSession(): SpoolSession {
        val jobId = store.newJobId(System.currentTimeMillis())
        return SpoolSession(store, jobId, store.createJobDir(jobId))
    }

    /** Pass 8C: enqueue a completed focus bracket. Called on the save thread;
     *  moves the bracket spool dir into the pending queue and commits the
     *  manifest atomically. Throws when the job could not be committed. */
    internal fun commitFocusStack(
        sourceDir: File,
        frameNames: List<String>,
        width: Int,
        height: Int,
        cameraId: String,
        cfaPattern: String,
        orientationDeg: Int,
        createdMs: Long,
    ): QueueManifest {
        require(frameNames.isNotEmpty()) { "Focus stack needs at least one frame" }
        val jobId = sourceDir.name
        val base = mediaName(cameraId, "FOCUS")
        val frames = frameNames.mapIndexed { i, name ->
            FrameMeta(
                file = name, timestamp = 0L, acquisitionIndex = i, requestIndex = i,
                exposureNs = 0L, iso = 0,
                dynamicBlack = FloatArray(4), dynamicWhite = 0,
                noiseProfile = FloatArray(8) { Float.NaN },
                wbGains = floatArrayOf(1f, 1f, 1f, 1f),
            )
        }
        val outputs = mutableListOf(OutputMeta("${base}_STACK.jpg", "image/jpeg"))
        frameNames.forEachIndexed { i, _ -> outputs += OutputMeta("${base}_${i + 1}.jpg", "image/jpeg") }
        val manifest = QueueManifest(
            jobId = jobId,
            kind = QueueKind.FOCUS_STACK,
            state = JobState.COMMITTED,
            createdAtMs = createdMs,
            cameraId = cameraId,
            width = width,
            height = height,
            cfa = cfaPattern,
            sessionBlack = 0,
            sessionWhite = 0,
            orientationDeg = orientationDeg,
            lookId = "ORIGINAL",
            customLookName = null,
            outputBase = base,
            activeRect = IntRect(0, 0, width, height),
            forwardD65 = FloatArray(9),
            forwardStdA = FloatArray(9),
            renderFrameAcquisition = frames.size / 2,
            renderWb = floatArrayOf(1f, 1f, 1f),
            colorMatrix = FloatArray(0),
            shadingGains = FloatArray(0),
            shadingWidth = 0,
            shadingHeight = 0,
            frames = frames,
            exposuresUnit = FloatArray(0),
            localToneMapping = false,
            outputs = outputs,
        )
        val targetDir = File(store.pendingRoot, jobId)
        if (sourceDir != targetDir) {
            store.pendingRoot.mkdirs()
            java.nio.file.Files.move(sourceDir.toPath(), targetDir.toPath())
        }
        store.writeManifest(targetDir, manifest)
        onEnqueue()
        onCommitted(manifest.jobId)
        return manifest
    }

    private fun decodeJpegRgba(file: File): Pair<android.graphics.Bitmap, ByteBuffer> {
        val opts = android.graphics.BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bitmap = android.graphics.BitmapFactory.decodeFile(file.path, opts)
            ?: throw IOException("Cannot decode ${file.name}")
        val rgba = bitmap.config == Bitmap.Config.ARGB_8888
        val usable = if (rgba) bitmap else bitmap.copy(Bitmap.Config.ARGB_8888, true) ?: bitmap
        val buffer = ByteBuffer.allocateDirect(usable.width * usable.height * 4)
        usable.copyPixelsToBuffer(buffer)
        buffer.flip()
        if (usable !== bitmap) usable.recycle()
        return bitmap to buffer
    }

    private fun processFocusStack(dir: File, m: QueueManifest) {
        val frames = m.frames.sortedBy { it.requestIndex }
        require(frames.isNotEmpty()) { "Focus stack job has no frames" }
        val stacked = checkNotNull(m.outputNamed("${m.outputBase}_STACK.jpg")) { "Missing stacked output" }
        if (stacked.complete) return
        val stacker = FocusStackProcessor()
        var failure: String? = null
        var result: FocusStackProcessor.Output? = null
        try {
            val reference = frames.size / 2
            require(runCatching { stacker.begin(m.width, m.height, reference, frames.size) }.isSuccess) { "Focus stack begin failed" }
            for (frame in frames) {
                val (bitmap, rgba) = decodeJpegRgba(File(dir, frame.file))
                try {
                    when (val add = stacker.addFrame(rgba, frame.requestIndex)) {
                        is FocusStackProcessor.AddResult.Ok -> Unit
                        is FocusStackProcessor.AddResult.BadRegistration ->
                            failure = "Frame ${frame.requestIndex + 1} could not be aligned"
                        is FocusStackProcessor.AddResult.Failed ->
                            failure = "Frame ${frame.requestIndex + 1} failed to load"
                    }
                } finally {
                    bitmap.recycle()
                }
                if (failure != null) break
            }
            if (failure == null) {
                result = stacker.finish()
                if (result == null) failure = "Focus stacking failed"
            }
        } finally {
            stacker.close()
        }
        val bracketOutputs = frames.map { frame ->
            checkNotNull(m.outputNamed("${m.outputBase}_${frame.requestIndex + 1}.jpg")) { "Missing bracket output" }
        }
        if (result != null) {
            val uri = ensurePendingUri(dir, m, stacked)
            val bitmap = Bitmap.createBitmap(result.width, result.height, Bitmap.Config.ARGB_8888)
            try {
                bitmap.copyPixelsFromBuffer(result.rgba)
                val upright = rotateIfNeeded(bitmap, m.orientationDeg)
                try {
                    writeBytesToUri(uri) { out ->
                        check(upright.compress(Bitmap.CompressFormat.JPEG, 95, out)) { "JPEG encode failed" }
                    }
                } finally {
                    if (upright !== bitmap) upright.recycle()
                }
            } finally {
                bitmap.recycle()
            }
            publishUri(uri)
            stacked.complete = true
            for (b in bracketOutputs) {
                if (!b.complete) skipOutput(b, "stacked into ${stacked.name}")
            }
            store.writeManifest(dir, m)
            return
        }
        // Registration failure: save the bracket frames only (design §5C).
        skipOutput(stacked, failure ?: "registration failed")
        for ((frame, out) in frames.zip(bracketOutputs)) {
            if (out.complete) continue
            val uri = ensurePendingUri(dir, m, out)
            writeBytesToUri(uri) { stream -> File(dir, frame.file).inputStream().use { it.copyTo(stream) } }
            publishUri(uri)
            out.complete = true
            store.writeManifest(dir, m)
        }
        store.writeManifest(dir, m)
    }

    fun setForeground(value: Boolean) {
        if (closed) return
        if (value) {
            timeoutBlocked = false
            updateUi()
            kick()
        }
    }

    /** FGS budget expired: stop claiming new jobs until next foreground/enqueue. */
    fun onServiceTimeout() {
        if (closed) return
        timeoutBlocked = true
        updateUi()
    }

    private fun onEnqueue() {
        if (closed) return
        timeoutBlocked = false
        updateUi()
        serviceStarter?.let { runCatching { it.invoke() } }
        kick()
    }

    fun close() {
        if (closed) return
        closed = true
        if (DurableQueues.active === this) DurableQueues.active = null
        scope.cancel()
    }

    /** Startup recovery: execute the pure planner's decisions, then resume work. */
    fun recover() {
        synchronized(this) {
            if (closed || recoveryPending) return
            recoveryPending = true
        }
        scope.launch {
            try {
                for (action in RecoveryPlanner.plan(store.scan())) {
                    when (action) {
                        is RecoveryAction.DeleteUncommitted -> store.deleteJob(action.dir)
                        is RecoveryAction.KeepCorrupt ->
                            Log.w(DeviceProfile.LOG_TAG, "Keeping corrupt queue job ${action.dir.name}: ${action.reason}")
                        is RecoveryAction.DeleteUnfinishedUri -> {
                            clearUriIfDeleted(action.output)
                            runCatching { store.writeManifest(action.dir, action.manifest) }
                        }
                        is RecoveryAction.MarkOutputSkipped -> {
                            // Keep this action self-contained: a caller may
                            // execute a plan after an earlier cleanup failed.
                            if (clearUriIfDeleted(action.output)) {
                                action.output.skipped = action.reason
                            } else {
                                action.manifest.lastError = "Pending MediaStore row cleanup deferred"
                            }
                            runCatching { store.writeManifest(action.dir, action.manifest) }
                        }
                        is RecoveryAction.MarkFailed -> {
                            discardUnfinishedUris(action.manifest)
                            action.manifest.state = JobState.FAILED
                            action.manifest.lastError = action.reason
                            runCatching { store.writeManifest(action.dir, action.manifest) }
                        }
                        is RecoveryAction.Resume -> {
                            if (action.manifest.state == JobState.PROCESSING) {
                                action.manifest.state = JobState.COMMITTED
                                runCatching { store.writeManifest(action.dir, action.manifest) }
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.e(DeviceProfile.LOG_TAG, "Queue recovery failed", t)
            } finally {
                // A foreground/enqueue kick may arrive while this coroutine is
                // scanning.  Do not let the worker claim jobs before cleanup.
                recoveryPending = false
                if (!closed) {
                    updateUi()
                    kick()
                }
            }
        }
    }

    fun kick() {
        if (closed || recoveryPending || timeoutBlocked) return
        synchronized(this) {
            if (workerRunning) return
            workerRunning = true
        }
        scope.launch {
            try {
                workerLoop()
            } finally {
                synchronized(this@DurableJobQueue) { workerRunning = false }
                if (!closed && !recoveryPending && !timeoutBlocked && hasCommittable()) kick()
            }
        }
    }

    private fun hasCommittable(): Boolean = store.scan().any {
        it is SpoolStore.ScanEntry.Valid && it.manifest.state == JobState.COMMITTED
    }

    private suspend fun workerLoop() {
        while (true) {
            if (recoveryPending || timeoutBlocked) {
                updateUi()
                return
            }
            val thermal = thermalProvider()
            if (thermal.thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE || thermal.batteryTempC >= 43f) {
                pausedReason = "Paused · device hot (${thermal.statusLabel})"
                updateUi()
                delay(5_000L)
                continue
            }
            pausedReason = null
            val claimed = claimNext() ?: run {
                updateUi()
                return
            }
            updateUi()
            val endState = processClaimed(claimed)
            updateUi()
            if (endState == JobState.COMMITTED) delay(2_000L) // failed attempt: brief backoff before retry
        }
    }

    private fun claimNext(): Pair<File, QueueManifest>? {
        for (entry in store.scan()) {
            if (entry is SpoolStore.ScanEntry.Valid && entry.manifest.state == JobState.COMMITTED) {
                val m = entry.manifest
                m.state = JobState.PROCESSING
                m.attempts += 1
                store.writeManifest(entry.dir, m)
                return entry.dir to m
            }
        }
        return null
    }

    private fun processClaimed(claimed: Pair<File, QueueManifest>): JobState {
        val (dir, m) = claimed
        try {
            HeavyWorkGate.withGate {
                when (m.kind) {
                    QueueKind.NIGHT -> processNight(dir, m)
                    QueueKind.AEB -> processAeb(dir, m)
                    QueueKind.FOCUS_STACK -> processFocusStack(dir, m)
                }
            }
            m.state = JobState.PUBLISHED
            store.writeManifest(dir, m)
            store.deleteJob(dir)
            onPublished(m)
            return JobState.PUBLISHED
        } catch (t: Throwable) {
            Log.e(DeviceProfile.LOG_TAG, "Durable job ${m.jobId} attempt ${m.attempts} failed", t)
            m.lastError = t.message ?: t.javaClass.simpleName
            m.state = QueuePolicy.stateAfterFailure(m.attempts)
            if (m.state == JobState.FAILED) discardUnfinishedUris(m)
            runCatching { store.writeManifest(dir, m) }
            return m.state
        }
    }

    // ------------------------------------------------------------------ commit

    /**
     * Build the manifest from live results, atomically commit it, and (AEB)
     * write phase-1 outputs in-process. Runs on the caller's save thread;
     * throws only when the job could not be committed at all, in which case
     * the spool session abort removes the uncommitted directory.
     */
    internal fun commitCapture(shot: StillCapture, frames: List<StillFrame>): QueueManifest {
        val spool = checkNotNull(shot.spool) { "commitCapture needs a spool session" }
        val dir = spool.dir
        val size = checkNotNull(shot.caps.rawSize)
        val kind = if (shot.mode == CaptureMode.NIGHT) QueueKind.NIGHT else QueueKind.AEB
        val base = mediaName(shot.caps.cameraId, shot.mode.label)
        val renderResult = if (kind == QueueKind.NIGHT) {
            frames.minByOrNull { (it.raw as RawFrame.Spool).acquisitionIndex }!!.result
        } else {
            frames[1].result
        }
        val wb = MediaStoreSaver.renderWb(renderResult)
        val shading = MediaStoreSaver.shadingGains(
            renderResult[CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP],
        )
        val staticBlack = IntArray(4) {
            shot.caps.blackLevels.getOrElse(it) { shot.caps.blackLevel }
        }
        val staticWhite = shot.caps.whiteLevel
        val frameMetas = frames.mapIndexed { requestIndex, frame ->
            val raw = frame.raw as RawFrame.Spool
            val result = frame.result
            // Use the same validation/fallback contract as the native merge.
            // In particular, do not let copyOf(4) turn a short driver array
            // into zero black levels or persist an invalid dynamic white.
            val calibration = CaptureMetadata.frameCalibration(
                listOf(result[CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL]),
                listOf(result[CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL]),
                staticBlack,
                staticWhite,
            )
            FrameMeta(
                file = SpoolStore.frameFileName(raw.acquisitionIndex),
                timestamp = result[CaptureResult.SENSOR_TIMESTAMP] ?: 0L,
                acquisitionIndex = raw.acquisitionIndex,
                requestIndex = requestIndex,
                exposureNs = result[CaptureResult.SENSOR_EXPOSURE_TIME] ?: 0L,
                iso = result[CaptureResult.SENSOR_SENSITIVITY] ?: 0,
                dynamicBlack = FloatArray(4) { calibration[it] },
                dynamicWhite = calibration[4].toInt(),
                noiseProfile = MediaStoreSaver.noiseProfileDoubles(result)
                    ?.let { d -> FloatArray(8) { d[it].toFloat() } }
                    ?: FloatArray(8) { Float.NaN },
                wbGains = wbOf(result),
            )
        }
        val outputs = mutableListOf<OutputMeta>()
        if (kind == QueueKind.NIGHT) {
            outputs += OutputMeta("$base.dng", "image/x-adobe-dng")
            outputs += OutputMeta("$base.jpg", "image/jpeg")
        } else {
            listOf("M2EV", "0EV", "P2EV").forEach { outputs += OutputMeta("${base}_$it.dng", "image/x-adobe-dng") }
            outputs += OutputMeta("${base}_0EV.jpg", "image/jpeg")
            if (shot.aebFusion) outputs += OutputMeta("${base}_HDR.jpg", "image/jpeg")
        }
        val exposures = if (kind == QueueKind.AEB) {
            FloatArray(3) { i ->
                val r = frames[i].result
                CaptureMetadata.exposureUnit(
                    r[CaptureResult.SENSOR_EXPOSURE_TIME], r[CaptureResult.SENSOR_SENSITIVITY],
                ) ?: 0f
            }
        } else {
            FloatArray(0)
        }
        val manifest = QueueManifest(
            jobId = spool.jobId,
            kind = kind,
            state = JobState.COMMITTED,
            createdAtMs = System.currentTimeMillis(),
            cameraId = shot.caps.cameraId,
            width = size.width,
            height = size.height,
            cfa = shot.caps.cfaPattern,
            sessionBlack = shot.caps.blackLevel,
            sessionBlackPattern = staticBlack,
            sessionWhite = shot.caps.whiteLevel,
            orientationDeg = shot.orientation,
            lookId = shot.colorLook.name,
            customLookName = shot.customLookName,
            outputBase = base,
            activeRect = shot.caps.activeArray,
            forwardD65 = forwardMatrix(shot.characteristics, CameraCharacteristics.SENSOR_FORWARD_MATRIX1),
            forwardStdA = forwardMatrix(shot.characteristics, CameraCharacteristics.SENSOR_FORWARD_MATRIX2),
            renderFrameAcquisition = frameMetas.firstOrNull { it.requestIndex == frames.indexOfFirst { f -> f.result === renderResult } }?.acquisitionIndex ?: 0,
            renderWb = floatArrayOf(wb[0], wb[1], wb[3]),
            colorMatrix = MediaStoreSaver.renderColorMatrix(renderResult),
            shadingGains = shading.first,
            shadingWidth = shading.second.first,
            shadingHeight = shading.second.second,
            frames = frameMetas,
            exposuresUnit = exposures,
            localToneMapping = shot.ltm,
            outputs = outputs,
        )
        store.writeManifest(dir, manifest)
        spool.committed = true // the job now exists; spool.abort() must not delete it
        try {
            if (kind == QueueKind.AEB) phase1Aeb(shot, frames, manifest, dir)
        } catch (t: Throwable) {
            // Phase-1 DNGs need live results; whatever did not finish is
            // honestly skipped by the worker/recovery, HDR still proceeds.
            Log.e(DeviceProfile.LOG_TAG, "AEB phase 1 incomplete for ${manifest.jobId}; HDR recovery applies", t)
        }
        onEnqueue()
        onCommitted(manifest.jobId)
        return manifest
    }

    private fun phase1Aeb(shot: StillCapture, frames: List<StillFrame>, m: QueueManifest, dir: File) {
        val size = checkNotNull(shot.caps.rawSize)
        val buffer = ByteBuffer.allocateDirect(m.frameBytes().toInt())
        val tags = listOf("M2EV", "0EV", "P2EV")
        for (i in 0..2) {
            val out = m.outputNamed("${m.outputBase}_${tags[i]}.dng") ?: continue
            val uri = ensurePendingUri(dir, m, out)
            store.readFrameInto(dir, m.frames.first { it.requestIndex == i }, m, buffer)
            writeBytesToUri(uri) { stream ->
                DngCreator(shot.characteristics, frames[i].result).use { creator ->
                    creator.setOrientation(MediaStoreSaver.degreesToExifOrientation(shot.orientation))
                    creator.writeByteBuffer(stream, size, buffer.slice(), 0L)
                }
            }
            publishUri(uri)
            out.complete = true
            store.writeManifest(dir, m)
        }
        val centre = m.outputNamed("${m.outputBase}_0EV.jpg")
        if (centre != null) {
            val jpegBuffer = checkNotNull(frames[1].jpeg) { "AEB centre JPEG missing" }
            val bytes = ByteArray(jpegBuffer.remaining()).also { jpegBuffer.duplicate().get(it) }
            val uri = ensurePendingUri(dir, m, centre)
            val finalBytes = MediaStoreSaver.lookJpegBytes(context, shot, ByteBuffer.wrap(bytes))
            val finalArray = if (finalBytes.hasArray()) finalBytes.array() else
                ByteArray(finalBytes.remaining()).also { finalBytes.duplicate().get(it) }
            writeBytesToUri(uri) { it.write(finalArray) }
            publishUri(uri)
            centre.complete = true
            store.writeManifest(dir, m)
            LookIndex.record(context.filesDir, centre.name, lookLabel(m))
        }
        m.dngPhaseDone = true
        store.writeManifest(dir, m)
    }

    // ------------------------------------------------------------------ worker processing

    private fun processNight(dir: File, m: QueueManifest) {
        val frames = m.frames.sortedBy { it.acquisitionIndex }
        require(frames.isNotEmpty()) { "Night job has no frames" }
        val readBuf = ByteBuffer.allocateDirect(m.frameBytes().toInt())
        runCatching { nightBeforePreview(dir, m, frames.first(), readBuf) }
            .onFailure { Log.w(DeviceProfile.LOG_TAG, "Night before-preview failed", it) }
        val dngOut = checkNotNull(m.outputNamed("${m.outputBase}.dng")) { "Missing DNG output" }
        val jpgOut = checkNotNull(m.outputNamed("${m.outputBase}.jpg")) { "Missing JPEG output" }
        if (dngOut.complete && jpgOut.complete) return
        val processor = NightBurstProcessor()
        try {
            processor.beginBurst(
                Size(m.width, m.height), frames.size, m.sessionBlack, m.sessionWhite,
                noiseSigma(frames.first()),
            )
            for (frame in frames) {
                store.readFrameInto(dir, frame, m, readBuf)
                processor.addFramePacked(readBuf)
            }
            val frameCalibration = calibrationOf(frames, m)
            val merge = processor.mergeAndFinish(
                rGain = m.renderWb[0], gGain = m.renderWb[1], bGain = m.renderWb[2],
                useLocalToneMapping = m.localToneMapping,
                noiseProfiles = CaptureMetadata.noiseProfiles(frames.map { doublesOf(it.noiseProfile) }),
                frameCalibration = frameCalibration,
                colorMatrix = m.colorMatrix,
                shadingGains = m.shadingGains,
                shadingWidth = m.shadingWidth,
                shadingHeight = m.shadingHeight,
            ) ?: throw IOException("Night merge failed")
            if (!dngOut.complete) {
                val uri = ensurePendingUri(dir, m, dngOut)
                val refIndex = merge.referenceFrameIndex.coerceIn(frames.indices)
                val ref = frames[refIndex]
                val meta = NightDngWriter.Meta(
                    width = m.width,
                    height = m.height,
                    orientationExif = MediaStoreSaver.degreesToExifOrientation(m.orientationDeg),
                    cfa = m.cfa,
                    blackPattern = IntArray(4) { frameCalibration[refIndex * 5 + it].roundToInt() },
                    whiteLevel = frameCalibration[refIndex * 5 + 4].roundToInt(),
                    forwardD65 = m.forwardD65,
                    forwardStdA = m.forwardStdA,
                    asShotNeutral = NightDngWriter.asShotNeutral(
                        floatArrayOf(m.renderWb[0], m.renderWb[1], m.renderWb[1], m.renderWb[2]),
                    ),
                    dateTime = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date(m.createdAtMs)),
                )
                writeBytesToUri(uri) { out -> NightDngWriter.write(out, meta, merge.mergedRawBuffer) }
                publishUri(uri)
                dngOut.complete = true
                store.writeManifest(dir, m)
            }
            if (!jpgOut.complete) {
                val uri = ensurePendingUri(dir, m, jpgOut)
                val bitmap = Bitmap.createBitmap(
                    merge.previewSize.width, merge.previewSize.height, Bitmap.Config.ARGB_8888,
                )
                try {
                    bitmap.copyPixelsFromBuffer(merge.previewRgbaBuffer)
                    val upright = rotateIfNeeded(bitmap, m.orientationDeg)
                    try {
                        resolveLook(m)?.let { HalJpegLooker.applyLookToBitmap(upright, it) }
                        writeBytesToUri(uri) { out ->
                            check(upright.compress(Bitmap.CompressFormat.JPEG, 95, out)) { "JPEG encode failed" }
                        }
                    } finally {
                        if (upright !== bitmap) upright.recycle()
                    }
                } finally {
                    bitmap.recycle()
                }
                publishUri(uri)
                jpgOut.complete = true
                store.writeManifest(dir, m)
                LookIndex.record(context.filesDir, jpgOut.name, lookLabel(m))
            }
        } finally {
            processor.close()
        }
    }

    /** Best-effort single-frame render used as the Quick Review "before" (design §4). */
    private fun nightBeforePreview(dir: File, m: QueueManifest, frame: FrameMeta, readBuf: ByteBuffer) {
        val processor = NightBurstProcessor()
        try {
            processor.beginBurst(
                Size(m.width, m.height), 1, m.sessionBlack, m.sessionWhite, noiseSigma(frame),
            )
            store.readFrameInto(dir, frame, m, readBuf)
            processor.addFramePacked(readBuf)
            val merge = processor.mergeAndFinish(
                rGain = frame.wbGains[0], gGain = frame.wbGains[1], bGain = frame.wbGains[3],
                useLocalToneMapping = m.localToneMapping,
                noiseProfiles = CaptureMetadata.noiseProfiles(listOf(doublesOf(frame.noiseProfile))),
                frameCalibration = CaptureMetadata.frameCalibration(
                    listOf(frame.dynamicBlack), listOf(frame.dynamicWhite),
                    m.sessionBlackPattern, m.sessionWhite,
                ),
                colorMatrix = m.colorMatrix,
                shadingGains = m.shadingGains,
                shadingWidth = m.shadingWidth,
                shadingHeight = m.shadingHeight,
            ) ?: return
            val bitmap = Bitmap.createBitmap(
                merge.previewSize.width, merge.previewSize.height, Bitmap.Config.ARGB_8888,
            )
            try {
                bitmap.copyPixelsFromBuffer(merge.previewRgbaBuffer)
                val upright = rotateIfNeeded(bitmap, m.orientationDeg)
                try {
                    writeBefore(m.outputBase, upright)
                } finally {
                    if (upright !== bitmap) upright.recycle()
                }
            } finally {
                bitmap.recycle()
            }
        } finally {
            processor.close()
        }
    }

    private fun processAeb(dir: File, m: QueueManifest) {
        if (!m.dngPhaseDone) {
            for (output in m.outputs) {
                if (!output.complete && !output.name.endsWith("_HDR.jpg")) {
                    if (output.skipped == null) {
                        skipOutput(output, "results lost (killed during capture)")
                    } else {
                        // Also clean inconsistent manifests which were marked
                        // skipped before their pending row was removed.
                        clearUriIfDeleted(output)
                    }
                }
            }
            m.dngPhaseDone = true
            store.writeManifest(dir, m)
        }
        val hdr = m.outputNamed("${m.outputBase}_HDR.jpg") ?: return // fusion disabled: nothing deferred
        if (hdr.complete) return
        val frames = m.frames.sortedBy { it.requestIndex }
        require(frames.size == 3) { "AEB job needs exactly 3 frames" }
        val exposures = m.exposuresUnit
        if (exposures.size != 3 || exposures.any { it <= 0f || !it.isFinite() }) {
            skipOutput(hdr, "exposure data unavailable")
            store.writeManifest(dir, m)
            return
        }
        val buffers = List(3) { ByteBuffer.allocateDirect(m.frameBytes().toInt()) }
        for (i in 0..2) store.readFrameInto(dir, frames[i], m, buffers[i])
        val rgba = AebFusion.fuse(
            AebFusion.Request(
                raw = buffers,
                width = m.width,
                height = m.height,
                frameCalibration = calibrationOf(frames, m),
                exposures = exposures,
                noiseProfiles = CaptureMetadata.noiseProfiles(frames.map { doublesOf(it.noiseProfile) }),
                rGain = m.renderWb[0], gGain = m.renderWb[1], bGain = m.renderWb[2],
                useLocalToneMapping = m.localToneMapping,
                colorMatrix = m.colorMatrix,
                shadingGains = m.shadingGains,
                shadingWidth = m.shadingWidth,
                shadingHeight = m.shadingHeight,
            ),
        )
        if (rgba == null) {
            skipOutput(hdr, "fusion unavailable")
            store.writeManifest(dir, m)
            return
        }
        val uri = ensurePendingUri(dir, m, hdr)
        val bitmap = Bitmap.createBitmap(m.width / 2, m.height / 2, Bitmap.Config.ARGB_8888)
        try {
            bitmap.copyPixelsFromBuffer(rgba)
            val upright = rotateIfNeeded(bitmap, m.orientationDeg)
            try {
                resolveLook(m)?.let { HalJpegLooker.applyLookToBitmap(upright, it) }
                writeBytesToUri(uri) { out ->
                    check(upright.compress(Bitmap.CompressFormat.JPEG, 95, out)) { "JPEG encode failed" }
                }
            } finally {
                if (upright !== bitmap) upright.recycle()
            }
        } finally {
            bitmap.recycle()
        }
        publishUri(uri)
        hdr.complete = true
        store.writeManifest(dir, m)
        LookIndex.record(context.filesDir, hdr.name, lookLabel(m))
    }

    // ------------------------------------------------------------------ user actions

    fun retryJob(jobId: String) {
        scope.launch {
            val dir = File(store.pendingRoot, jobId)
            val m = runCatching { store.readManifest(dir) }.getOrNull() ?: return@launch
            var cleanupFailed = false
            for (output in m.outputs) {
                if (!output.complete) {
                    if (clearUriIfDeleted(output)) output.skipped = null
                    else cleanupFailed = true
                }
            }
            if (cleanupFailed) {
                // Keep the failed job and its URI records so the next retry can
                // finish cleanup instead of overwriting an unknown pending row.
                m.lastError = "Pending MediaStore row could not be deleted; retry again"
                runCatching { store.writeManifest(dir, m) }
                updateUi()
                return@launch
            }
            m.attempts = 0
            m.state = JobState.COMMITTED
            m.lastError = null
            store.writeManifest(dir, m)
            onEnqueue()
        }
    }

    /** User-confirmed delete: removes the spool dir and any unfinished pending rows. Published files stay. */
    fun deleteJob(jobId: String) {
        scope.launch {
            val dir = File(store.pendingRoot, jobId)
            val manifest = runCatching { store.readManifest(dir) }.getOrNull()
            if (manifest != null) {
                var cleanupFailed = false
                for (output in manifest.outputs) {
                    if (!output.complete && !clearUriIfDeleted(output)) cleanupFailed = true
                }
                if (cleanupFailed) {
                    // Never discard the manifest when it is the only record of
                    // a pending MediaStore row. A later Delete/Retry can retry.
                    manifest.state = JobState.FAILED
                    manifest.lastError = "Pending MediaStore row could not be deleted; job kept"
                    runCatching { store.writeManifest(dir, manifest) }
                    updateUi()
                    return@launch
                }
            }
            // A corrupt manifest has no reliable URI list; preserve the prior
            // user-confirmed behavior of removing only its private spool dir.
            store.deleteJob(dir)
            updateUi()
        }
    }

    // ------------------------------------------------------------------ helpers

    private fun updateUi() {
        val summaries = store.scan().mapNotNull { entry ->
            when (entry) {
                is SpoolStore.ScanEntry.Valid -> entry.manifest.let { m ->
                    QueueJobSummary(m.jobId, when (m.kind) {
                        QueueKind.NIGHT -> "Night"
                        QueueKind.AEB -> "AEB"
                        QueueKind.FOCUS_STACK -> "Focus stack"
                    },
                        m.state, m.attempts, m.createdAtMs, m.outputBase, m.lastError)
                }
                is SpoolStore.ScanEntry.Corrupt -> QueueJobSummary(
                    entry.dir.name, "Damaged", JobState.FAILED, 0, 0L, entry.dir.name, entry.reason,
                )
                is SpoolStore.ScanEntry.Uncommitted -> null
            }
        }
        val state = QueueUiState(summaries, pausedReason, timeoutBlocked)
        _uiState.value = state
        onUiChanged(state)
    }

    private fun ensurePendingUri(dir: File, m: QueueManifest, out: OutputMeta): Uri {
        out.uri?.let { return Uri.parse(it) }
        val uri = createPendingUri(out.name, out.mime)
        out.uri = uri.toString()
        store.writeManifest(dir, m) // record-before-write (design §4)
        return uri
    }

    private fun createPendingUri(name: String, mime: String): Uri {
        val values = ContentValues().apply {
            put(MediaColumns.DISPLAY_NAME, name)
            put(MediaColumns.MIME_TYPE, mime)
            put(MediaColumns.RELATIVE_PATH, PHOTO_DIR)
            put(MediaColumns.IS_PENDING, 1)
        }
        return context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Cannot create $name")
    }

    private fun writeBytesToUri(uri: Uri, body: (OutputStream) -> Unit) {
        val stream = context.contentResolver.openOutputStream(uri) ?: throw IOException("Cannot write $uri")
        stream.use { body(it); it.flush() }
    }

    private fun publishUri(uri: Uri) {
        val done = ContentValues().apply { put(MediaColumns.IS_PENDING, 0) }
        check(context.contentResolver.update(uri, done, null, null) == 1) { "Cannot publish $uri" }
    }

    private fun deleteUri(uri: String?): Boolean {
        if (uri == null) return true
        return runCatching { context.contentResolver.delete(Uri.parse(uri), null, null) }
            .onFailure { Log.w(DeviceProfile.LOG_TAG, "Pending row delete failed for $uri", it) }
            .isSuccess
    }

    /** Clear a URI only after the provider confirms the delete call completed. */
    private fun clearUriIfDeleted(output: OutputMeta): Boolean {
        val uri = output.uri ?: return true
        if (!deleteUri(uri)) return false
        output.uri = null
        return true
    }

    private fun discardUnfinishedUris(m: QueueManifest) {
        for (output in m.outputs) {
            if (!output.complete) clearUriIfDeleted(output)
        }
    }

    /** Mark an unfinished output skipped only after its pending row is gone. */
    private fun skipOutput(output: OutputMeta, reason: String) {
        if (output.complete) return
        if (!clearUriIfDeleted(output)) {
            throw IOException("Cannot remove pending output ${output.name}")
        }
        output.skipped = reason
    }

    private fun resolveLook(m: QueueManifest): LutData? =
        LookResolver.resolveForManifest(context.filesDir, m.lookId, m.customLookName)

    private fun lookLabel(m: QueueManifest): String =
        if (m.customLookName != null) "CUSTOM:${m.customLookName}" else m.lookId

    private fun writeBefore(base: String, bitmap: Bitmap) {
        val scale = 2048f / maxOf(bitmap.width, bitmap.height)
        val scaled = if (scale < 1f) {
            Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * scale).roundToInt().coerceAtLeast(1),
                (bitmap.height * scale).roundToInt().coerceAtLeast(1),
                true,
            )
        } else {
            bitmap
        }
        try {
            BeforeCache.write(BeforeCache.dir(context.filesDir), base) { out ->
                check(scaled.compress(Bitmap.CompressFormat.JPEG, 90, out)) { "before encode failed" }
            }
        } finally {
            if (scaled !== bitmap) scaled.recycle()
        }
    }

    private fun rotateIfNeeded(bitmap: Bitmap, degrees: Int): Bitmap =
        if (degrees == 0) bitmap else Bitmap.createBitmap(
            bitmap, 0, 0, bitmap.width, bitmap.height,
            Matrix().apply { postRotate(degrees.toFloat()) }, true,
        )

    private fun noiseSigma(frame: FrameMeta): Float =
        (6f + frame.iso.coerceAtLeast(0) / 400f * 3.5f).coerceIn(8f, 36f)

    private fun doublesOf(values: FloatArray): DoubleArray = DoubleArray(values.size) { values[it].toDouble() }

    private fun calibrationOf(frames: List<FrameMeta>, m: QueueManifest): FloatArray =
        CaptureMetadata.frameCalibration(
            frames.map { it.dynamicBlack },
            frames.map { it.dynamicWhite },
            m.sessionBlackPattern,
            m.sessionWhite,
        )

    private fun wbOf(result: android.hardware.camera2.TotalCaptureResult): FloatArray =
        MediaStoreSaver.renderWb(result)

    private fun forwardMatrix(
        chars: CameraCharacteristics,
        key: CameraCharacteristics.Key<ColorSpaceTransform>,
    ): FloatArray {
        val matrix = chars.get(key) ?: return floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        return FloatArray(9) { i -> matrix.getElement(i % 3, i / 3).toFloat() }
    }
}
