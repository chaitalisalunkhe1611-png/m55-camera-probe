package com.m55.camera.engine

import android.hardware.camera2.params.RggbChannelVector
import kotlin.math.ln
import kotlin.math.pow

object ColorTemperature {

    fun kelvinToRggbGains(kelvin: Int): RggbChannelVector {
        val clamped = kelvin.coerceIn(2500, 8500)
        val temp = clamped / 100.0

        val r: Double
        val g: Double
        val b: Double

        if (temp <= 66.0) {
            r = 255.0
            g = (99.4708025861 * ln(temp) - 161.1195681661).coerceIn(1.0, 255.0)
            b = if (temp <= 19.0) {
                1.0
            } else {
                (138.5177312231 * ln(temp - 10.0) - 305.0447927307).coerceIn(1.0, 255.0)
            }
        } else {
            r = (329.698727446 * (temp - 60.0).pow(-0.1332047592)).coerceIn(1.0, 255.0)
            g = (288.1221695283 * (temp - 60.0).pow(-0.0755148492)).coerceIn(1.0, 255.0)
            b = 255.0
        }

        val redGain = (g / b).toFloat().coerceIn(0.6f, 3.5f)
        val blueGain = (g / r).toFloat().coerceIn(0.6f, 3.5f)

        val t = (clamped - 5500f) / 3000f
        val rFinal = (1.55f + t * 0.55f + (redGain - 1.0f) * 0.15f).coerceIn(0.8f, 3.2f)
        val bFinal = (1.55f - t * 0.55f + (blueGain - 1.0f) * 0.15f).coerceIn(0.8f, 3.2f)

        return RggbChannelVector(rFinal, 1.0f, 1.0f, bFinal)
    }
}
