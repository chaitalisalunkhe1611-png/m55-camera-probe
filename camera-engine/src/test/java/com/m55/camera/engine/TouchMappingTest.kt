package com.m55.camera.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pass-7 view→sensor mapping. Pins the shipped rear-90° behaviour
 * (sensorX = viewY, sensorY = 1 − viewX) and covers front mirror, every
 * sensor orientation, preview-aspect crops and zoom crops.
 */
class TouchMappingTest {

    private val rearActive = IntRect(0, 0, 4080, 3072)
    private val frontActive = IntRect(0, 0, 4096, 3072)

    @Test fun rear90MatchesShippedMetering() {
        // Shipped CameraRequests.meterAt rear/sensorOrientation=90:
        //   sx = viewY, sy = 1 − viewX, width = sensor width, height cropped to preview.
        val (sx, sy) = TouchMapping.rotateDisplayToSensor(0.3f, 0.7f, 90)
        assertEquals(0.7f, sx, 1e-6f)
        assertEquals(0.7f, sy, 1e-6f)
        // 4:3 preview on 4:3 sensor: no crop. Centre tap lands mid-sensor.
        val rect = TouchMapping.mapViewToSensor(0.5f, 0.5f, 90, false, rearActive, 1440, 1080, 1f)
        assertEquals(2040, (rect.left + rect.right) / 2)
        assertEquals(1536, (rect.top + rect.bottom) / 2)
    }

    @Test fun rear90Corners() {
        // Top-left of the view (0,0) -> sensor point (0, 1): box clamps to left/bottom edges.
        val tl = TouchMapping.mapViewToSensor(0f, 0f, 90, false, rearActive, 1440, 1080, 1f)
        assertEquals(0, tl.left)
        assertEquals(3072, tl.bottom)
        // Bottom-right view (1,1) -> sensor point (1, 0): right/top edges.
        val br = TouchMapping.mapViewToSensor(1f, 1f, 90, false, rearActive, 1440, 1080, 1f)
        assertEquals(4080, br.right)
        assertEquals(0, br.top)
    }

    @Test fun allOrientationsRotateConsistently() {
        assertEquals(0.3f to 0.7f, TouchMapping.rotateDisplayToSensor(0.3f, 0.7f, 0))
        assertEquals(0.7f to 0.7f, TouchMapping.rotateDisplayToSensor(0.3f, 0.7f, 90))
        assertEquals(0.7f to 0.3f, TouchMapping.rotateDisplayToSensor(0.3f, 0.7f, 180))
        assertEquals(0.3f to 0.3f, TouchMapping.rotateDisplayToSensor(0.3f, 0.7f, 270))
    }

    @Test fun frontMirrorFlipsViewX() {
        // Orientation 0: view-X mirror = sensor-X mirror.
        val rear0 = TouchMapping.mapViewToSensor(0.25f, 0.5f, 0, false, frontActive, 1440, 1080, 1f)
        val front0 = TouchMapping.mapViewToSensor(0.25f, 0.5f, 0, true, frontActive, 1440, 1080, 1f)
        assertEquals(frontActive.width - rear0.right, front0.left)
        assertEquals(frontActive.width - rear0.left, front0.right)
        // SM-M556B front orientation is 270: view-X mirror lands on sensor Y.
        val rear = TouchMapping.mapViewToSensor(0.25f, 0.5f, 270, false, frontActive, 1440, 1080, 1f)
        val front = TouchMapping.mapViewToSensor(0.25f, 0.5f, 270, true, frontActive, 1440, 1080, 1f)
        assertEquals(rear.left, front.left)
        assertEquals(frontActive.height - rear.bottom, front.top)
        assertEquals(frontActive.height - rear.top, front.bottom)
    }

    @Test fun zoomCropsVisibleFieldToCentre() {
        val visible = TouchMapping.visibleRect(rearActive, 1440, 1080, 2f)
        assertEquals(IntRect(1020, 768, 3060, 2304), visible)
        val visible4 = TouchMapping.visibleRect(rearActive, 1440, 1080, 4f)
        assertEquals(1020, visible4.width)
        assertEquals(768, visible4.height)
    }

    @Test fun sixteenNinePreviewCentreCropsHeight() {
        // 1280x720 preview: height = 4080 * 720 / 1280 = 2295, centred.
        val visible = TouchMapping.visibleRect(rearActive, 1280, 720, 1f)
        assertEquals(IntRect(0, 388, 4080, 2683), visible)
    }

    @Test fun mapStaysInsideVisibleFieldAtZoom() {
        val rect = TouchMapping.mapViewToSensor(0.1f, 0.9f, 90, false, rearActive, 1440, 1080, 4f)
        val visible = TouchMapping.visibleRect(rearActive, 1440, 1080, 4f)
        assertTrue(rect.left >= visible.left && rect.right <= visible.right)
        assertTrue(rect.top >= visible.top && rect.bottom <= visible.bottom)
        assertTrue(rect.width > 0 && rect.height > 0)
    }

    @Test fun deltaRotationMatchesPointRotation() {
        // Dragging right on a 90° rear view pans the sensor point downward (+Y);
        // in sensor-fraction delta terms (dx, dy) -> (dy, -dx).
        assertEquals(0.2f to -0.1f, TouchMapping.rotateDelta(0.1f, 0.2f, 90))
        assertEquals(0.1f to 0.2f, TouchMapping.rotateDelta(0.1f, 0.2f, 0))
        assertEquals(-0.1f to -0.2f, TouchMapping.rotateDelta(0.1f, 0.2f, 180))
        assertEquals(-0.2f to 0.1f, TouchMapping.rotateDelta(0.1f, 0.2f, 270))
    }

    @Test fun mapToVisibleWithLoupeCrop() {
        // Loupe crop = centre quarter of the sensor; centre tap maps to its centre.
        val crop = IntRect(1530, 1152, 2550, 1920)
        val rect = TouchMapping.mapToVisible(0.5f, 0.5f, 90, false, crop)
        assertEquals(2040, (rect.left + rect.right) / 2)
        assertEquals(1536, (rect.top + rect.bottom) / 2)
    }
}
