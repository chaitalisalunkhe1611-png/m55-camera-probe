package com.m55.camera.engine

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import androidx.exifinterface.media.ExifInterface
import com.m55.camera.night.NightBurstProcessor
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object MediaStoreSaver {

    private const val RELATIVE_DIR = "Pictures/M55Camera"

    data class AebFramePayload(
        val evTag: String,
        val rawSize: Size,
        val rawBuffer: ByteBuffer,
        val captureResult: TotalCaptureResult,
    )

    fun savePairedFrame(
        context: Context,
        frame: FramePairer.PairedFrame,
    ): SavedMediaInfo {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val baseName = "M55_ID${frame.meta.cameraId}_$stamp"

        val jpegUri = saveJpeg(
            context = context,
            displayName = "$baseName.jpg",
            jpegBytes = frame.jpegBytes,
        )

        var savedDng = false
        val raw = frame.rawPayload
        if (raw != null) {
            saveDngBuffer(
                context = context,
                displayName = "$baseName.dng",
                characteristics = frame.meta.characteristics,
                captureResult = frame.captureResult,
                rawSize = raw.size,
                rawBuffer = raw.buffer,
                jpegOrientation = frame.meta.jpegOrientation,
            )
            savedDng = true
        }

        Log.i(
            DeviceProfile.LOG_TAG,
            "Saved capture $baseName (JPEG=${frame.jpegBytes.size / 1024} KB, DNG=$savedDng)",
        )
        return SavedMediaInfo(
            jpegUri = jpegUri,
            displayName = "$baseName.jpg",
            hasDng = savedDng,
            savedAtMs = System.currentTimeMillis(),
        )
    }

    fun saveNightMerge(
        context: Context,
        cameraId: String,
        characteristics: CameraCharacteristics,
        referenceResult: TotalCaptureResult,
        mergeOutput: NightBurstProcessor.MergeOutput,
        jpegOrientation: Int,
        frameCount: Int,
    ): SavedMediaInfo {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val baseName = "M55_ID${cameraId}_NIGHT_${frameCount}F_$stamp"

        saveDngBuffer(
            context = context,
            displayName = "$baseName.dng",
            characteristics = characteristics,
            captureResult = referenceResult,
            rawSize = mergeOutput.rawSize,
            rawBuffer = mergeOutput.mergedRawBuffer,
            jpegOrientation = jpegOrientation,
        )

        val rawBmp = Bitmap.createBitmap(
            mergeOutput.previewSize.width,
            mergeOutput.previewSize.height,
            Bitmap.Config.ARGB_8888,
        )
        mergeOutput.previewRgbaBuffer.rewind()
        rawBmp.copyPixelsFromBuffer(mergeOutput.previewRgbaBuffer)

        val finalBmp = if (jpegOrientation != 0) {
            val matrix = Matrix().apply { postRotate(jpegOrientation.toFloat()) }
            Bitmap.createBitmap(rawBmp, 0, 0, rawBmp.width, rawBmp.height, matrix, true).also {
                rawBmp.recycle()
            }
        } else {
            rawBmp
        }

        val jpegBytes = ByteArrayOutputStream().use { baos ->
            finalBmp.compress(Bitmap.CompressFormat.JPEG, 95, baos)
            finalBmp.recycle()
            baos.toByteArray()
        }

        val jpegUri = saveJpeg(
            context = context,
            displayName = "$baseName.jpg",
            jpegBytes = jpegBytes,
        )

        Log.i(
            DeviceProfile.LOG_TAG,
            "Saved Night Mode $baseName (DNG + preview JPG ${jpegBytes.size / 1024} KB)",
        )
        return SavedMediaInfo(
            jpegUri = jpegUri,
            displayName = "$baseName.jpg",
            hasDng = true,
            savedAtMs = System.currentTimeMillis(),
        )
    }

    fun saveAebBracket(
        context: Context,
        cameraId: String,
        characteristics: CameraCharacteristics,
        frames: List<AebFramePayload>,
        centerJpegBytes: ByteArray?,
        jpegOrientation: Int,
    ): SavedMediaInfo? {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val baseName = "M55_ID${cameraId}_AEB_$stamp"

        for (item in frames) {
            saveDngBuffer(
                context = context,
                displayName = "${baseName}_${item.evTag}.dng",
                characteristics = characteristics,
                captureResult = item.captureResult,
                rawSize = item.rawSize,
                rawBuffer = item.rawBuffer,
                jpegOrientation = jpegOrientation,
            )
        }

        val jpegUri = if (centerJpegBytes != null) {
            saveJpeg(
                context = context,
                displayName = "${baseName}_0EV.jpg",
                jpegBytes = centerJpegBytes,
            )
        } else {
            null
        }

        Log.i(
            DeviceProfile.LOG_TAG,
            "Saved AEB bracket $baseName (${frames.size}x DNG, centerJPG=${centerJpegBytes != null})",
        )

        return if (jpegUri != null) {
            SavedMediaInfo(
                jpegUri = jpegUri,
                displayName = "${baseName}_0EV.jpg",
                hasDng = true,
                savedAtMs = System.currentTimeMillis(),
            )
        } else {
            queryLatestSavedPhoto(context)
        }
    }

    private fun saveJpeg(
        context: Context,
        displayName: String,
        jpegBytes: ByteArray,
    ): Uri {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, RELATIVE_DIR)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("MediaStore insert returned null for $displayName")

        try {
            resolver.openOutputStream(uri)?.use { out ->
                out.write(jpegBytes)
                out.flush()
            } ?: throw IOException("Failed to open OutputStream for $displayName")

            val done = ContentValues().apply {
                put(MediaStore.Images.Media.IS_PENDING, 0)
            }
            resolver.update(uri, done, null, null)
            return uri
        } catch (t: Throwable) {
            resolver.delete(uri, null, null)
            throw t
        }
    }

    private fun saveDngBuffer(
        context: Context,
        displayName: String,
        characteristics: CameraCharacteristics,
        captureResult: TotalCaptureResult,
        rawSize: Size,
        rawBuffer: ByteBuffer,
        jpegOrientation: Int,
    ): Uri {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/x-adobe-dng")
            put(MediaStore.Images.Media.RELATIVE_PATH, RELATIVE_DIR)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("MediaStore insert returned null for $displayName")

        var dngCreator: DngCreator? = null
        try {
            dngCreator = DngCreator(characteristics, captureResult).apply {
                setOrientation(degreesToExifOrientation(jpegOrientation))
            }
            resolver.openOutputStream(uri)?.use { out ->
                rawBuffer.rewind()
                dngCreator.writeByteBuffer(out, rawSize, rawBuffer, 0L)
                out.flush()
            } ?: throw IOException("Failed to open OutputStream for $displayName")

            val done = ContentValues().apply {
                put(MediaStore.Images.Media.IS_PENDING, 0)
            }
            resolver.update(uri, done, null, null)
            return uri
        } catch (t: Throwable) {
            resolver.delete(uri, null, null)
            throw t
        } finally {
            try {
                dngCreator?.close()
            } catch (_: Throwable) {
            }
        }
    }

    fun degreesToExifOrientation(degrees: Int): Int {
        return when (((degrees % 360) + 360) % 360) {
            90 -> ExifInterface.ORIENTATION_ROTATE_90
            180 -> ExifInterface.ORIENTATION_ROTATE_180
            270 -> ExifInterface.ORIENTATION_ROTATE_270
            else -> ExifInterface.ORIENTATION_NORMAL
        }
    }

    fun queryLatestSavedPhoto(context: Context): SavedMediaInfo? {
        val resolver = context.contentResolver
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.DATE_ADDED,
        )
        val selection = "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ? AND ${MediaStore.Images.Media.MIME_TYPE} = ?"
        val args = arrayOf("${Environment.DIRECTORY_PICTURES}/M55Camera%", "image/jpeg")
        val sort = "${MediaStore.Images.Media.DATE_ADDED} DESC"

        resolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            projection,
            selection,
            args,
            sort,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val id = cursor.getLong(0)
                val name = cursor.getString(1) ?: "photo.jpg"
                val added = cursor.getLong(2) * 1000L
                val uri = Uri.withAppendedPath(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    id.toString(),
                )
                return SavedMediaInfo(
                    jpegUri = uri,
                    displayName = name,
                    hasDng = false,
                    savedAtMs = added,
                )
            }
        }
        return null
    }
}
