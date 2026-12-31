package com.m55.camera.night

import java.nio.ByteBuffer

/**
 * JNI bridge to the C++20/ARM64 NEON bracket-fusion core (:night-processor).
 * Three packed RAW brackets (0.25x / 1.0x / 4.0x relative exposure) are fused
 * into one linear 16-bit frame and rendered to a full-resolution RGBA image
 * (pass 9; was a half-resolution preview).
 * The caller always keeps the three DNG originals plus the centre JPEG; this
 * output is an exposure-fusion companion image ("HDR FUSE"), not a
 * sensor-stack HDR10 or Log capture.
 */
object AebFusion {

    data class Request(
        val raw: List<ByteBuffer>,
        val width: Int,
        val height: Int,
        /** n*5: [4 per-channel black, white] per frame; empty = session statics. */
        val frameCalibration: FloatArray,
        /** 3 exposure-unit values (exposureTimeNs * ISO); ratios > 64 are rejected natively. */
        val exposures: FloatArray,
        /** n*8: [S, O] per row-major quad channel; NaN entries use the fallback sigma. */
        val noiseProfiles: FloatArray,
        val rGain: Float,
        val gGain: Float,
        val bGain: Float,
        val useLocalToneMapping: Boolean,
        /** 9 row-major linear-sRGB matrix, or empty for no colour conversion. */
        val colorMatrix: FloatArray,
        /** shadingW * shadingH * 4 remaining-correction gains, or empty. */
        val shadingGains: FloatArray,
        val shadingWidth: Int,
        val shadingHeight: Int,
    )

    init {
        System.loadLibrary("m55_night")
    }

    /** Returns the full-resolution RGBA render, or null when the fusion is rejected. */
    fun fuse(request: Request): ByteBuffer? {
        require(request.raw.size == 3) { "AEB fusion needs exactly 3 RAW frames" }
        require(request.width == 4080 || request.width == 4096) { "Unsupported RAW width" }
        require(request.height == 3072) { "Unsupported RAW height" }
        val out = ByteBuffer.allocateDirect(request.width * request.height * 4)
        val ok = nativeFuseBracket(
            raw0 = request.raw[0],
            raw1 = request.raw[1],
            raw2 = request.raw[2],
            width = request.width,
            height = request.height,
            frameCalibration = request.frameCalibration,
            exposures = request.exposures,
            noiseProfiles = request.noiseProfiles,
            rGain = request.rGain,
            gGain = request.gGain,
            bGain = request.bGain,
            useLocalToneMapping = request.useLocalToneMapping,
            colorMatrix = request.colorMatrix,
            shadingGains = request.shadingGains,
            shadingWidth = request.shadingWidth,
            shadingHeight = request.shadingHeight,
            outPreviewRgba = out,
        )
        if (!ok) return null
        out.rewind()
        return out
    }

    private external fun nativeFuseBracket(
        raw0: ByteBuffer,
        raw1: ByteBuffer,
        raw2: ByteBuffer,
        width: Int,
        height: Int,
        frameCalibration: FloatArray,
        exposures: FloatArray,
        noiseProfiles: FloatArray,
        rGain: Float,
        gGain: Float,
        bGain: Float,
        useLocalToneMapping: Boolean,
        colorMatrix: FloatArray,
        shadingGains: FloatArray,
        shadingWidth: Int,
        shadingHeight: Int,
        outPreviewRgba: ByteBuffer,
    ): Boolean
}
