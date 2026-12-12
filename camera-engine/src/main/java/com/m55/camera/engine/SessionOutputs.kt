package com.m55.camera.engine

import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.params.OutputConfiguration
import android.media.ImageReader
import android.os.Handler
import android.util.Size
import android.view.Surface

/** Unique identity per configure attempt. The view owns preview; VideoRecorder owns its input. */
internal class SessionOutputs(
    val preview: Surface,
    val video: Boolean,
    val movie: Surface?,
    val analysisSize: Size?,
) {
    var session: CameraCaptureSession? = null
    var jpeg: ImageReader? = null
        private set
    var raw: ImageReader? = null
        private set
    var analysis: ImageReader? = null
        private set

    fun build(caps: LensCapabilities, handler: Handler, onImage: (ImageReader) -> Unit): List<OutputConfiguration> {
        val surfaces = mutableListOf(preview)
        fun reader(size: Size, format: Int): ImageReader {
            // Only one image is ever acquired at a time. Two free slots also allow
            // acquireLatestImage to discard stale preview images during UI work.
            val reader = ImageReader.newInstance(size.width, size.height, format, 3)
            try {
                reader.setOnImageAvailableListener({ onImage(it) }, handler)
                surfaces.add(reader.surface)
                return reader
            } catch (failure: Throwable) {
                reader.close()
                throw failure
            }
        }
        if (video) {
            if (movie != null) surfaces.add(movie)
        } else {
            jpeg = reader(caps.jpegSize, ImageFormat.JPEG)
            raw = caps.rawSize?.let { reader(it, ImageFormat.RAW_SENSOR) }
        }
        analysis = analysisSize?.let { reader(it, ImageFormat.YUV_420_888) }
        return surfaces.map { OutputConfiguration(it) }
    }

    fun stop() {
        val current = session ?: return
        runCatching { current.stopRepeating() }
        runCatching { current.abortCaptures() }
        runCatching { current.close() }
    }

    fun closeReaders() {
        listOfNotNull(jpeg, raw, analysis).forEach {
            runCatching { it.setOnImageAvailableListener(null, null) }
            runCatching { it.close() }
        }
        jpeg = null
        raw = null
        analysis = null
    }
}
