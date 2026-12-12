package com.m55.camera.night

import android.graphics.Bitmap
import android.media.Image
import java.nio.ByteBuffer

/** The reader thread owns the source image. UI copies a small mask only during draw. */
class PreviewAnalyzer {
    private val histogram = FloatArray(64)
    private val rgba = ByteBuffer.allocateDirect(WIDTH * HEIGHT * 4)
    private var maskValid = false

    @Synchronized
    fun analyze(
        image: Image,
        sensorOrientation: Int,
        isFront: Boolean,
        computeHistogram: Boolean,
        computePeaking: Boolean,
        computeZebras: Boolean,
    ): FloatArray? {
        val plane = image.planes[0]
        val mask = computePeaking || computeZebras
        maskValid = false
        val ok = nativeAnalyzeYPlane(
            plane.buffer.slice(), image.width, image.height, plane.rowStride, plane.pixelStride,
            sensorOrientation, isFront, computeHistogram, computePeaking, computeZebras, 96,
            histogram, if (mask) rgba else null, WIDTH, HEIGHT,
        )
        maskValid = ok && mask
        return if (ok && computeHistogram) histogram.copyOf() else null
    }

    @Synchronized
    fun copyMaskTo(bitmap: Bitmap): Boolean {
        if (!maskValid || bitmap.width != WIDTH || bitmap.height != HEIGHT) return false
        rgba.rewind()
        bitmap.copyPixelsFromBuffer(rgba)
        return true
    }

    private external fun nativeAnalyzeYPlane(
        yDirectBuffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        sensorOrientation: Int,
        isFront: Boolean,
        computeHistogram: Boolean,
        computePeaking: Boolean,
        computeZebras: Boolean,
        peakingThreshold: Int,
        outHist64: FloatArray,
        outPeakRgbaBuffer: ByteBuffer?,
        peakW: Int,
        peakH: Int,
    ): Boolean

    companion object {
        const val WIDTH = 120
        const val HEIGHT = 160
        init { System.loadLibrary("m55_night") }
    }
}
