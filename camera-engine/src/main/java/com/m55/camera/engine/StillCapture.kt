package com.m55.camera.engine

import android.graphics.ImageFormat
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.Image
import android.os.SystemClock
import android.view.Surface
import com.m55.camera.night.NightBurstProcessor
import java.nio.ByteBuffer
import kotlin.math.roundToInt

internal sealed interface RawFrame {
    data class Packed(val bytes: ByteBuffer) : RawFrame
    data class Night(val slot: Int) : RawFrame

    /** Pass-7 durable spool: plane copied to `frame<acquisitionIndex>.raw` in the job dir. */
    data class Spool(val acquisitionIndex: Int, val timestamp: Long) : RawFrame
}

internal typealias StillFrame = FramePairer.Frame<TotalCaptureResult, RawFrame, ByteBuffer>

/** Owns exactly one capture, then moves (including the Night token) to the single save worker. */
internal class StillCapture(
    state: CameraEngineState,
    private val controls: ManualControlsState,
    requests: CameraRequests,
    val orientation: Int,
    /** Non-null for durable Night/AEB captures: RAW planes spool to disk instead of RAM/native. */
    val spool: SpoolSession? = null,
) : AutoCloseable {
    val mode = state.captureMode
    val caps = requests.caps
    val characteristics = requests.chars
    val hotPixels = state.hotPixelCorrection
    val ltm = state.localToneMappingEnabled
    val aebFusion = state.aebFusionEnabled && state.captureMode == CaptureMode.AEB
    val portrait = state.portrait
    val colorLook = state.colorLook
    val customLookName = state.customLookName
    /** Pass-9 selfie mirror (docs §4B): front lens + persisted preference. */
    val mirrorFront = state.mirrorFrontPhotos && caps.lens == CameraLens.FRONT
    private val base = requests.base(controls)
    private val exposures: List<Exposure> = when (mode) {
        CaptureMode.NIGHT -> {
            check(!state.thermalState.burstBlocked) { "Too hot for a Night burst" }
            val count = minOf(state.nightFrameCount, state.thermalState.maxNightFrames)
            val exposure = if (controls.isManualExposure) base else scale(0.71, DeviceProfile.NIGHT_HANDHELD_MAX_EXP_NS)
            List(count) { exposure }
        }
        CaptureMode.AEB -> listOf(0.25, 1.0, 4.0).map { multiplier ->
            scale(multiplier, if (controls.isManualExposure) caps.exposureTimeRangeNs.upper else DeviceProfile.AEB_MAX_EXP_NS)
        }
        CaptureMode.PHOTO, CaptureMode.PORTRAIT -> listOf(base)
        else -> error("Not a still mode")
    }
    private val outputs = exposures.indices.map { index ->
        FramePairer.Expected(
            raw = exposures.size > 1 || (mode == CaptureMode.PHOTO && state.captureFormat == CaptureFormat.RAW_AND_JPEG),
            jpeg = mode != CaptureMode.NIGHT && (mode != CaptureMode.AEB || index == 1),
        )
    }
    val count get() = exposures.size
    val exposureMs = exposures.sumOf { it.ns } / 1_000_000L
    val pairer = FramePairer<TotalCaptureResult, RawFrame, ByteBuffer>(
        outputs, SystemClock.uptimeMillis() + exposureMs + 12_000L,
    )
    val night = if (mode == CaptureMode.NIGHT && spool == null) NightBurstProcessor() else null
    init { check(CaptureMemoryLane.acquire(this)) { "Previous capture is still finishing" } }

    private fun scale(multiplier: Double, ceiling: Long): Exposure {
        val desired = base.ns * multiplier
        val ns = caps.exposureTimeRangeNs.clamp(desired.toLong()).coerceAtMost(ceiling)
        val iso = caps.isoRange.clamp((base.iso * desired / ns).roundToInt())
        return Exposure(iso, ns)
    }

    fun build(
        device: CameraDevice,
        requests: CameraRequests,
        state: CameraEngineState,
        jpeg: Surface,
        raw: Surface?,
    ): List<CaptureRequest> {
        if (outputs.any { it.raw }) check(raw != null && caps.rawSize != null) { "RAW unavailable" }
        night?.beginBurst(
            checkNotNull(caps.rawSize), count, caps.blackLevel, caps.whiteLevel,
            (6f + exposures.first().iso / 400f * 3.5f).coerceIn(8f, 36f),
        )
        return outputs.mapIndexed { index, output ->
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            builder.setTag(index)
            if (output.raw) builder.addTarget(checkNotNull(raw))
            if (output.jpeg) {
                builder.addTarget(jpeg)
                builder.set(CaptureRequest.JPEG_ORIENTATION, orientation)
                builder.set(CaptureRequest.JPEG_QUALITY, 97.toByte())
            }
            requests.apply(builder, state, controls, still = true, burst = exposures[index].takeIf { count > 1 })
            // Pass-9 ZSL + ISP still quality (docs §4D): resolved per output.
            // JPEG-only singles may take ZSL and HIGH_QUALITY edge/NR;
            // RAW-output stills pin the companion JPEG to OFF/OFF (RAW is
            // never ISP-processed); bursts get explicit ZSL=false.
            val jpegOnlySingle = count == 1 && !output.raw && output.jpeg
            val flashRequested = state.screenFlashActive ||
                (FlashPolicy.aeModeOrNull(
                    state.flashMode, caps.hasFlashHardware,
                    caps.aeFlashAutoAvailable, caps.aeFlashAlwaysAvailable,
                ) != null && !controls.isManualExposure)
            if (caps.enableZslAvailable) {
                builder.set(
                    CaptureRequest.CONTROL_ENABLE_ZSL,
                    StillRequestPolicy.enableZsl(
                        supported = true, mode = mode, jpegOnlySingle = jpegOnlySingle,
                        manualExposure = controls.isManualExposure, flashRequested = flashRequested,
                    ),
                )
            }
            if (jpegOnlySingle) {
                caps.edgeHighQualityMode?.let { builder.set(CaptureRequest.EDGE_MODE, it) }
                caps.noiseHighQualityMode?.let { builder.set(CaptureRequest.NOISE_REDUCTION_MODE, it) }
            } else if (output.raw) {
                if (caps.edgeKeyAvailable) builder.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)
                if (caps.noiseKeyAvailable) builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_OFF)
            }
            if (night != null) {
                builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_OFF)
                builder.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)
            }
            builder.build()
        }
    }

    fun result(request: CaptureRequest, result: TotalCaptureResult) {
        val ts = checkNotNull(result[CaptureResult.SENSOR_TIMESTAMP]) { "Missing sensor timestamp" }
        pairer.result(ts, request.tag as Int, result)
    }

    // Only called inside Image.use. No camera buffer is retained after the callback.
    fun image(image: Image) {
        val ts = image.timestamp
        when (image.format) {
            ImageFormat.JPEG -> {
                val buffer = image.planes.single().buffer.slice()
                require(buffer.remaining() in 1..(32 * 1024 * 1024)) { "Invalid JPEG" }
                val out = ByteBuffer.allocateDirect(buffer.remaining())
                out.put(buffer).flip()
                pairer.jpeg(ts, out)
            }
            ImageFormat.RAW_SENSOR -> {
                val size = checkNotNull(caps.rawSize)
                require(image.width == size.width && image.height == size.height)
                val data = when {
                    spool != null -> {
                        val plane = image.planes.single()
                        val index = spool.nextAcquisitionIndex()
                        spool.store.writeFrame(
                            spool.dir, index, plane.buffer.slice(), plane.rowStride,
                            plane.pixelStride, size.width, size.height,
                        )
                        RawFrame.Spool(index, ts)
                    }
                    night != null -> RawFrame.Night(night.addFrame(image))
                    else -> {
                        val plane = image.planes.single()
                        require(plane.pixelStride == 2)
                        RawFrame.Packed(packRaw(plane.buffer, plane.rowStride, size.width, size.height))
                    }
                }
                pairer.raw(ts, data)
            }
            else -> error("Unexpected image format")
        }
    }

    override fun close() {
        try {
            pairer.clear()
            night?.close()
            spool?.abort() // no-op once the job has committed
        } finally { CaptureMemoryLane.release(this) }
    }
}

/** A padded last row need not contain trailing padding. Respect the plane's position and limit. */
internal fun packRaw(buffer: ByteBuffer, rowStride: Int, width: Int, height: Int): ByteBuffer {
    require(width in 1..4096 && height in 1..3072)
    val bytes = width * 2
    val src = buffer.slice()
    require(rowStride >= bytes && (height - 1L) * rowStride + bytes <= src.remaining()) { "Truncated RAW plane" }
    val dst = ByteBuffer.allocateDirect(bytes * height)
    if (rowStride == bytes) {
        src.limit(bytes * height)
        dst.put(src)
    } else {
        for (row in 0 until height) {
            val start = row * rowStride
            src.limit(start + bytes).position(start)
            dst.put(src)
        }
    }
    dst.flip()
    return dst
}
