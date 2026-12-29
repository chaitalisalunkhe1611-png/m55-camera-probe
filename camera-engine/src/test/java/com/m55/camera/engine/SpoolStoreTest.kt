package com.m55.camera.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

/** Pass-7 spool: stride-correct frame copies, atomic manifest commit, scan/truncation. */
class SpoolStoreTest {

    private fun tempRoot(): File = Files.createTempDirectory("m55-spool").toFile()

    private fun shortsBuffer(values: IntArray): ByteBuffer {
        val buffer = ByteBuffer.allocate(values.size * 2).order(ByteOrder.nativeOrder())
        values.forEach { buffer.putShort(it.toShort()) }
        buffer.flip()
        return buffer
    }

    private fun readShorts(buffer: ByteBuffer): List<Int> {
        val view = buffer.duplicate().order(ByteOrder.nativeOrder())
        val out = ArrayList<Int>()
        while (view.remaining() >= 2) out += view.getShort().toInt() and 0xFFFF
        return out
    }

    private fun manifestFor(width: Int, height: Int, frames: List<FrameMeta>) = QueueManifest(
        jobId = "job_t", kind = QueueKind.NIGHT, state = JobState.COMMITTED, createdAtMs = 1L,
        cameraId = "0", width = width, height = height, cfa = "GBRG",
        sessionBlack = 64, sessionWhite = 1023, orientationDeg = 90,
        lookId = "ORIGINAL", customLookName = null, outputBase = "M55_ID0_NIGHT_t",
        activeRect = IntRect(0, 0, width, height),
        forwardD65 = FloatArray(9), forwardStdA = FloatArray(9),
        renderFrameAcquisition = 0, renderWb = floatArrayOf(1f, 1f, 1f),
        colorMatrix = FloatArray(0), shadingGains = FloatArray(0),
        shadingWidth = 0, shadingHeight = 0,
        frames = frames, exposuresUnit = FloatArray(0), localToneMapping = true,
    )

    private fun frameMeta(index: Int) = FrameMeta(
        file = SpoolStore.frameFileName(index), timestamp = index.toLong(),
        acquisitionIndex = index, requestIndex = index, exposureNs = 1L, iso = 100,
        dynamicBlack = floatArrayOf(64f, 64f, 64f, 64f), dynamicWhite = 1023,
        noiseProfile = FloatArray(8) { Float.NaN }, wbGains = floatArrayOf(1.6f, 1f, 1f, 1.6f),
    )

