package com.m55.camera.engine

import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream

/**
 * Private "before" previews for the Quick Review before/after slider
 * (pass 7 §3F). One JPEG per saved media base name, ≤2048 px on the long
 * side (enforced by the writers), total cache capped at 100 MB with LRU
 * eviction by modification time. Pure `java.io` so the cap is host-tested.
 */
object BeforeCache {
    const val CAP_BYTES: Long = 100L * 1024 * 1024

    fun dir(filesDir: File): File = File(filesDir, "before")

    fun fileFor(dir: File, baseName: String): File = File(dir, "$baseName.jpg")

    fun find(dir: File, baseName: String): File? =
        fileFor(dir, baseName).takeIf { it.isFile && it.length() > 0 }

    /** Write via temp file + rename so a kill never leaves a torn preview. */
    fun write(dir: File, baseName: String, capBytes: Long = CAP_BYTES, body: (OutputStream) -> Unit): File {
        dir.mkdirs()
        val target = fileFor(dir, baseName)
        val tmp = File(dir, "$baseName.jpg.tmp")
        try {
            FileOutputStream(tmp).use { out ->
                body(out)
                out.flush()
                runCatching { out.channel.force(true) }
            }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
            }
        } finally {
            // A failed writer must not leave a partial temp file counting against the cap.
            // After a successful rename this is a no-op.
            tmp.delete()
        }
        prune(dir, capBytes)
        return target
    }

    /** Delete oldest files until the directory is within [capBytes]. */
    fun prune(dir: File, capBytes: Long = CAP_BYTES): Int {
        if (!dir.isDirectory) return 0
        val files = dir.listFiles()?.filter { it.isFile } ?: return 0
        var total = files.sumOf { it.length() }
        if (total <= capBytes) return 0
        var deleted = 0
        for (file in files.sortedBy { it.lastModified() }) {
            if (total <= capBytes) break
            val len = file.length()
            if (file.delete()) {
                total -= len
                deleted++
            }
        }
        return deleted
    }
}
