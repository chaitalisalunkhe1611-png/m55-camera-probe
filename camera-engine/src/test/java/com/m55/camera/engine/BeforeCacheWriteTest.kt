package com.m55.camera.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/** Regression: a failed preview write must not leak a temp file or overwrite a good preview. */
class BeforeCacheWriteTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun successfulWriteLeavesOnlyTheFinalFile() {
        val dir = tmp.newFolder("before")
        val out = BeforeCache.write(dir, "M55_1", capBytes = 1024) { it.write(byteArrayOf(1, 2, 3)) }
        assertEquals(listOf("M55_1.jpg"), dir.list()!!.sorted())
        assertEquals(3L, out.length())
        assertEquals(out, BeforeCache.find(dir, "M55_1"))
    }

    @Test fun failedWriterLeavesNoTempFileAndNoPreview() {
        val dir = tmp.newFolder("before")
        try {
            BeforeCache.write(dir, "M55_2", capBytes = 1024) {
                it.write(byteArrayOf(9, 9))
                throw IOException("disk full")
            }
            fail("expected IOException")
        } catch (expected: IOException) {
            // expected
        }
        assertEquals(emptyList<String>(), dir.list()!!.toList())
        assertNull(BeforeCache.find(dir, "M55_2"))
    }

    @Test fun failedWriteKeepsThePreviousGoodPreview() {
        val dir = tmp.newFolder("before")
        BeforeCache.write(dir, "M55_3", capBytes = 1024) { it.write(byteArrayOf(7)) }
        try {
            BeforeCache.write(dir, "M55_3", capBytes = 1024) { throw IOException("boom") }
        } catch (expected: IOException) {
            // expected
        }
        val kept = BeforeCache.find(dir, "M55_3")
        assertTrue(kept != null && kept.readBytes().contentEquals(byteArrayOf(7)))
        assertFalse(File(dir, "M55_3.jpg.tmp").exists())
    }
}