    @Test fun packedFrameRoundTrips() {
        val root = tempRoot()
        try {
            val store = SpoolStore(root)
            val dir = store.createJobDir("job_a")
            val source = shortsBuffer(intArrayOf(10, 20, 30, 40, 50, 60, 70, 80))
            store.writeFrame(dir, 0, source, rowStride = 8, pixelStride = 2, width = 4, height = 2)
            val file = File(dir, "frame0.raw")
            assertEquals(16L, file.length())
            val manifest = manifestFor(4, 2, listOf(frameMeta(0)))
            val into = ByteBuffer.allocateDirect(16)
            store.readFrameInto(dir, manifest.frames[0], manifest, into)
            assertEquals(listOf(10, 20, 30, 40, 50, 60, 70, 80), readShorts(into))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun rowPaddingIsStripped() {
        val root = tempRoot()
        try {
            val store = SpoolStore(root)
            val dir = store.createJobDir("job_b")
            // width 4, height 2, rowStride 20 bytes (10 shorts per row, 6 padding).
            val plane = shortsBuffer(
                intArrayOf(
                    1, 2, 3, 4, 99, 99, 99, 99, 99, 99,
                    5, 6, 7, 8, 99, 99, 99, 99, 99, 99,
                ),
            )
            store.writeFrame(dir, 0, plane, rowStride = 20, pixelStride = 2, width = 4, height = 2)
            val manifest = manifestFor(4, 2, listOf(frameMeta(0)))
            val into = ByteBuffer.allocateDirect(16)
            store.readFrameInto(dir, manifest.frames[0], manifest, into)
            assertEquals(listOf(1, 2, 3, 4, 5, 6, 7, 8), readShorts(into))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun pixelStrideFourIsPacked() {
        val root = tempRoot()
        try {
            val store = SpoolStore(root)
            val dir = store.createJobDir("job_c")
            // width 2, height 2, pixelStride 4 (one junk short between pixels), rowStride 16.
            val plane = shortsBuffer(
                intArrayOf(
                    11, 77, 12, 77, 77, 77, 77, 77,
                    13, 77, 14, 77, 77, 77, 77, 77,
                ),
            )
            store.writeFrame(dir, 0, plane, rowStride = 16, pixelStride = 4, width = 2, height = 2)
            val manifest = manifestFor(2, 2, listOf(frameMeta(0)))
            val into = ByteBuffer.allocateDirect(8)
            store.readFrameInto(dir, manifest.frames[0], manifest, into)
            assertEquals(listOf(11, 12, 13, 14), readShorts(into))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun truncatedFrameFailsRead() {
        val root = tempRoot()
        try {
            val store = SpoolStore(root)
            val dir = store.createJobDir("job_d")
            store.writeFrame(dir, 0, shortsBuffer(IntArray(8) { it }), 8, 2, 4, 2)
            File(dir, "frame0.raw").writeBytes(byteArrayOf(1, 2, 3)) // simulate kill mid-write
            val manifest = manifestFor(4, 2, listOf(frameMeta(0)))
            assertThrows(IllegalArgumentException::class.java) {
                store.readFrameInto(dir, manifest.frames[0], manifest, ByteBuffer.allocateDirect(16))
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun manifestCommitMakesJobVisibleToScan() {
        val root = tempRoot()
        try {
            val store = SpoolStore(root)
            val dir = store.createJobDir("job_e")
            assertTrue(store.scan().single() is SpoolStore.ScanEntry.Uncommitted)
            store.writeManifest(dir, manifestFor(4, 2, listOf(frameMeta(0))))
            val entry = store.scan().single()
            assertTrue(entry is SpoolStore.ScanEntry.Valid)
            assertEquals("job_t", (entry as SpoolStore.ScanEntry.Valid).manifest.jobId)
            // No temp file left behind after the atomic rename.
            assertTrue(File(dir, "manifest.json").isFile)
            assertEquals(false, File(dir, "manifest.json.tmp").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun corruptManifestScansAsCorrupt() {
        val root = tempRoot()
        try {
            val store = SpoolStore(root)
            val dir = store.createJobDir("job_f")
            File(dir, "manifest.json").writeText("{broken")
            assertTrue(store.scan().single() is SpoolStore.ScanEntry.Corrupt)
        } finally {
            root.deleteRecursively()
        }
    }
}

class BeforeCacheTest {

    @Test fun pruneEvictsOldestUntilUnderCap() {
        val dir = Files.createTempDirectory("m55-before").toFile()
        try {
            val payload = ByteArray(64) { 1 }
            BeforeCache.write(dir, "a_first", capBytes = 150) { it.write(payload) }
            BeforeCache.write(dir, "b_second", capBytes = 150) { it.write(payload) }
            BeforeCache.write(dir, "c_third", capBytes = 150) { it.write(payload) }
            // 3 * 64 = 192 > 150 -> oldest evicted, 128 bytes remain.
            assertEquals(null, BeforeCache.find(dir, "a_first"))
            assertEquals(true, BeforeCache.find(dir, "b_second") != null)
            assertEquals(true, BeforeCache.find(dir, "c_third") != null)
            val total = dir.listFiles()!!.sumOf { it.length() }
            assertTrue(total <= 150)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun writeIsAtomicViaTempRename() {
        val dir = Files.createTempDirectory("m55-before").toFile()
        try {
            BeforeCache.write(dir, "shot") { it.write(byteArrayOf(1, 2, 3)) }
            assertEquals(true, BeforeCache.find(dir, "shot") != null)
            assertEquals(false, File(dir, "shot.jpg.tmp").exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
