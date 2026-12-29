package com.m55.camera.night

import android.graphics.Bitmap
import java.nio.ByteBuffer

/**
 * JNI bridge to the pass-7 colour-look interpolator (:night-processor,
 * `look_jni.cpp`). Applies a packed uint16 RGB LUT (red fastest, values
 * 0..65535) in place with tetrahedral interpolation and deterministic
 * 8x8 ordered dither. Callers skip this entirely for the Original look so
 * HAL bytes stay bit-exact; the gate (`HeavyWorkGate` in :camera-engine)
 * serializes full-resolution work.
 */
object LookProcessor {
    init {
        System.loadLibrary("m55_night")
    }

    /** Apply to a direct RGBA8888 buffer (position/limit untouched; whole backing array). */
    fun applyToRgba(rgba: ByteBuffer, width: Int, height: Int, strideBytes: Int, lut: ByteBuffer, lutSize: Int): Boolean {
        require(rgba.isDirect && lut.isDirect) { "Look buffers must be direct" }
        require(width > 0 && height > 0 && strideBytes >= width * 4)
        require(lutSize in 2..65 && lut.remaining() >= lutSize * lutSize * lutSize * 3 * 2)
        return nativeApplyLookRgba(rgba, width, height, strideBytes, lut, lutSize, true)
    }

    /** Apply in place on an opaque-or-not ARGB_8888 bitmap. */
    fun applyToBitmap(bitmap: Bitmap, lut: ByteBuffer, lutSize: Int): Boolean {
        require(!bitmap.isRecycled && bitmap.config == Bitmap.Config.ARGB_8888) { "Bitmap must be ARGB_8888" }
        require(lut.isDirect && lutSize in 2..65)
        return nativeApplyLookBitmap(bitmap, lut, lutSize, true)
    }

    private external fun nativeApplyLookRgba(
        rgba: ByteBuffer,
        w: Int,
        h: Int,
        stride: Int,
        lut: ByteBuffer,
        lutSize: Int,
        dither: Boolean,
    ): Boolean

    private external fun nativeApplyLookBitmap(
        bitmap: Bitmap,
        lut: ByteBuffer,
        lutSize: Int,
        dither: Boolean,
    ): Boolean
}
