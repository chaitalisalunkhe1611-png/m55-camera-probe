package com.m55.camera.engine

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * On-disk spool for durable Night/AEB jobs (pass 7 §3A), rooted at
 * `noBackupFilesDir/pending/<jobId>/`. Frames are RAW planes copied
 * respecting rowStride/pixelStride; a job exists only after the manifest
 * temp file is fsynced and atomically renamed to `manifest.json`.
 * `java.io` only (plus `java.nio.file.Files` for the atomic rename), so the
 * transition/recovery logic is host-unit-tested with temp directories.
 */
class SpoolStore(private val root: File) {
    val pendingRoot: File get() = File(root, "pending")

    fun createJobDir(jobId: String): File {
        val dir = File(pendingRoot, jobId)
        if (!dir.mkdirs() && !dir.isDirectory) throw IOException("Cannot create job dir $dir")
        return dir
    }

    fun newJobId(nowMs: Long): String = "job_$nowMs-${UUID.randomUUID().toString().take(8)}"

    /**
     * Copy one RAW plane to `frame<acquisitionIndex>.raw`, fsynced.
     * [buffer] is the already-sliced plane buffer (position = plane start).
     */
    fun writeFrame(
        dir: File,
        acquisitionIndex: Int,
        buffer: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        width: Int,
        height: Int,
    ): File {
        require(width > 0 && height > 0 && pixelStride >= 2 && rowStride >= (width - 1) * pixelStride + 2) {
            "Bad RAW plane geometry"
        }
        val src = buffer.duplicate().order(ByteOrder.nativeOrder())
        val needed = (height - 1).toLong() * rowStride + (width - 1).toLong() * pixelStride + 2
        require(src.remaining().toLong() >= needed) { "Truncated RAW plane" }
        val file = File(dir, frameFileName(acquisitionIndex))
        FileOutputStream(file).use { out ->
            val channel = out.channel
            if (pixelStride == 2 && rowStride == width * 2) {
                src.limit(width * height * 2)
                while (src.hasRemaining()) channel.write(src)
            } else if (pixelStride == 2) {
                for (row in 0 until height) {
                    // Limit first: position must never exceed the current limit.
                    src.limit(row * rowStride + width * 2)
                    src.position(row * rowStride)
                    while (src.hasRemaining()) channel.write(src)
                }
            } else {
                val chunk = ByteBuffer.allocate(8192).order(ByteOrder.nativeOrder())
                val shorts = chunk.asShortBuffer()
                shorts.clear()
                for (row in 0 until height) {
                    for (x in 0 until width) {
                        shorts.put(src.getShort(row * rowStride + x * pixelStride))
                        if (!shorts.hasRemaining()) {
                            chunk.position(0)
                            chunk.limit(shorts.capacity() * 2)
                            while (chunk.hasRemaining()) channel.write(chunk)
                            shorts.clear()
                        }
                    }
                }
                chunk.position(0)
                chunk.limit(shorts.position() * 2)
                while (chunk.hasRemaining()) channel.write(chunk)
            }
            channel.force(true)
        }
        return file
    }

    /** Atomically replace manifest.json: write tmp, fsync, rename, fsync dir. */
    fun writeManifest(dir: File, manifest: QueueManifest) {
        val tmp = File(dir, "manifest.json.tmp")
        FileOutputStream(tmp).use { out ->
            out.write(QueueManifestCodec.encode(manifest).toByteArray(Charsets.UTF_8))
            out.flush()
            runCatching { out.channel.force(true) }
        }
        val target = File(dir, "manifest.json")
        try {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: Exception) {
            if (!tmp.renameTo(target)) throw IOException("Cannot commit manifest in $dir", e)
        }
        // Best-effort directory fsync so the rename itself is durable.
        runCatching { FileOutputStream(dir).use { it.channel.force(true) } }
    }

    fun readManifest(dir: File): QueueManifest {
        val file = File(dir, "manifest.json")
        require(file.isFile) { "Manifest missing in ${dir.name}" }
        return QueueManifestCodec.decode(file.readText(Charsets.UTF_8))
    }

    /**
     * Positioned reads (pread) of one spooled frame into a caller-owned
     * reusable buffer. Validates the exact byte count first — a truncated
     * frame fails the attempt instead of publishing a short buffer.
     */
    fun readFrameInto(dir: File, frame: FrameMeta, manifest: QueueManifest, into: ByteBuffer) {
        val expected = manifest.frameBytes()
        val file = File(dir, frame.file)
        require(file.isFile && file.length() == expected) {
            "Truncated or missing spooled frame ${frame.file} (expected $expected bytes)"
        }
        into.clear()
        require(into.remaining().toLong() >= expected) { "Reusable buffer too small" }
        val limit = expected.toInt()
        into.limit(limit)
        FileChannel.open(file.toPath()).use { channel ->
            var pos = 0L
            while (pos < limit) {
                val read = channel.read(into, pos)
                if (read < 0) break
                pos += read
            }
            require(pos == limit.toLong()) { "Short read on ${frame.file}" }
        }
        into.flip()
    }

    fun deleteJob(dir: File) {
        dir.deleteRecursively()
    }

