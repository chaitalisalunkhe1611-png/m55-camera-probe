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
    // Called only on the save worker. ImageDecoder honours EXIF as well as physically rotated JPEGs.
    fun render(jpeg: ByteBuffer, aperture: Float, onNativeElapsed: (Long) -> Unit = {}): Bitmap? {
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
            keep = segmentAndBlur(bitmap, aperture, onNativeElapsed)
            return bitmap.takeIf { keep }
        } finally {
            if (!keep) bitmap.recycle()
        }
    }

    private fun segmentAndBlur(bitmap: Bitmap, aperture: Float, onNativeElapsed: (Long) -> Unit): Boolean {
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
            val elapsedMs = SystemClock.elapsedRealtime() - t0
            onNativeElapsed(elapsedMs)
            Log.i(DeviceProfile.LOG_TAG, "Portrait native ${bitmap.width}x${bitmap.height}: ${elapsedMs}ms rendered=$rendered")
            return rendered
        } finally {
            if (!deferred) release()
        }
    }
}
