package com.m55.camera.engine

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import android.hardware.camera2.params.LensShadingMap
import com.m55.camera.night.AebFusion
import com.m55.camera.night.RawCorrections
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal const val PHOTO_DIR = "Pictures/M55Camera/"
internal const val MOVIE_DIR = "Movies/M55Camera/"
internal fun mediaName(id: String, tag: String): String {
    val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
    return "M55_ID${id}_${tag}_$stamp"
}

/** Stage the whole shot before publishing. A failed write/update rolls back even a partially published bracket. */
internal class PendingMedia(context: Context) : AutoCloseable {
    private val resolver = context.contentResolver
    private val staged = mutableListOf<SavedMediaInfo>()

    fun create(name: String, type: String): SavedMediaInfo {
        val movie = type == "video/mp4"
        val collection = if (movie) MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val values = ContentValues().apply {
            put(MediaColumns.DISPLAY_NAME, name)
            put(MediaColumns.MIME_TYPE, type)
            put(MediaColumns.RELATIVE_PATH, if (movie) MOVIE_DIR else PHOTO_DIR)
            put(MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values) ?: throw IOException("Cannot create $name")
        return SavedMediaInfo(uri, name, type, System.currentTimeMillis()).also { staged.add(it) }
    }

    fun write(name: String, type: String, body: (OutputStream) -> Unit): SavedMediaInfo {
        val item = create(name, type)
        val stream = resolver.openOutputStream(item.uri) ?: throw IOException("Cannot write $name")
        stream.use { body(it); it.flush() }
        return item
    }

    fun publish() {
        val done = ContentValues().apply { put(MediaColumns.IS_PENDING, 0) }
        for (item in staged) {
            if (resolver.update(item.uri, done, null, null) != 1) throw IOException("Cannot publish ${item.displayName}")
        }
        staged.clear()
    }

    override fun close() {
        for (item in staged) {
            runCatching { check(resolver.delete(item.uri, null, null) > 0) }
                .onFailure { Log.e(DeviceProfile.LOG_TAG, "MediaStore rollback failed for ${item.displayName}", it) }
        }
        staged.clear()
    }
}

internal data class SavedShot(val media: SavedMediaInfo, val message: String)

internal object MediaStoreSaver {
    fun save(context: Context, shot: StillCapture, frames: List<StillFrame>): SavedShot {
        require(frames.size == shot.count)
        val base = mediaName(shot.caps.cameraId, shot.mode.label)
        return PendingMedia(context).use { batch ->
            val saved = when (shot.mode) {
                CaptureMode.PHOTO -> {
                    val frame = frames.single()
                    val raw = frame.raw as? RawFrame.Packed
                    val corrected = raw != null && shot.hotPixels &&
                        (frame.result[CaptureResult.SENSOR_EXPOSURE_TIME] ?: 0L) >= 1_000_000_000L
                    if (corrected) {
                        val size = checkNotNull(shot.caps.rawSize)
                        RawCorrections.hotPixels(checkNotNull(raw).bytes, size.width, size.height)
                    }
                    if (raw != null) batch.dng(if (corrected) "${base}_HOTPIX" else base, shot, frame.result, raw.bytes)
                    val jpeg = batch.original(base, mirrorJpegBytes(context, shot.mirrorFront, lookJpegBytes(context, shot, checkNotNull(frame.jpeg))))
                    SavedShot(jpeg, if (corrected) "Saved corrected DNG + original JPG" else if (raw == null) "Saved JPG" else "Saved RAW + JPG")
                }
                CaptureMode.AEB -> {
                    val tags = listOf("M2EV", "0EV", "P2EV")
                    frames.forEachIndexed { i, frame ->
                        batch.dng("${base}_${tags[i]}", shot, frame.result, (frame.raw as RawFrame.Packed).bytes)
                    }
                    val jpeg = batch.original("${base}_0EV", mirrorJpegBytes(context, shot.mirrorFront, lookJpegBytes(context, shot, checkNotNull(frames[1].jpeg))))
                    val fused = if (shot.aebFusion) batch.aebFusion(base, shot, frames) else null
                    SavedShot(jpeg, when {
                        fused != null -> "Saved AEB · 3 DNG + JPG + HDR"
                        shot.aebFusion -> "Saved AEB · 3 DNG + JPG (fusion unavailable)"
                        else -> "Saved AEB · 3 DNG + JPG"
                    })
                }
                CaptureMode.NIGHT -> batch.night(base, shot, frames)
                CaptureMode.PORTRAIT -> batch.portrait(base, shot, checkNotNull(frames.single().jpeg), context)
                else -> error("Unexpected still mode")
            }
            batch.publish()
            LookIndex.record(context.filesDir, saved.media.displayName,
                LookResolver.label(shot.colorLook, shot.customLookName))
            saved
        }
    }

