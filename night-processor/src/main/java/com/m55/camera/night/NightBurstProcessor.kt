package com.m55.camera.night

import android.media.Image
import android.util.Size
import java.nio.ByteBuffer

/**
 * JNI bridge to the C++20/ARM64 NEON RAW burst align-and-merge engine (:night-processor).
 * Holds burst frames in native memory so the 256 MB Dalvik heap is never pressured.
 */
class NightBurstProcessor : AutoCloseable {

    data class MergeOutput(
        val referenceFrameIndex: Int,
        val rawSize: Size,
        val mergedRawBuffer: ByteBuffer,
        val previewSize: Size,
        val previewRgbaBuffer: ByteBuffer,
    )

    private var nativeHandle: Long = 0L
    private var width: Int = 0
    private var height: Int = 0

    @Synchronized
    fun beginBurst(
        rawSize: Size,
        maxFrames: Int,
        blackLevel: Int,
        whiteLevel: Int,
        noiseSigma: Float,
    ) {
        cancel()
        width = rawSize.width
        height = rawSize.height
        nativeHandle = nativeBeginBurst(
            width = width,
            height = height,
            maxFrames = maxFrames,
            blackLevel = blackLevel,
            whiteLevel = whiteLevel,
            noiseSigma = noiseSigma,
        )
        check(nativeHandle != 0L) { "Cannot allocate Night processing session" }
    }

    @Synchronized
    fun addFrame(image: Image): Int {
        check(nativeHandle != 0L && image.width == width && image.height == height)
        val plane = image.planes.single()
        require(plane.pixelStride == 2)
        // The ImageReader callback owns the Image. A slice exposes exactly remaining() to JNI.
        val count = nativeAddFrame(nativeHandle, plane.buffer.slice(), plane.rowStride)
        check(count > 0) { "Invalid or incomplete Night frame" }
        return count - 1
    }

    /**
     * Pass-7 durable-queue path: add a packed frame read back from the spool
     * file (rowStride = width*2) instead of a live camera [Image]. The native
     * side copies it into the burst session exactly like [addFrame].
     */
    @Synchronized
    fun addFramePacked(packed: ByteBuffer): Int {
        check(nativeHandle != 0L) { "Night burst not begun" }
        require(packed.isDirect && packed.remaining() >= width * height * 2) { "Packed frame too small" }
        val count = nativeAddFrame(nativeHandle, packed.slice(), width * 2)
        check(count > 0) { "Invalid or incomplete Night frame" }
        return count - 1
    }

    @Synchronized
    fun mergeAndFinish(
        rGain: Float,
        gGain: Float,
        bGain: Float,
        useLocalToneMapping: Boolean = true,
        noiseProfiles: FloatArray = FloatArray(0),
        frameCalibration: FloatArray = FloatArray(0),
        colorMatrix: FloatArray = FloatArray(0),
        shadingGains: FloatArray = FloatArray(0),
        shadingWidth: Int = 0,
        shadingHeight: Int = 0,
    ): MergeOutput? {
        val handle = nativeHandle
        if (handle == 0L || width <= 0 || height <= 0) return null
        // Keep ownership until all direct allocations succeed. close() can still reclaim it.
        val rawBytes = width * height * 2
        val previewW = width / 2
        val previewH = height / 2
        val previewBytes = previewW * previewH * 4

        try {
            val mergedRaw = ByteBuffer.allocateDirect(rawBytes)
            val previewRgba = ByteBuffer.allocateDirect(previewBytes)

            val refIdx = nativeMergeAndFinish(
                handle = handle,
                outMergedRawBuffer = mergedRaw,
                outPreviewRgbaBuffer = previewRgba,
                rGain = rGain,
                gGain = gGain,
                bGain = bGain,
                useLocalToneMapping = useLocalToneMapping,
                noiseProfiles = noiseProfiles,
                frameCalibration = frameCalibration,
                colorMatrix = colorMatrix,
                shadingGains = shadingGains,
                shadingWidth = shadingWidth,
                shadingHeight = shadingHeight,
            )
            nativeHandle = 0L // nativeMergeAndFinish consumes the token even on failure
            if (refIdx < 0) return null

            mergedRaw.rewind()
            previewRgba.rewind()
            return MergeOutput(
                referenceFrameIndex = refIdx,
                rawSize = Size(width, height),
                mergedRawBuffer = mergedRaw,
                previewSize = Size(previewW, previewH),
                previewRgbaBuffer = previewRgba,
            )
        } catch (failure: Throwable) {
            // Allocation can fail before JNI is entered. Reclaim that session;
            // after a native call the handle is already cleared and cancel is
            // intentionally not repeated.
            if (nativeHandle == handle) {
                nativeHandle = 0L
                runCatching { nativeCancelBurst(handle) }
            }
            throw failure
        }
    }

    @Synchronized
    fun cancel() {
        if (nativeHandle != 0L) {
            nativeCancelBurst(nativeHandle)
            nativeHandle = 0L
        }
    }

    override fun close() = cancel()

    private external fun nativeBeginBurst(
        width: Int,
        height: Int,
        maxFrames: Int,
        blackLevel: Int,
        whiteLevel: Int,
        noiseSigma: Float,
    ): Long

    private external fun nativeAddFrame(
        handle: Long,
        rawDirectBuffer: ByteBuffer,
        rowStrideBytes: Int,
    ): Int

    private external fun nativeMergeAndFinish(
        handle: Long,
        outMergedRawBuffer: ByteBuffer,
        outPreviewRgbaBuffer: ByteBuffer,
        rGain: Float,
        gGain: Float,
        bGain: Float,
        useLocalToneMapping: Boolean,
        noiseProfiles: FloatArray,
        frameCalibration: FloatArray,
        colorMatrix: FloatArray,
        shadingGains: FloatArray,
        shadingWidth: Int,
        shadingHeight: Int,
    ): Int

    private external fun nativeCancelBurst(handle: Long)

    companion object {
        init {
            System.loadLibrary("m55_night")
        }
    }
}
