package com.m55.camera.engine

import kotlin.math.roundToInt

/** Integer rect in sensor coordinates (pure stand-in for android.graphics.Rect). */
data class IntRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
    val area: Long get() = width.toLong() * height
}

/**
 * View → sensor tap mapping (pass 7 §3C), generalized from the shipped
 * `CameraRequests.meterAt` special case and unit-tested for both lenses,
 * every sensor orientation, mirror, preview-aspect crop and zoom crop.
 *
 * Order of operations (must match what the preview shows):
 * 1. Front cameras mirror the view horizontally (display-space flip first).
 * 2. Rotate display → sensor by `sensorOrientation` in 90° steps; one step is
 *    the shipped `(u, v) -> (v, 1-u)` which reproduces the rear (90°) mapping
 *    exactly: sensorX = viewY, sensorY = 1 − viewX.
 * 3. The sensor-visible field is the active array cropped (centred) to the
 *    preview aspect, then cropped (centred) by 1/zoom for CONTROL_ZOOM_RATIO.
 *    Camera2 metering coordinates describe the post-zoom field.
 */
object TouchMapping {

    fun rotateDisplayToSensor(uIn: Float, vIn: Float, sensorOrientation: Int): Pair<Float, Float> {
        var u = uIn
        var v = vIn
        val steps = (((sensorOrientation % 360) + 360) % 360) / 90
        repeat(steps) {
            val nu = v
            val nv = 1f - u
            u = nu; v = nv
        }
        return u to v
    }

    /** Rotate a *delta* (drag vector) the same way, without the translation term. */
    fun rotateDelta(dx: Float, dy: Float, sensorOrientation: Int): Pair<Float, Float> {
        var u = dx
        var v = dy
        val steps = (((sensorOrientation % 360) + 360) % 360) / 90
        repeat(steps) {
            val nu = v
            val nv = -u
            u = nu; v = nv
        }
        return u to v
    }

    /** Visible sensor rect after preview-aspect centre crop, then zoom centre crop. */
    fun visibleRect(active: IntRect, previewWidth: Int, previewHeight: Int, zoom: Float): IntRect {
        require(active.width > 0 && active.height > 0) { "Empty active array" }
        require(previewWidth > 0 && previewHeight > 0) { "Empty preview size" }
        var w = active.width
        var h = active.height
        // Centre-crop the active array to the preview aspect (whichever axis is longer).
        val activeAspect = w.toFloat() / h
        val previewAspect = previewWidth.toFloat() / previewHeight
        if (activeAspect > previewAspect) {
            w = (h * previewAspect).roundToInt().coerceIn(1, active.width)
        } else {
            h = (w / previewAspect).roundToInt().coerceIn(1, active.height)
        }
        var left = active.left + (active.width - w) / 2
        var top = active.top + (active.height - h) / 2
        val z = zoom.coerceAtLeast(1f)
        if (z > 1f) {
            val zw = (w / z).roundToInt().coerceAtLeast(1)
            val zh = (h / z).roundToInt().coerceAtLeast(1)
            left += (w - zw) / 2
            top += (h - zh) / 2
            w = zw; h = zh
        }
        return IntRect(left, top, left + w, top + h)
    }

    /** Map a normalized view point into an explicit visible rect (~16% x 16% box). */
    fun mapToVisible(
        normX: Float,
        normY: Float,
        sensorOrientation: Int,
        front: Boolean,
        visible: IntRect,
    ): IntRect {
        require(visible.width > 0 && visible.height > 0) { "Empty visible rect" }
        val x = normX.coerceIn(0f, 1f)
        val y = normY.coerceIn(0f, 1f)
        val u = if (front) 1f - x else x
        val (sx, sy) = rotateDisplayToSensor(u, y, sensorOrientation)
        val cx = (visible.left + sx * visible.width).roundToInt().coerceIn(visible.left, visible.right)
        val cy = (visible.top + sy * visible.height).roundToInt().coerceIn(visible.top, visible.bottom)
        val dx = maxOf(1, visible.width * 8 / 100)
        val dy = maxOf(1, visible.height * 8 / 100)
        return IntRect(
            maxOf(visible.left, cx - dx),
            maxOf(visible.top, cy - dy),
            minOf(visible.right, cx + dx),
            minOf(visible.bottom, cy + dy),
        )
    }

    /**
     * Inverse of [mapToVisible] for a sensor rect: normalized sensor coords
     * in [visible], inverse rotation, front mirror last (forward order is
     * mirror-then-rotate). Pass-9 face-overlay mapping (docs §4C).
     */
    fun sensorRectToView(
        sensor: IntRect,
        visible: IntRect,
        sensorOrientation: Int,
        front: Boolean,
    ): NormalizedRect {
        require(visible.width > 0 && visible.height > 0) { "Empty visible rect" }
        fun toView(x: Int, y: Int): Pair<Float, Float> {
            var u = (x - visible.left).toFloat() / visible.width
            var v = (y - visible.top).toFloat() / visible.height
            // Inverse of rotateDisplayToSensor's step (u, v) -> (v, 1 - u).
            val steps = (((sensorOrientation % 360) + 360) % 360) / 90
            repeat(steps) {
                val nu = 1f - v
                val nv = u
                u = nu
                v = nv
            }
            val dx = if (front) 1f - u else u
            return dx.coerceIn(0f, 1f) to v.coerceIn(0f, 1f)
        }
        val (x0, y0) = toView(sensor.left, sensor.top)
        val (x1, y1) = toView(sensor.right, sensor.bottom)
        return NormalizedRect(
            minOf(x0, x1), minOf(y0, y1), maxOf(x0, x1), maxOf(y0, y1),
        )
    }

    /** Map a normalized view point to a sensor metering rect after aspect/zoom crops. */
    fun mapViewToSensor(
        normX: Float,
        normY: Float,
        sensorOrientation: Int,
        front: Boolean,
        active: IntRect,
        previewWidth: Int,
        previewHeight: Int,
        zoom: Float,
    ): IntRect = mapToVisible(
        normX, normY, sensorOrientation, front,
        visibleRect(active, previewWidth, previewHeight, zoom),
    )
}
