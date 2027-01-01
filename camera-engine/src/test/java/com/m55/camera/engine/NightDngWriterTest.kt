package com.m55.camera.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Binary layout checks for the deferred DNG writer (no Android runtime needed). */
class NightDngWriterTest {
    private data class Entry(val type: Int, val count: Int, val record: Int)

    private fun u16(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xff) or ((bytes[offset + 1].toInt() and 0xff) shl 8)

    private fun u32(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xff) or
            ((bytes[offset + 1].toInt() and 0xff) shl 8) or
            ((bytes[offset + 2].toInt() and 0xff) shl 16) or
            ((bytes[offset + 3].toInt() and 0xff) shl 24)

    private fun entries(bytes: ByteArray): Map<Int, Entry> {
        val ifd = u32(bytes, 4)
        val count = u16(bytes, ifd)
        return (0 until count).associate { i ->
            val record = ifd + 2 + i * 12
            u16(bytes, record) to Entry(u16(bytes, record + 2), u32(bytes, record + 4), record)
        }
    }

    @Test fun writesSpecTagsAndExactRawStrip() {
        val raw = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(100); putShort(200); putShort(300); putShort(400); flip()
        }
        val rawBytes = ByteArray(8) { i -> raw.get(i) }
        val identity = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        val id = ByteArray(16) { (it + 1).toByte() }
        val meta = NightDngWriter.Meta(
            width = 2, height = 2, orientationExif = 1, cfa = "GBRG",
            blackPattern = intArrayOf(10, 20, 30, 40), whiteLevel = 1023,
            forwardD65 = identity, forwardStdA = identity,
            asShotNeutral = floatArrayOf(.5f, 1f, .5f), rawUniqueId = id,
        )
        val output = ByteArrayOutputStream()
        NightDngWriter.write(output, meta, raw)
        val bytes = output.toByteArray()
        assertEquals(0x49, bytes[0].toInt() and 0xff)
        assertEquals(0x49, bytes[1].toInt() and 0xff)
        assertEquals(42, u16(bytes, 2))

        val entries = entries(bytes)
        assertEquals(1, entries.getValue(50706).type) // DNGVersion: BYTE[4]
        assertEquals(4, entries.getValue(50706).count)
        assertEquals(1, entries.getValue(50707).type) // DNGBackwardVersion: BYTE[4]
        assertEquals(5, entries.getValue(50714).type) // BlackLevel: RATIONAL[4]
        assertEquals(4, entries.getValue(50714).count)
        assertEquals(5, entries.getValue(50718).type) // DefaultScale: RATIONAL[2]
        assertEquals(2, entries.getValue(50718).count)
        assertEquals(10, entries.getValue(50964).type) // ForwardMatrix1: SRATIONAL[9]
        assertEquals(9, entries.getValue(50964).count)
        assertEquals(10, entries.getValue(50965).type) // ForwardMatrix2: SRATIONAL[9]
        assertEquals(9, entries.getValue(50965).count)
        assertEquals(5, entries.getValue(50780).type) // BestQualityScale: RATIONAL[1]
        assertEquals(1, entries.getValue(50781).type) // RawDataUniqueID: BYTE[16]
        assertEquals(16, entries.getValue(50781).count)
        assertTrue(!entries.containsKey(50741)) // MakerNoteSafety is not a raw ID.

        val versionRecord = entries.getValue(50706).record
        assertTrue(bytes.copyOfRange(versionRecord + 8, versionRecord + 12)
            .contentEquals(byteArrayOf(1, 4, 0, 0)))
        val idRecord = entries.getValue(50781).record
        val idOffset = u32(bytes, idRecord + 8)
        assertTrue(bytes.copyOfRange(idOffset, idOffset + 16).contentEquals(id))

        val stripOffset = u32(bytes, entries.getValue(273).record + 8)
        assertEquals(0, stripOffset % 2)
        assertEquals(rawBytes.size, u32(bytes, entries.getValue(279).record + 8))
        assertTrue(bytes.copyOfRange(stripOffset, stripOffset + rawBytes.size).contentEquals(rawBytes))
    }

    @Test fun rejectsInvalidCfaAndBlackWhiteMetadata() {
        val identity = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        fun meta(cfa: String, black: IntArray) = NightDngWriter.Meta(
            width = 2, height = 2, orientationExif = 1, cfa = cfa,
            blackPattern = black, whiteLevel = 1023,
            forwardD65 = identity, forwardStdA = identity,
            asShotNeutral = floatArrayOf(.5f, 1f, .5f),
        )
        val raw = ByteBuffer.allocate(8)
        assertThrows(IllegalArgumentException::class.java) {
            NightDngWriter.write(ByteArrayOutputStream(), meta("RRRR", intArrayOf(10, 20, 30, 40)), raw)
        }
        assertThrows(IllegalArgumentException::class.java) {
            NightDngWriter.write(ByteArrayOutputStream(), meta("GBRG", intArrayOf(1023, 20, 30, 40)), raw)
        }
    }

    @Test fun asShotNeutralNeverEmitsNonFiniteValues() {
        val neutral = NightDngWriter.asShotNeutral(
            floatArrayOf(Float.MIN_VALUE, Float.MAX_VALUE, 1f, Float.MIN_VALUE),
        )
        assertTrue(neutral.all { it.isFinite() && it > 0f })
    }
}
