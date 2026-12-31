package com.m55.camera.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** Regression: a Night burst must be refused before a durable spool is opened, on fresh thermal data. */
class NightAdmissionTest {
    @Test fun coolDeviceMayStartNightBurst() {
        assertNull(nightBurstRefusal(ThermalGuardState(thermalStatus = 0, batteryTempC = 30f)))
    }

    @Test fun criticalThermalStatusRefusesNightBurst() {
        assertNotNull(nightBurstRefusal(ThermalGuardState(thermalStatus = 4)))
    }

    @Test fun hotBatteryRefusesNightBurst() {
        assertNotNull(nightBurstRefusal(ThermalGuardState(batteryTempC = 45f)))
    }

    @Test fun throttledDeviceStillAllowsCappedNightBurst() {
        val warm = ThermalGuardState(thermalStatus = 2)
        assertNull(nightBurstRefusal(warm))
        assertEquals(4, warm.maxNightFrames)
    }
}
