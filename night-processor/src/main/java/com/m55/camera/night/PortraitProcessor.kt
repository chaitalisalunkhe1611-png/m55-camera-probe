package com.m55.camera.night

import android.graphics.Bitmap
import java.nio.ByteBuffer
import java.nio.ByteOrder

object PortraitProcessor {
    init { System.loadLibrary("m55_night") }

    /** Returns false for an empty/uniform matte. Caller owns the mutable, native-pixel bitmap. */
    fun render(image: Bitmap, mask: ByteBuffer, width: Int, height: Int, aperture: Float): Boolean {
        require(image.isMutable && !image.isRecycled && image.config == Bitmap.Config.ARGB_8888)
        require(width in 2..1024 && height in 2..1024 && aperture in 1.4f..8f)
        val bytes = width * height * Float.SIZE_BYTES
        require(mask.remaining() >= bytes)
        // ML Kit returns float confidences. Normalize both byte order and alignment for JNI.
        val direct = ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder())
        val source = mask.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer().apply { limit(width * height) }
        direct.asFloatBuffer().put(source)
        val result = nativeRender(image, direct, width, height, aperture)
        check(result >= 0) { "Invalid portrait buffer or native allocation failure" }
        return result == 1
    }

    private external fun nativeRender(
        bitmap: Bitmap,
        mask: ByteBuffer,
        maskW: Int,
        maskH: Int,
        aperture: Float,
    ): Int
}
