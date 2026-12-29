package com.m55.camera.engine

import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * Pass-8 private spool stores (docs/research-pass-8.md §5B/§5D). Same
 * commit discipline as the pass-7 [SpoolStore]: payload files are fsynced,
 * the manifest lands via tmp-file + fsync + atomic rename + dir fsync, and
 * a directory without a committed manifest is uncommitted garbage that
 * recovery deletes.
 */
class FlagshipStores(private val baseDir: File) {
    val bracketsRoot: File get() = File(baseDir, "brackets").apply { mkdirs() }
    val sharpestRoot: File get() = File(baseDir, "sharpest").apply { mkdirs() }

    fun newJobId(nowMs: Long): String = "job_$nowMs-${UUID.randomUUID().toString().take(8)}"

    fun newBracketDir(jobId: String): File =
        File(bracketsRoot, jobId).apply { check(mkdirs() || isDirectory) { "Cannot create bracket dir" } }

    fun newSharpestDir(jobId: String): File =
        File(sharpestRoot, jobId).apply { check(mkdirs() || isDirectory) { "Cannot create sharpest dir" } }

    fun writeBytes(file: File, bytes: ByteBuffer) {
        val chunk = bytes.duplicate()
        FileOutputStream(file).use { out ->
            val channel: FileChannel = out.channel
            while (chunk.hasRemaining()) channel.write(chunk)
            channel.force(true)
        }
    }

    fun writeBytes(file: File, bytes: ByteArray) {
        FileOutputStream(file).use { out ->
            out.write(bytes)
            out.flush()
            out.channel.force(true)
        }
    }

    /** Atomic manifest commit: tmp -> fsync -> rename -> dir fsync. */
    fun commitManifest(dir: File, manifestName: String, lines: List<String>) {
        val tmp = File(dir, "$manifestName.tmp")
        FileOutputStream(tmp).use { out ->
            out.write(lines.joinToString("\n").toByteArray(Charsets.UTF_8))
            out.flush()
            runCatching { out.channel.force(true) }
        }
        val target = File(dir, manifestName)
        try {
            java.nio.file.Files.move(
                tmp.toPath(), target.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (e: Exception) {
            if (!tmp.renameTo(target)) throw java.io.IOException("Cannot commit $manifestName in $dir", e)
        }
        runCatching { FileOutputStream(dir).use { it.channel.force(true) } }
    }

    fun readManifest(dir: File, manifestName: String): Map<String, String>? {
        val file = File(dir, manifestName)
        if (!file.isFile) return null
        val out = mutableMapOf<String, String>()
        file.readLines(Charsets.UTF_8).forEach { line ->
            val cut = line.indexOf('=')
            if (cut > 0) out[line.substring(0, cut)] = line.substring(cut + 1)
        }
        return out
    }

    fun committedDirs(root: File, manifestName: String): List<File> =
        (root.listFiles()?.filter { it.isDirectory } ?: emptyList())
            .filter { File(it, manifestName).isFile }
            .sortedBy { it.name }

    fun deleteJob(dir: File) {
        dir.deleteRecursively()
    }

    // ------------------------------------------------------------- brackets

    data class BracketJob(
        val dir: File,
        val jobId: String,
        val createdMs: Long,
        val distances: List<Float>,
        val frames: List<String>,
    )

    fun bracketManifest(jobId: String, createdMs: Long, distances: List<Float>, frames: List<String>): List<String> =
        listOf(
            "kind=bracket",
            "jobId=$jobId",
            "createdMs=$createdMs",
            "distances=${distances.joinToString(",")}",
            "frames=${frames.joinToString(",")}",
        )

    fun readBracket(dir: File): BracketJob? {
        val m = readManifest(dir, "bracket.txt") ?: return null
        val created = m["createdMs"]?.toLongOrNull() ?: return null
        val distances = m["distances"].orEmpty().split(",").mapNotNull { it.toFloatOrNull() }
        val frames = m["frames"].orEmpty().split(",").filter { it.isNotBlank() }
        return BracketJob(dir, m["jobId"] ?: dir.name, created, distances, frames)
            .takeIf { it.frames.isNotEmpty() && it.frames.all { f -> File(dir, f).isFile } }
    }

    fun listBrackets(): List<BracketJob> =
        committedDirs(bracketsRoot, "bracket.txt").mapNotNull { readBracket(it) }

    /** Uncommitted bracket dirs (crash mid-capture) are deleted on start. */
    fun sweepUncommittedBrackets() {
        val committed = committedDirs(bracketsRoot, "bracket.txt").map { it.name }.toSet()
        bracketsRoot.listFiles()?.filter { it.isDirectory && it.name !in committed }
            ?.forEach { runCatching { deleteJob(it) } }
    }

    // ------------------------------------------------------------- sharpest

    data class SharpestJob(
        val dir: File,
        val jobId: String,
        val createdMs: Long,
        val frames: List<String>,
        val bestName: String?,
        val bytes: Long,
    )

    fun sharpestManifest(
        jobId: String,
        createdMs: Long,
        frames: List<String>,
        bestName: String?,
        scores: Map<String, Float>,
    ): List<String> = listOf(
        "kind=sharpest",
        "jobId=$jobId",
        "createdMs=$createdMs",
        "frames=${frames.joinToString(",")}",
        "best=${bestName ?: ""}",
        "scores=${scores.entries.joinToString(",") { "${it.key}=${it.value}" }}",
    )

    fun readSharpest(dir: File): SharpestJob? {
        val m = readManifest(dir, "sharpest.txt") ?: return null
        val created = m["createdMs"]?.toLongOrNull() ?: return null
        val frames = m["frames"].orEmpty().split(",").filter { it.isNotBlank() && File(dir, it).isFile }
        if (frames.isEmpty()) return null
        val bytes = frames.sumOf { File(dir, it).length() }
        return SharpestJob(
            dir, m["jobId"] ?: dir.name, created, frames,
            m["best"]?.takeIf { it.isNotBlank() }, bytes,
        )
    }

    fun listSharpest(): List<SharpestJob> =
        committedDirs(sharpestRoot, "sharpest.txt").mapNotNull { readSharpest(it) }

    fun sharpestSummaries(): List<SharpestSummary> =
        listSharpest().map { SharpestSummary(it.jobId, it.createdMs, it.bytes) }

    /** 7-day expiry + 500 MB cap (see [SharpestPolicy]). Returns evictions. */
    fun pruneSharpest(nowMs: Long): List<String> {
        val jobs = listSharpest()
        val byId = jobs.associateBy { it.jobId }
        val evict = SharpestPolicy.jobsToEvict(
            jobs.map { SharpestSummary(it.jobId, it.createdMs, it.bytes) }, nowMs,
        )
        evict.forEach { id -> byId[id]?.let { runCatching { deleteJob(it.dir) } } }
        return evict
    }

    fun sweepUncommittedSharpest() {
        val committed = committedDirs(sharpestRoot, "sharpest.txt").map { it.name }.toSet()
        sharpestRoot.listFiles()?.filter { it.isDirectory && it.name !in committed }
            ?.forEach { runCatching { deleteJob(it) } }
    }
}
