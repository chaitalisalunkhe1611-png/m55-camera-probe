package com.m55.camera.engine

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class FramePairerTest {
    private val raw = FramePairer.Expected(raw = true, jpeg = false)
    private val both = FramePairer.Expected(raw = true, jpeg = true)
    private val jpeg = FramePairer.Expected(raw = false, jpeg = true)

    @Test fun outOfOrderAebMatchesByTimestampAndReturnsRequestOrder() {
        val p = FramePairer<String, Int, String>(listOf(raw, both, raw), 100L)
        p.raw(33, 3)
        p.jpeg(22, "centre")
        p.result(33, 2, "plus")
        p.result(11, 0, "minus")
        p.raw(11, 1)
        p.raw(22, 2)
        assertNull(p.takeReady(20))
        p.result(22, 1, "zero")
        val frames = checkNotNull(p.takeReady(40))
        assertEquals(listOf("minus", "zero", "plus"), frames.map { it.result })
        assertEquals(listOf(1, 2, 3), frames.map { it.raw })
        assertEquals(listOf(null, "centre", null), frames.map { it.jpeg })
        assertEquals(0, p.captured)
        assertThrows(IllegalStateException::class.java) { p.raw(11, 5) }
    }

    @Test fun portraitDoesNotWaitForRaw() {
        val p = FramePairer<Int, Int, Int>(listOf(jpeg), 100)
        p.jpeg(60, 1)
        p.result(60, 0, 2)
        assertNull(checkNotNull(p.takeReady(99)).single().raw)
    }

    @Test fun nightHandlesReorderedNativeSlotsAndResults() {
        val p = FramePairer<Long, Long, Long>(List(8) { raw }, 5000)
        for (i in 1L..8L) p.raw(i, 8L - i)
        for (i in 8L downTo 1L) p.result(i, (i - 1).toInt(), i)
        checkNotNull(p.takeReady(20)).forEach { assertEquals(8L, it.result + checkNotNull(it.raw)) }
    }

    @Test fun missingImageExpiresWithoutAnotherInput() {
        val p = FramePairer<Int, Int, Int>(listOf(both), 100)
        p.result(1, 0, 12)
        p.raw(1, 5)
        assertNull(p.takeReady(30))
        assertFalse(p.expire(99))
        assertTrue(p.expire(100))
        assertEquals(0, p.captured)
        assertThrows(IllegalStateException::class.java) { p.jpeg(1, 10) }
    }

    @Test fun duplicateAndForeignImagesAreBoundedAndRejected() {
        val p = FramePairer<Int, Int, Int>(listOf(both), 100)
        p.raw(1, 1)
        assertThrows(IllegalStateException::class.java) { p.raw(1, 2) }
        assertThrows(IllegalStateException::class.java) { p.jpeg(2, 3) }
        p.clear()
        assertThrows(IllegalStateException::class.java) { p.result(1, 0, 4) }
    }

    @Test fun rawPackerAcceptsMissingLastPaddingAndRejectsShortRows() {
        val src = ByteBuffer.allocateDirect(16)
        for (i in 0..15) src.put(i.toByte())
        src.position(2).limit(12)
        val packed = packRaw(src, 6, 2, 2)
        assertTrue(packed.isDirect)
        assertArrayEquals(byteArrayOf(2, 3, 4, 5, 8, 9, 10, 11), ByteArray(8).also { packed.get(it) })
        assertEquals(2, src.position())
        assertThrows(IllegalArgumentException::class.java) { packRaw(src, 3, 2, 2) }
        assertThrows(IllegalArgumentException::class.java) { packRaw(src, 7, 2, 2) }
    }
}
