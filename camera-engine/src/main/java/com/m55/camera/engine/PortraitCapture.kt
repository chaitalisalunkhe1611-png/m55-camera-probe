package com.m55.camera.engine

import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.os.SystemClock
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import com.m55.camera.night.PortraitProcessor
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/** Single-image person segmentation, never a stream attached to a Camera2 session. */
internal object PortraitCapture {
    private val processing = AtomicBoolean(false)
    val inferenceActive get() = processing.get()

    // Called only on the save worker.
    fun render(jpeg: ByteBuffer, aperture: Float): Bitmap? {
        val (rendered, before) = renderWithBefore(jpeg, aperture)
        before?.recycle()
        return rendered
    }

    /**
     * Pass-7: also returns a ≤2048 px copy of the decoded original (taken
     * before the in-place blur) for the Quick Review before/after slider.
     * Caller owns both bitmaps.
     */
    fun renderWithBefore(jpeg: ByteBuffer, aperture: Float): Pair<Bitmap?, Bitmap?> {
        var before: Bitmap? = null
        val rendered = renderBitmap(jpeg, aperture) { decoded ->
            runCatching {
                val scale = 2048f / maxOf(decoded.width, decoded.height)
                if (scale < 1f) {
                    Bitmap.createScaledBitmap(
                        decoded,
                        (decoded.width * scale).roundToInt().coerceAtLeast(1),
                        (decoded.height * scale).roundToInt().coerceAtLeast(1),
                        true,
                    )
                } else {
                    val copy = decoded.copy(Bitmap.Config.ARGB_8888, false)
                    copy
                }
            }.getOrNull().also { before = it }
        }
        return rendered to before
    }

    // ImageDecoder honours EXIF as well as physically rotated JPEGs.
    private fun renderBitmap(
        jpeg: ByteBuffer,
        aperture: Float,
        onDecoded: (Bitmap) -> Unit = {},
    ): Bitmap? {
        // Reserve before full-size decoding, including across Activity recreation.
        if (!processing.compareAndSet(false, true)) return null
        val bitmap = try {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(jpeg.duplicate())) { decoder, info, _ ->
                val size = info.size
                require(size.width in 1..4080 && size.height in 1..4080 && size.width * size.height <= 4080 * 3060)
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.isMutableRequired = true
                decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
            }
        } catch (failure: Throwable) {
            processing.set(false)
            throw failure
        }
        var keep = false
        try {
            keep = segmentAndBlur(bitmap, aperture)
            return bitmap.takeIf { keep }
        } finally {
            if (!keep) bitmap.recycle()
        }
    }

    private fun segmentAndBlur(bitmap: Bitmap, aperture: Float): Boolean {
        // Tasks.await timing out does not cancel inference; retain the lane until it completes.
        val segmenter = try {
            val options = SelfieSegmenterOptions.Builder()
                .setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE)
                .build()
            Segmentation.getClient(options)
        } catch (failure: Throwable) {
            processing.set(false)
            throw failure
        }
        var input: Bitmap? = null
        var deferred = false
        fun release() {
            runCatching { segmenter.close() }
            try { input?.recycle() } finally { processing.set(false) }
        }
        try {
            val scale = 512f / maxOf(bitmap.width, bitmap.height)
            val small = Bitmap.createScaledBitmap(
                bitmap, (bitmap.width * scale).roundToInt(), (bitmap.height * scale).roundToInt(), true,
            )
            check(small !== bitmap)
            input = small
            val task = segmenter.process(InputImage.fromBitmap(small, 0))
            val mask = try {
                Tasks.await(task, 15, TimeUnit.SECONDS)
            } catch (failure: Exception) {
                // A timeout is not cancellation: ML Kit may still be reading its input.
                if (!task.isComplete) {
                    deferred = true
                    task.addOnCompleteListener(Executor { it.run() }) { release() }
                }
                throw failure
            }
            val t0 = SystemClock.elapsedRealtime()
            val confidence = mask.buffer.apply { rewind() }
            val rendered = PortraitProcessor.render(bitmap, confidence, mask.width, mask.height, aperture)
            Log.i(DeviceProfile.LOG_TAG, "Portrait native ${bitmap.width}x${bitmap.height}: ${SystemClock.elapsedRealtime() - t0}ms rendered=$rendered")
            return rendered
        } finally {
            if (!deferred) release()
        }
    }
}
