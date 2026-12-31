package com.m55.camera.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** Regression: every multi-frame capture is refused at CRITICAL before any spool or sensor request. */
class BurstAdmissionTest {
    private val cool = ThermalGuardState(thermalStatus = 0, batteryTempC = 30f)
    private val critical = ThermalGuardState(thermalStatus = 4)
    private val hotBattery = ThermalGuardState(batteryTempC = 45f)

    @Test fun coolDeviceMayStartEveryBurst() {
        for (mode in listOf(CaptureMode.NIGHT, CaptureMode.AEB, CaptureMode.SHARPEST,
            CaptureMode.FOCUS_BRACKET, CaptureMode.LONG_EXPOSURE)) {
            assertNull(mode.name, burstRefusal(mode, cool))
        }
    }

    @Test fun criticalRefusesEveryBurstIncludingAeb() {
        for (mode in listOf(CaptureMode.NIGHT, CaptureMode.AEB, CaptureMode.SHARPEST,
            CaptureMode.FOCUS_BRACKET, CaptureMode.LONG_EXPOSURE)) {
            assertNotNull(mode.name, burstRefusal(mode, critical))
            assertNotNull(mode.name, burstRefusal(mode, hotBattery))
        }
    }

    @Test fun singleFrameModesAreNotGatedByThisRule() {
        assertNull(burstRefusal(CaptureMode.PHOTO, critical))
        assertNull(burstRefusal(CaptureMode.PORTRAIT, critical))
    }

    @Test fun throttledDeviceStillAllowsCappedNightBurst() {
        val warm = ThermalGuardState(thermalStatus = 2)
        assertNull(burstRefusal(CaptureMode.NIGHT, warm))
        assertEquals(4, warm.maxNightFrames)
    }

    @Test fun refusalNamesTheModeForTheUser() {
        assertEquals("Too hot for AEB · cool down first", burstRefusal(CaptureMode.AEB, critical))
    }
}