    sealed interface ScanEntry {
        val dir: File
        data class Valid(override val dir: File, val manifest: QueueManifest) : ScanEntry
        data class Corrupt(override val dir: File, val reason: String) : ScanEntry
        data class Uncommitted(override val dir: File) : ScanEntry
    }

    fun scan(): List<ScanEntry> {
        val dirs = pendingRoot.listFiles()?.filter { it.isDirectory } ?: return emptyList()
        return dirs.sortedBy { it.name }.map { dir ->
            val manifestFile = File(dir, "manifest.json")
            if (!manifestFile.isFile) {
                ScanEntry.Uncommitted(dir)
            } else {
                runCatching { readManifest(dir) }.fold(
                    onSuccess = { manifest ->
                        if (manifest.state == JobState.SPOOLING) ScanEntry.Uncommitted(dir)
                        else ScanEntry.Valid(dir, manifest)
                    },
                    onFailure = { ScanEntry.Corrupt(dir, it.message ?: "bad manifest") },
                )
            }
        }
    }

    companion object {
        fun frameFileName(acquisitionIndex: Int): String = "frame$acquisitionIndex.raw"
    }
}

/** Live spool session bound to a StillCapture; aborts clean up uncommitted dirs. */
class SpoolSession(
    val store: SpoolStore,
    val jobId: String,
    val dir: File,
) {
    @Volatile var committed: Boolean = false
    private var nextIndex = 0

    @Synchronized
    fun nextAcquisitionIndex(): Int = nextIndex++

    fun abort() {
        if (!committed) runCatching { store.deleteJob(dir) }
    }
}

sealed interface RecoveryAction {
    data class DeleteUncommitted(val dir: File) : RecoveryAction
    data class KeepCorrupt(val dir: File, val reason: String) : RecoveryAction
    data class Resume(val dir: File, val manifest: QueueManifest) : RecoveryAction
    data class DeleteUnfinishedUri(val dir: File, val manifest: QueueManifest, val output: OutputMeta) : RecoveryAction
    data class MarkFailed(val dir: File, val manifest: QueueManifest, val reason: String) : RecoveryAction
    data class MarkOutputSkipped(val dir: File, val manifest: QueueManifest, val output: OutputMeta, val reason: String) : RecoveryAction
}

/**
 * Pure recovery planning from a store scan (the manager executes the plan
 * against MediaStore): uncommitted dirs are deleted; corrupt manifests are
 * kept for the user; PROCESSING jobs interrupted by a kill have unfinished
 * output URIs deleted and are redone (or marked FAILED once the retry cap
 * is spent); COMMITTED jobs resume.
 */
object RecoveryPlanner {
    fun plan(entries: List<SpoolStore.ScanEntry>): List<RecoveryAction> {
        val actions = ArrayList<RecoveryAction>()
        for (entry in entries) {
            when (entry) {
                is SpoolStore.ScanEntry.Uncommitted -> actions.add(RecoveryAction.DeleteUncommitted(entry.dir))
                is SpoolStore.ScanEntry.Corrupt -> actions.add(RecoveryAction.KeepCorrupt(entry.dir, entry.reason))
                is SpoolStore.ScanEntry.Valid -> {
                    val m = entry.manifest
                    when (m.state) {
                        JobState.PUBLISHED -> actions.add(RecoveryAction.DeleteUncommitted(entry.dir))
                        JobState.FAILED -> {
                            for (output in m.outputs) {
                                if (!output.complete && output.uri != null) {
                                    actions.add(RecoveryAction.DeleteUnfinishedUri(entry.dir, m, output))
                                }
                            }
                            actions.add(RecoveryAction.MarkFailed(entry.dir, m, m.lastError ?: "failed"))
                        }
                        JobState.PROCESSING, JobState.COMMITTED -> {
                            for (output in m.outputs) {
                                if (output.complete) continue
                                // A skipped output must not retain a pending
                                // row either; clean the URI before honoring
                                // the existing skip marker.
                                if (output.uri != null) {
                                    actions.add(RecoveryAction.DeleteUnfinishedUri(entry.dir, m, output))
                                }
                                if (output.skipped != null) continue
                                // AEB phase-1 DNGs need live CaptureResults; after a kill they
                                // cannot be rewritten, so they are honestly skipped and only
                                // the HDR companion is redone (design doc §4).
                                if (m.kind == QueueKind.AEB && !m.dngPhaseDone && !output.name.endsWith("_HDR.jpg")) {
                                    actions.add(RecoveryAction.MarkOutputSkipped(
                                        entry.dir, m, output, "results lost (killed during capture)"))
                                }
                            }
                            if (m.attempts >= QueuePolicy.MAX_ATTEMPTS) {
                                actions.add(RecoveryAction.MarkFailed(entry.dir, m, "Interrupted ${m.attempts} times"))
                            } else {
                                actions.add(RecoveryAction.Resume(entry.dir, m))
                            }
                        }
                        else -> actions.add(RecoveryAction.DeleteUncommitted(entry.dir)) // SPOOLING never persists
                    }
                }
            }
        }
        return actions
    }
}
