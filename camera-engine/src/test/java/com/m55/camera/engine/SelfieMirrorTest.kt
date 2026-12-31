package com.m55.camera.engine

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pass-9 selfie mirror (docs/research-pass-9.md §4B): pure flip cores,
 * the stored-space axis rule, and the direct-buffer flips used by the
 * Night/AEB/LongExp save paths (RAW untouched).
 */
class SelfieMirrorTest {

    private fun grid(w: Int, h: Int) = IntArray(w * h) { it }

    @Test fun horizontalFlipReversesEachRow() {
        val pixels = grid(4, 2) // rows: 0 1 2 3 / 4 5 6 7
        SelfieMirror.flipHorizontalInPlace(pixels, 4, 2)
        assertArrayEquals(intArrayOf(3, 2, 1, 0, 7, 6, 5, 4), pixels)
    }

    @Test fun verticalFlipReversesRowOrder() {
        val pixels = grid(3, 3)
        SelfieMirror.flipVerticalInPlace(pixels, 3, 3)
        assertArrayEquals(intArrayOf(6, 7, 8, 3, 4, 5, 0, 1, 2), pixels)
    }

    @Test fun doubleFlipIsIdentity() {
        val pixels = grid(5, 4)
        val original = pixels.copyOf()
        SelfieMirror.flipHorizontalInPlace(pixels, 5, 4)
        SelfieMirror.flipHorizontalInPlace(pixels, 5, 4)
        assertArrayEquals(original, pixels)
        SelfieMirror.flipVerticalInPlace(pixels, 5, 4)
        SelfieMirror.flipVerticalInPlace(pixels, 5, 4)
        assertArrayEquals(original, pixels)
    }

    @Test fun storedAxisRule() {
        // Display mirror = stored vertical flip exactly at 90/270.
        assertFalse(SelfieMirror.storedFlipIsVertical(0))
        assertTrue(SelfieMirror.storedFlipIsVertical(90))
        assertFalse(SelfieMirror.storedFlipIsVertical(180))
        assertTrue(SelfieMirror.storedFlipIsVertical(270))
        assertFalse(SelfieMirror.storedFlipIsVertical(360))
        assertTrue(SelfieMirror.storedFlipIsVertical(-90))
        assertFalse(SelfieMirror.storedFlipIsVertical(45))
    }

    @Test fun exifNormalIsWrittenAfterReencode() {
        // androidx.exifinterface ExifInterface.ORIENTATION_NORMAL == 1.
        assertEquals(1, SelfieMirror.EXIF_ORIENTATION_NORMAL)
    }

    private fun rgbaBuffer(pixels: IntArray): ByteBuffer {
        val buffer = ByteBuffer.allocateDirect(pixels.size * 4).order(ByteOrder.nativeOrder())
        buffer.asIntBuffer().put(pixels)
        buffer.rewind()
        return buffer
    }

    private fun readInts(buffer: ByteBuffer, count: Int): IntArray {
        val out = IntArray(count)
        // duplicate() on Android resets byte order to BIG_ENDIAN; restore it.
        buffer.duplicate().order(buffer.order()).asIntBuffer().get(out)
        return out
    }

    @Test fun bufferHorizontalFlip() {
        val buffer = rgbaBuffer(grid(4, 2))
        SelfieMirror.flipBuffer(buffer, 4, 2, vertical = false)
        assertArrayEquals(intArrayOf(3, 2, 1, 0, 7, 6, 5, 4), readInts(buffer, 8))
    }

    @Test fun bufferVerticalFlip() {
        val buffer = rgbaBuffer(grid(4, 2))
        SelfieMirror.flipBuffer(buffer, 4, 2, vertical = true)
        assertArrayEquals(intArrayOf(4, 5, 6, 7, 0, 1, 2, 3), readInts(buffer, 8))
    }

    @Test fun bufferFlipLeavesPixelsIntactAtOddWidth() {
        val buffer = rgbaBuffer(grid(5, 1))
        SelfieMirror.flipBuffer(buffer, 5, 1, vertical = false)
        assertArrayEquals(intArrayOf(4, 3, 2, 1, 0), readInts(buffer, 5))
    }
}
