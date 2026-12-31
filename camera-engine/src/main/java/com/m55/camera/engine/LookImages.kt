package com.m55.camera.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import com.m55.camera.night.LookProcessor
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.ByteBuffer

/**
 * Custom `.cube` storage + look resolution (pass 7 §3D). Custom LUTs are
 * copied into private storage at import time; resolution returns null for
 * the Original look so callers skip all pixel work (bit-exact passthrough).
 */
object LookResolver {
    fun customDir(filesDir: File): File = File(filesDir, "custom_looks")

    fun sanitize(name: String): String {
        val base = name.substringAfterLast('/').substringAfterLast('\\')
        val cleaned = base.replace(Regex("[^A-Za-z0-9._-]"), "_").trim('.', '_')
        return cleaned.ifEmpty { "custom.cube" }
    }

    fun customFile(filesDir: File, name: String): File = File(customDir(filesDir), sanitize(name))

    fun listCustom(filesDir: File): List<String> =
        customDir(filesDir).listFiles()?.filter { it.isFile }?.map { it.name }?.sorted().orEmpty()

    private data class CacheEntry(val stamp: Long, val lut: LutData)

    private val cache = mutableMapOf<String, CacheEntry>()

    /** Resolve the active look; null means Original (no LUT work, bytes untouched). */
    @Synchronized
    fun resolve(filesDir: File, look: ColorLook, customName: String?): LutData? {
        if (customName != null) {
            val file = customFile(filesDir, customName)
            if (!file.isFile) return null
            val stamp = file.lastModified() * 31 + file.length()
            cache[file.name]?.takeIf { it.stamp == stamp }?.let { return it.lut }
            val lut = runCatching { CubeLutParser.parse(file).remappedToUnitDomain() }
                .onFailure { Log.w(DeviceProfile.LOG_TAG, "Custom look ${file.name} unusable", it) }
                .getOrNull() ?: return null
            cache[file.name] = CacheEntry(stamp, lut)
            return lut
        }
        return if (look == ColorLook.ORIGINAL) null else LookLut.builtIn(look)
    }

    fun resolveForManifest(filesDir: File, lookId: String, customName: String?): LutData? {
        if (customName != null || lookId == "CUSTOM") return resolve(filesDir, ColorLook.ORIGINAL, customName)
        val look = runCatching { ColorLook.valueOf(lookId) }.getOrNull() ?: return null
        return resolve(filesDir, look, null)
    }

    fun label(look: ColorLook, customName: String?): String =
        if (customName != null) "CUSTOM:$customName" else look.name
}

/** filename → look id index for Quick Review badges (append-only, last wins). */
object LookIndex {
    private fun file(filesDir: File): File = File(filesDir, "look_index.tsv")

    @Synchronized
    fun record(filesDir: File, displayName: String, lookLabel: String) {
        runCatching {
            val f = file(filesDir)
            f.parentFile?.mkdirs()
            f.appendText("$displayName\t$lookLabel\t${System.currentTimeMillis()}\n")
            val lines = f.readLines()
            if (lines.size > 512) f.writeText(lines.takeLast(256).joinToString("\n", postfix = "\n"))
        }
    }

    @Synchronized
    fun lookup(filesDir: File, displayName: String): String? {
        val f = file(filesDir)
        if (!f.isFile) return null
        return runCatching {
            f.readLines().lastOrNull { it.startsWith("$displayName\t") }
                ?.split('\t')?.getOrNull(1)
        }.getOrNull()
    }
}

/**
 * HAL-JPEG look path (pass 7 §3D): decode → apply LUT → encode JPEG quality
 * 97 → copy photographic EXIF tags → bytes. Any failure throws and the
 * caller keeps the original HAL bytes. The caller owns `HeavyWorkGate`
 * (the gate is a non-reentrant semaphore: never nest acquisitions).
 */
object HalJpegLooker {

