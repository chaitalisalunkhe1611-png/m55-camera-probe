package com.m55.camera.night

import android.graphics.Bitmap
import android.media.Image
import java.nio.ByteBuffer

/**
 * Zero-allocation native Y-plane analyzer for real-time 64-bin Luma Histogram
 * and portrait-oriented Sobel Focus Peaking overlay.
 */
class PreviewAnalyzer {

    data class AnalysisResult(
        val histogramBins: FloatArray?,
        val peakingBitmap: Bitmap?,
    )

    private val histScratch = FloatArray(64)
    private val peakRgbaBuffer: ByteBuffer = ByteBuffer.allocateDirect(PEAK_W * PEAK_H * 4)

    @Synchronized
    fun analyzeAndClose(
        image: Image,
        sensorOrientation: Int,
        isFront: Boolean,
        computeHistogram: Boolean,
        computePeaking: Boolean,
        peakingThreshold: Int = 96,
    ): AnalysisResult? {
        return try {
            if (!computeHistogram && !computePeaking) return null
            val yPlane = image.planes[0]
            peakRgbaBuffer.clear()

            val ok = nativeAnalyzeYPlane(
                yDirectBuffer = yPlane.buffer,
                width = image.width,
                height = image.height,
                rowStride = yPlane.rowStride,
                pixelStride = yPlane.pixelStride,
                sensorOrientation = sensorOrientation,
                isFront = isFront,
                computeHistogram = computeHistogram,
                computePeaking = computePeaking,
                peakingThreshold = peakingThreshold,
                outHist64 = histScratch,
                outPeakRgbaBuffer = if (computePeaking) peakRgbaBuffer else null,
                peakW = PEAK_W,
                peakH = PEAK_H,
            )
            if (!ok) return null

            val histCopy = if (computeHistogram) histScratch.copyOf() else null
            val peakBmp = if (computePeaking) {
                peakRgbaBuffer.rewind()
                Bitmap.createBitmap(PEAK_W, PEAK_H, Bitmap.Config.ARGB_8888).apply {
                    copyPixelsFromBuffer(peakRgbaBuffer)
                }
            } else {
                null
            }
            AnalysisResult(histogramBins = histCopy, peakingBitmap = peakBmp)
        } finally {
            image.close()
        }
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
        peakingThreshold: Int,
        outHist64: FloatArray,
        outPeakRgbaBuffer: ByteBuffer?,
        peakW: Int,
        peakH: Int,
    ): Boolean

    companion object {
        const val PEAK_W = 120
        const val PEAK_H = 160

        init {
            System.loadLibrary("m55_night")
        }
    }
}
