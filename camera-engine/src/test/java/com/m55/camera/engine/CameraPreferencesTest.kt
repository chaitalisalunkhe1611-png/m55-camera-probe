package com.m55.camera.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Regression: look and shutter-sound choices were read on start but never written, so they were lost on restart. */
class CameraPreferencesTest {

    @Test fun lookAndShutterSoundAreWritten() {
        val values = preferenceValues(CameraEngineState(
            colorLook = ColorLook.entries.last(), shutterSound = false, customLookName = "Warm film",
        ))
        assertEquals(ColorLook.entries.last().name, values["look"])
        assertEquals(false, values["shutter_sound"])
        assertEquals("Warm film", values["custom_look"])
    }

    @Test fun clearedCustomLookIsRemovedNotStoredAsText() {
        val values = preferenceValues(CameraEngineState(customLookName = null))
        assertTrue(values.containsKey("custom_look"))
        assertNull(values["custom_look"])
    }

    @Test fun videoKeysOnlyWhenVideoFormatSelected() {
        assertFalse(preferenceValues(CameraEngineState()).containsKey("quality"))
    }

    @Test fun everyKeyReadBackOnStartIsWritten() {
        // Keys that CameraPreferences.initial() reads; each must be produced by preferenceValues.
        val readKeys = setOf("format", "ltm", "hot_pixels", "aeb_hdr", "look", "custom_look", "shutter_sound")
        assertEquals(readKeys, preferenceValues(CameraEngineState()).keys)
    }
}