    fun applyLookJpeg(context: Context, jpeg: ByteArray, lut: LutData): ByteArray {
        val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(jpeg)) { decoder, _, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.isMutableRequired = true
            decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
        }
        try {
            val lutBuffer = lut.toDirectUInt16Buffer()
            check(LookProcessor.applyToBitmap(bitmap, lutBuffer, lut.size)) { "Native look failed" }
            val tmp = File(context.cacheDir, "look_${System.nanoTime()}.jpg")
            try {
                tmp.outputStream().use { out ->
                    check(bitmap.compress(Bitmap.CompressFormat.JPEG, 97, out)) { "JPEG encode failed" }
                }
                copyExif(jpeg, tmp)
                return tmp.readBytes()
            } finally {
                tmp.delete()
            }
        } finally {
            bitmap.recycle()
        }
    }

    /**
     * Pass-9 selfie mirror for HAL JPEGs (docs §4B): decode upright
     * (ImageDecoder honours EXIF), flip rows in place, re-encode q97 and
     * copy the photographic EXIF with orientation rewritten to NORMAL —
     * the same temp-file pattern as [applyLookJpeg]. The caller owns the
     * HeavyWorkGate decision (this helper does not take it).
     */
    fun mirrorJpeg(context: Context, jpeg: ByteArray): ByteArray {
        val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(jpeg)) { decoder, _, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.isMutableRequired = true
            decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
        }
        try {
            SelfieMirror.flipBitmapHorizontal(bitmap)
            val tmp = File(context.cacheDir, "mirror_${System.nanoTime()}.jpg")
            try {
                tmp.outputStream().use { out ->
                    check(bitmap.compress(Bitmap.CompressFormat.JPEG, 97, out)) { "Mirror encode failed" }
                }
                copyExif(jpeg, tmp)
                return tmp.readBytes()
            } finally {
                tmp.delete()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private val COPIED_TAGS = listOf(
        ExifInterface.TAG_DATETIME,
        ExifInterface.TAG_DATETIME_ORIGINAL,
        ExifInterface.TAG_DATETIME_DIGITIZED,
        ExifInterface.TAG_MAKE,
        ExifInterface.TAG_MODEL,
        ExifInterface.TAG_ISO_SPEED_RATINGS,
        ExifInterface.TAG_EXPOSURE_TIME,
        ExifInterface.TAG_F_NUMBER,
        ExifInterface.TAG_FOCAL_LENGTH,
        ExifInterface.TAG_FLASH,
        ExifInterface.TAG_WHITE_BALANCE,
        ExifInterface.TAG_GPS_LATITUDE,
        ExifInterface.TAG_GPS_LATITUDE_REF,
        ExifInterface.TAG_GPS_LONGITUDE,
        ExifInterface.TAG_GPS_LONGITUDE_REF,
    )

    private fun copyExif(sourceJpeg: ByteArray, destFile: File) {
        val source = ExifInterface(ByteArrayInputStream(sourceJpeg))
        val dest = ExifInterface(destFile)
        for (tag in COPIED_TAGS) {
            source.getAttribute(tag)?.let { dest.setAttribute(tag, it) }
        }
        // Pixels were decoded upright (ImageDecoder honours EXIF rotation),
        // so the re-encoded file is stored unrotated.
        dest.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
        dest.saveAttributes()
    }

    /** Apply to an already-decoded bitmap in place (Portrait path). */
    fun applyLookToBitmap(bitmap: Bitmap, lut: LutData) {
        val lutBuffer = lut.toDirectUInt16Buffer()
        check(LookProcessor.applyToBitmap(bitmap, lutBuffer, lut.size)) { "Native look failed" }
    }

    /** Apply to a direct RGBA buffer in place (Night/AEB render path). */
    fun applyLookToRgba(buffer: ByteBuffer, width: Int, height: Int, lut: LutData) {
        val lutBuffer = lut.toDirectUInt16Buffer()
        check(LookProcessor.applyToRgba(buffer, width, height, width * 4, lutBuffer, lut.size)) {
            "Native look failed"
        }
    }
}
