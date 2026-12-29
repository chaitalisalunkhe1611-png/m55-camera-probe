package com.m55.camera.night

import java.nio.ByteBuffer

object SharpnessScorer {
    init {
        System.loadLibrary("m55_night")
    }

    fun score(
        luma: ByteBuffer,
        width: Int,
        height: Int,
        roiL: Int,
        roiT: Int,
        roiR: Int,
        roiB: Int,
    ): Float {
        require(luma.isDirect && width > 0 && height > 0)
        require(luma.remaining() >= width * height)
        return nativeScore(luma.slice(), width, height, roiL, roiT, roiR, roiB)
            .takeIf { it.isFinite() && it >= 0f } ?: 0f
    }

    private external fun nativeScore(
        luma: ByteBuffer,
        w: Int,
        h: Int,
        roiL: Int,
        roiT: Int,
        roiR: Int,
        roiB: Int,
    ): Float
}
