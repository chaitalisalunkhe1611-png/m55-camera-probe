package com.m55.camera.engine

import android.graphics.Bitmap
import java.nio.ByteBuffer

/**
 * Pass-9 front-camera selfie mirror (docs/research-pass-9.md §4B).
 *
 * The preference mirrors the *displayed* image horizontally. Saved HAL
 * JPEGs are decoded upright (ImageDecoder honours EXIF), flipped by rows,
 * and re-encoded unrotated with EXIF orientation rewritten to NORMAL, so
 * galleries and Quick Review show exactly what the preview showed — never
 * upside-down or double-flipped. Rendered RGBA buffers (Night/AEB HDR/
 * Long Exposure) are flipped in *stored* space before the shipped bitmap
 * rotation: the stored-space flip that equals a display-space horizontal
 * mirror is vertical for orientation 90/270 and horizontal otherwise
 * (conjugation of the reflection by the rotation). RAW DNG bytes are
 * never touched and keep their orientation tag.
 */
internal object SelfieMirror {

    /** EXIF orientation written after a decode-flip-reencode (pixels stored upright). */
    const val EXIF_ORIENTATION_NORMAL = 1

    fun flipHorizontalInPlace(pixels: IntArray, width: Int, height: Int) {
        require(width > 0 && height > 0 && pixels.size >= width * height)
        for (y in 0 until height) {
            var lo = y * width
            var hi = lo + width - 1
            while (lo < hi) {
                val t = pixels[lo]
                pixels[lo] = pixels[hi]
                pixels[hi] = t
                lo++
                hi--
            }
        }
    }

    fun flipVerticalInPlace(pixels: IntArray, width: Int, height: Int) {
        require(width > 0 && height > 0 && pixels.size >= width * height)
        for (y in 0 until height / 2) {
            val top = y * width
            val bottom = (height - 1 - y) * width
            for (x in 0 until width) {
                val t = pixels[top + x]
                pixels[top + x] = pixels[bottom + x]
                pixels[bottom + x] = t
            }
        }
    }

    /** True when the display-space horizontal mirror is a stored-space vertical flip. */
    fun storedFlipIsVertical(orientationDeg: Int): Boolean {
        val normalized = ((orientationDeg % 360) + 360) % 360
        return normalized == 90 || normalized == 270
    }

    /**
     * Flip a packed RGBA direct buffer in stored space, row by row (one
     * row of temporary storage, never a full-frame copy). Position-based
     * reads on a private duplicate (absolute bulk IntBuffer access is
     * API 35+; minSdk is 34). The duplicate's byte order is restored
     * explicitly — ByteBuffer.duplicate() does not preserve it — so pixel
     * quads move byte-identically under either order.
     */
    fun flipBuffer(buffer: ByteBuffer, width: Int, height: Int, vertical: Boolean) {
        require(width > 0 && height > 0)
        val ints = buffer.duplicate().order(buffer.order()).asIntBuffer()
        require(ints.capacity() >= width * height) { "RGBA buffer too small to mirror" }
        fun getRow(offset: Int, dst: IntArray) {
            val view = ints.duplicate()
            view.position(offset)
            view.get(dst)
        }
        fun putRow(offset: Int, src: IntArray) {
            val view = ints.duplicate()
            view.position(offset)
            view.put(src)
        }
        val rowA = IntArray(width)
        if (vertical) {
            val rowB = IntArray(width)
            for (y in 0 until height / 2) {
                val top = y * width
                val bottom = (height - 1 - y) * width
                getRow(top, rowA)
                getRow(bottom, rowB)
                putRow(top, rowB)
                putRow(bottom, rowA)
            }
        } else {
            for (y in 0 until height) {
                val offset = y * width
                getRow(offset, rowA)
                flipHorizontalInPlace(rowA, width, 1)
                putRow(offset, rowA)
            }
        }
    }

    /** Flip a decoded (already upright) bitmap horizontally in place. */
    fun flipBitmapHorizontal(bitmap: Bitmap) {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        flipHorizontalInPlace(pixels, bitmap.width, bitmap.height)
        bitmap.setPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
    }
}