    private fun PendingMedia.dng(base: String, shot: StillCapture, result: TotalCaptureResult, data: ByteBuffer) {
        val size = checkNotNull(shot.caps.rawSize)
        require(data.isDirect && data.remaining() == size.width * size.height * 2)
        write("$base.dng", "image/x-adobe-dng") { out ->
            DngCreator(shot.characteristics, result).use { creator ->
                creator.setOrientation(degreesToExifOrientation(shot.orientation))
                creator.writeByteBuffer(out, size, data.slice(), 0L)
            }
        }
    }

    private fun PendingMedia.original(base: String, data: ByteBuffer) = write("$base.jpg", "image/jpeg") { out ->
        val channel = if (out is FileOutputStream) out.channel else Channels.newChannel(out)
        val source = data.duplicate()
        while (source.hasRemaining()) {
            if (channel.write(source) <= 0) throw IOException("Short JPEG write")
        }
    }

    private fun PendingMedia.jpeg(base: String, bitmap: Bitmap) = write("$base.jpg", "image/jpeg") { out ->
        if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out)) throw IOException("JPEG encoding failed")
    }

    private fun PendingMedia.night(base: String, shot: StillCapture, frames: List<StillFrame>): SavedShot {
        // Native slots are in acquisition order, which need not equal request order.
        val ordered = frames.sortedBy { (it.raw as RawFrame.Night).slot }
        val results = ordered.map { it.result }
        // Pass-9: compute the shading gains once (was three map reads).
        val shading = shadingGains(results.first()[CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP])
        val merge = checkNotNull(shot.night?.mergeAndFinish(
            rGain = renderWb(results.first())[0],
            gGain = renderWb(results.first())[1],
            bGain = renderWb(results.first())[3],
            useLocalToneMapping = shot.ltm,
            noiseProfiles = CaptureMetadata.noiseProfiles(results.map { noiseProfileDoubles(it) }),
            frameCalibration = CaptureMetadata.frameCalibration(
                results.map { it[CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL] },
                results.map { it[CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL] },
                IntArray(4) { shot.caps.blackLevel },
                shot.caps.whiteLevel,
            ),
            colorMatrix = renderColorMatrix(results.first(), shot.caps),
            shadingGains = shading.first,
            shadingWidth = shading.second.first,
            shadingHeight = shading.second.second,
        )) { "Night merge failed" }
        dng(base, shot, ordered[merge.referenceFrameIndex].result, merge.mergedRawBuffer)
        // Pass-9 selfie mirror in stored space (DNG above is untouched).
        if (shot.mirrorFront) {
            SelfieMirror.flipBuffer(
                merge.previewRgbaBuffer, merge.previewSize.width, merge.previewSize.height,
                SelfieMirror.storedFlipIsVertical(shot.orientation),
            )
        }
        val bitmap = Bitmap.createBitmap(merge.previewSize.width, merge.previewSize.height, Bitmap.Config.ARGB_8888)
        try {
            bitmap.copyPixelsFromBuffer(merge.previewRgbaBuffer)
            val upright = if (shot.orientation == 0) bitmap else Bitmap.createBitmap(
                bitmap, 0, 0, bitmap.width, bitmap.height, Matrix().apply { postRotate(shot.orientation.toFloat()) }, true,
            )
            try {
                return SavedShot(jpeg(base, upright), "Saved Night ${shot.count}F · DNG + JPG")
            } finally {
                if (upright !== bitmap) upright.recycle()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun PendingMedia.portrait(
        base: String, shot: StillCapture, source: ByteBuffer, context: Context,
    ): SavedShot {
        val filesDir = context.filesDir
        val settings = shot.portrait
        val result = runCatching { PortraitCapture.renderWithBefore(source, settings.aperture) }
            .onFailure { Log.w(DeviceProfile.LOG_TAG, "Portrait processing failed", it) }
        val pair = result.getOrNull()
        val bitmap = pair?.first
        val before = pair?.second
        if (bitmap == null) {
            before?.recycle()
            val reason = if (result.isSuccess) "No clear person" else "Portrait unavailable"
            return SavedShot(original("${base}_CLEAN", mirrorJpegBytes(context, shot.mirrorFront, source)), "$reason · saved original")
        }
        try {
            // Pass-9 selfie mirror: the render bitmap is display-upright, flip by rows.
            if (shot.mirrorFront && bitmap.isMutable) {
                SelfieMirror.flipBitmapHorizontal(bitmap)
                before?.takeIf { it.isMutable }?.let { SelfieMirror.flipBitmapHorizontal(it) }
            }
            if (before != null) {
                runCatching {
                    BeforeCache.write(BeforeCache.dir(filesDir), base) { out ->
                        check(before.compress(Bitmap.CompressFormat.JPEG, 90, out)) { "before encode failed" }
                    }
                }.onFailure { Log.w(DeviceProfile.LOG_TAG, "Portrait before-preview failed", it) }
            }
            val lut = LookResolver.resolve(filesDir, shot.colorLook, shot.customLookName)
            if (lut != null) {
                runCatching { HeavyWorkGate.withGate { HalJpegLooker.applyLookToBitmap(bitmap, lut) } }
                    .onFailure { Log.w(DeviceProfile.LOG_TAG, "Portrait look failed; saving unlooked render", it) }
            }
            if (settings.saveOriginal) original("${base}_CLEAN", mirrorJpegBytes(context, shot.mirrorFront, source))
            return SavedShot(jpeg(base, bitmap), if (settings.saveOriginal) "Saved portrait + original" else "Saved portrait")
        } finally {
            bitmap.recycle()
            before?.recycle()
        }
    }

    /**
     * Pass-7 HAL-JPEG look: decode -> LUT -> encode q97 -> EXIF copy. The
     * Original look returns [jpeg] untouched (bit-exact); any failure keeps
     * the original HAL bytes. Caller must NOT hold [HeavyWorkGate] (the
     * semaphore is not reentrant) — this helper takes it itself.
     */
    /**
     * Pass-9 selfie mirror for HAL JPEG-final bytes (docs §4B): decode ->
     * flip -> encode q97 -> EXIF orientation NORMAL. Identity when
     * [mirror] is false or on any failure (keeps the original bytes).
     * Takes HeavyWorkGate itself; callers must not hold it.
     */
    internal fun mirrorJpegBytes(context: Context, mirror: Boolean, jpeg: ByteBuffer): ByteBuffer {
        if (!mirror) return jpeg
        val bytes = ByteArray(jpeg.remaining()).also { jpeg.duplicate().get(it) }
        val mirrored = runCatching { HeavyWorkGate.withGate { HalJpegLooker.mirrorJpeg(context, bytes) } }
            .onFailure { Log.w(DeviceProfile.LOG_TAG, "Selfie mirror failed; keeping original bytes", it) }
            .getOrDefault(bytes)
        return if (mirrored === bytes) jpeg else ByteBuffer.wrap(mirrored)
    }

    internal fun lookJpegBytes(context: Context, shot: StillCapture, jpeg: ByteBuffer): ByteBuffer {
        val lut = LookResolver.resolve(context.filesDir, shot.colorLook, shot.customLookName) ?: return jpeg
        val bytes = ByteArray(jpeg.remaining()).also { jpeg.duplicate().get(it) }
        val looked = runCatching { HeavyWorkGate.withGate { HalJpegLooker.applyLookJpeg(context, bytes, lut) } }
            .onFailure { Log.w(DeviceProfile.LOG_TAG, "HAL JPEG look failed; keeping original bytes", it) }
            .getOrDefault(bytes)
        return if (looked === bytes) jpeg else ByteBuffer.wrap(looked)
    }

    /** SENSOR_NOISE_PROFILE is 4 android.util.Pair (S, O) entries; flatten for the native packer. */
    internal fun noiseProfileDoubles(result: TotalCaptureResult): DoubleArray? {
        val pairs = result[CaptureResult.SENSOR_NOISE_PROFILE] ?: return null
        if (pairs.size != 4) return null
        return DoubleArray(8) { i -> if (i % 2 == 0) pairs[i / 2].first else pairs[i / 2].second }
    }

    /** White-balance multipliers for the native renderer: [red, green, green, blue]. */
    internal fun renderWb(result: TotalCaptureResult): FloatArray {
        val gains = result[CaptureResult.COLOR_CORRECTION_GAINS]
        return ColorPipeline.wbGains(
            gains?.red ?: 1.6f,
            gains?.greenEven ?: 1f,
            gains?.greenOdd ?: 1f,
            gains?.blue ?: 1.6f,
        )
    }

    /**
     * Per-shot transform when usable, else the D50 forward matrix composed
     * to linear sRGB; empty = no colour. Pass 9: the static matrices come
     * from the capturing lens ([caps]) — front captures previously rendered
     * through the rear matrices (docs §4B); a missing characteristic now
     * yields no matrix instead of the wrong lens's matrix.
     */
    internal fun renderColorMatrix(result: TotalCaptureResult, caps: LensCapabilities? = null): FloatArray {
        val transform = result[CaptureResult.COLOR_CORRECTION_TRANSFORM]?.let { cst ->
            // ColorSpaceTransform.getElement is (column, row) returning Rational;
            // store the 3x3 row-major floats the native expects.
            FloatArray(9) { i -> cst.getElement(i % 3, i / 3).toFloat() }
        }
        val wb = renderWb(result)
        val forwardD65 = caps?.forwardMatrixD65?.toFloatArray()
        val forwardStdA = caps?.forwardMatrixStdA?.toFloatArray()
        return ColorPipeline.matrix(
            transform,
            forwardD65 = forwardD65,
            forwardStdA = forwardStdA,
            redGain = wb[0], greenGain = wb[1], blueGain = wb[3],
        ) ?: FloatArray(0)
    }

    /** Remaining-correction shading gains + (cols, rows); empty pair when the map is absent or out of contract. */
    internal fun shadingGains(map: LensShadingMap?): Pair<FloatArray, Pair<Int, Int>> {
        if (map == null || map.rowCount < 2 || map.columnCount < 2 ||
            map.rowCount > 64 || map.columnCount > 64
        ) return FloatArray(0) to (0 to 0)
        val gains = FloatArray(map.gainFactorCount)
        map.copyGainFactors(gains, 0)
        if (!gains.all { it.isFinite() && it >= 0.5f && it <= 8f }) return FloatArray(0) to (0 to 0)
        return gains to (map.columnCount to map.rowCount)
    }

    /** Exposure fusion companion image for AEB; the 3 DNG + centre JPEG are already staged. */
    private fun PendingMedia.aebFusion(base: String, shot: StillCapture, frames: List<StillFrame>): SavedMediaInfo? {
        val size = checkNotNull(shot.caps.rawSize)
        val results = frames.map { it.result }
        val exposures = FloatArray(frames.size)
        for (index in frames.indices) {
            val r = results[index]
            exposures[index] = CaptureMetadata.exposureUnit(
                r[CaptureResult.SENSOR_EXPOSURE_TIME], r[CaptureResult.SENSOR_SENSITIVITY],
            ) ?: return null
        }
        val shading = shadingGains(results[1][CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP])
        val rgba = runCatching {
            AebFusion.fuse(
                AebFusion.Request(
                    raw = frames.map { (it.raw as RawFrame.Packed).bytes },
                    width = size.width,
                    height = size.height,
                    frameCalibration = CaptureMetadata.frameCalibration(
                        results.map { it[CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL] },
                        results.map { it[CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL] },
                        IntArray(4) { shot.caps.blackLevel },
                        shot.caps.whiteLevel,
                    ),
                    exposures = exposures,
                    noiseProfiles = CaptureMetadata.noiseProfiles(results.map { noiseProfileDoubles(it) }),
                    rGain = renderWb(results[1])[0],
                    gGain = renderWb(results[1])[1],
                    bGain = renderWb(results[1])[3],
                    useLocalToneMapping = shot.ltm,
                    colorMatrix = renderColorMatrix(results[1], shot.caps),
                    shadingGains = shading.first,
                    shadingWidth = shading.second.first,
                    shadingHeight = shading.second.second,
                )
            )
        }.onFailure {
            Log.w(DeviceProfile.LOG_TAG, "AEB fusion failed", it)
        }.getOrNull() ?: return null
        if (shot.mirrorFront) {
            SelfieMirror.flipBuffer(
                rgba, size.width, size.height,
                SelfieMirror.storedFlipIsVertical(shot.orientation),
            )
        }
        val bitmap = Bitmap.createBitmap(size.width, size.height, Bitmap.Config.ARGB_8888)
        try {
            bitmap.copyPixelsFromBuffer(rgba)
            val upright = if (shot.orientation == 0) bitmap else Bitmap.createBitmap(
                bitmap, 0, 0, bitmap.width, bitmap.height, Matrix().apply { postRotate(shot.orientation.toFloat()) }, true,
            )
            try {
                return jpeg("${base}_HDR", upright)
            } finally {
                if (upright !== bitmap) upright.recycle()
            }
        } finally {
            bitmap.recycle()
        }
    }

    fun degreesToExifOrientation(degrees: Int) = when (((degrees % 360) + 360) % 360) {
        90 -> ExifInterface.ORIENTATION_ROTATE_90
        180 -> ExifInterface.ORIENTATION_ROTATE_180
        270 -> ExifInterface.ORIENTATION_ROTATE_270
        else -> ExifInterface.ORIENTATION_NORMAL
    }

    fun latest(context: Context): SavedMediaInfo? {
        val collections = listOf(
            Triple(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, PHOTO_DIR, "image/jpeg"),
            Triple(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, MOVIE_DIR, "video/mp4"),
        )
        val columns = arrayOf(MediaColumns._ID, MediaColumns.DISPLAY_NAME, MediaColumns.DATE_ADDED)
        val selection = "${MediaColumns.RELATIVE_PATH} = ? AND ${MediaColumns.MIME_TYPE} = ? AND ${MediaColumns.IS_PENDING} = 0"
        val sort = "${MediaColumns.DATE_ADDED} DESC, ${MediaColumns._ID} DESC"
        return collections.mapNotNull { (uri, folder, mime) ->
            context.contentResolver.query(uri, columns, selection, arrayOf(folder, mime), sort)?.use { c ->
                if (!c.moveToFirst()) null else SavedMediaInfo(
                    ContentUris.withAppendedId(uri, c.getLong(0)), c.getString(1) ?: "M55", mime, c.getLong(2)*1000L,
                )
            }
        }.maxByOrNull { it.savedAtMs }
    }
}
