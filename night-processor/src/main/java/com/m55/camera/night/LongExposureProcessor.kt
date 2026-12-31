package com.m55.camera.night

import android.media.Image
import android.util.Size
import java.nio.ByteBuffer

class LongExposureProcessor {
    private var nativeHandle: Long = 0L
    private var width: Int = 0
    private var height: Int = 0

    @Synchronized
    fun begin(
        size: Size,
        trails: Boolean,
        blacks: FloatArray,
        white: Int,
        noiseProfile: FloatArray,
        fallbackSigma: Float,
    ) {
        cancel()
        width = size.width
        height = size.height
        nativeHandle = nativeBeginLe(
            width = width,
            height = height,
            trails = trails,
            blacks = blacks,
            white = white,
            noise = noiseProfile,
            fallbackSigma = fallbackSigma,
        )
        check(nativeHandle != 0L) { "Cannot allocate Long Exposure session" }
    }

    @Synchronized
    fun addFrame(image: Image): Int {
        check(nativeHandle != 0L && image.width == width && image.height == height)
        val plane = image.planes.single()
        require(plane.pixelStride == 2) { "RAW pixelStride ${plane.pixelStride}" }
        val count = nativeAddFrameLe(nativeHandle, plane.buffer.slice(), plane.rowStride)
        check(count > 0) { "Long Exposure frame rejected" }
        return count
    }

    data class FinishOutput(
        val frames: Int,
        val rawSize: Size,
        val mosaicBuffer: ByteBuffer,
        val previewSize: Size,
        val previewRgbaBuffer: ByteBuffer,
    )

    @Synchronized
    fun finish(rGain: Float, gGain: Float, bGain: Float): FinishOutput? {
        val handle = nativeHandle
        if (handle == 0L || width <= 0 || height <= 0) return null
        val rawBytes = width * height * 2
        // Pass-9: full-resolution render (was half-res).
        val previewW = width
        val previewH = height
        val mosaic = ByteBuffer.allocateDirect(rawBytes)
        val rgba = ByteBuffer.allocateDirect(previewW * previewH * 4)
        val frames = nativeFinishLe(handle, mosaic, rgba, rGain, gGain, bGain)
        nativeHandle = 0L
        if (frames <= 0) return null
        mosaic.rewind()
        rgba.rewind()
        return FinishOutput(frames, Size(width, height), mosaic, Size(previewW, previewH), rgba)
    }

    @Synchronized
    fun cancel() {
        if (nativeHandle != 0L) {
            nativeCancelLe(nativeHandle)
            nativeHandle = 0L
        }
    }

    private external fun nativeBeginLe(
        width: Int,
        height: Int,
        trails: Boolean,
        blacks: FloatArray,
        white: Int,
        noise: FloatArray,
        fallbackSigma: Float,
    ): Long

    private external fun nativeAddFrameLe(
        handle: Long,
        buffer: ByteBuffer,
        rowStride: Int,
    ): Int

    private external fun nativeFinishLe(
        handle: Long,
        outRaw: ByteBuffer,
        outRgba: ByteBuffer,
        rGain: Float,
        gGain: Float,
        bGain: Float,
    ): Int

    private external fun nativeCancelLe(handle: Long)

    companion object {
        init {
            System.loadLibrary("m55_night")
        }
    }
}
