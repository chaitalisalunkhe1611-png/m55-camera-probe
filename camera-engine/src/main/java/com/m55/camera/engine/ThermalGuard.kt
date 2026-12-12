package com.m55.camera.engine

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class ThermalGuardState(
    val thermalStatus: Int = PowerManager.THERMAL_STATUS_NONE,
    val statusLabel: String = "COOL",
    val isThrottled: Boolean = false,
    val burstBlocked: Boolean = false,
    val maxNightFrames: Int = 8,
    val batteryTempC: Float = 0f,
    val batteryPercent: Int = 100,
)

/**
 * Monitors Android PowerManager thermal status + battery temperature on SM-M556B.
 * Automatically throttles Night Mode bursts to 4 frames at >= THERMAL_STATUS_MODERATE.
 */
class ThermalGuard(private val appContext: Context) {

    private val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val _state = MutableStateFlow(readSnapshot(powerManager.currentThermalStatus))
    val state: StateFlow<ThermalGuardState> = _state.asStateFlow()

    private val listener = PowerManager.OnThermalStatusChangedListener { status ->
        val snap = readSnapshot(status)
        _state.value = snap
        Log.i(
            DeviceProfile.LOG_TAG,
            "Thermal status=${snap.statusLabel} ($status), maxNight=${snap.maxNightFrames}, " +
                "bat=${snap.batteryTempC}C (${snap.batteryPercent}%)",
        )
    }

    @Volatile
    private var registered = false

    fun start() {
        if (registered) return
        registered = true
        _state.value = readSnapshot(powerManager.currentThermalStatus)
        runCatching {
            powerManager.addThermalStatusListener(appContext.mainExecutor, listener)
        }
    }

    fun stop() {
        if (!registered) return
        registered = false
        runCatching {
            powerManager.removeThermalStatusListener(listener)
        }
    }

    fun refresh(): ThermalGuardState {
        val snap = readSnapshot(powerManager.currentThermalStatus)
        _state.value = snap
        return snap
    }

    private fun readSnapshot(status: Int): ThermalGuardState {
        var tempC = 0f
        var pct = 100
        runCatching {
            val intent = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if (intent != null) {
                val rawTemp = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0)
                tempC = rawTemp / 10f
                val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
                if (level >= 0 && scale > 0) {
                    pct = (level * 100) / scale
                }
            }
        }

        val (label, throttled, blocked, maxFrames) = when {
            status >= PowerManager.THERMAL_STATUS_CRITICAL -> Quad("CRITICAL", true, true, 4)
            status == PowerManager.THERMAL_STATUS_SEVERE -> Quad("HOT 4F", true, false, 4)
            status == PowerManager.THERMAL_STATUS_MODERATE -> Quad("WARM 4F", true, false, 4)
            status == PowerManager.THERMAL_STATUS_LIGHT -> Quad("LIGHT", false, false, 8)
            else -> Quad("COOL", false, false, 8)
        }

        return ThermalGuardState(
            thermalStatus = status,
            statusLabel = label,
            isThrottled = throttled,
            burstBlocked = blocked,
            maxNightFrames = maxFrames,
            batteryTempC = tempC,
            batteryPercent = pct,
        )
    }

    private data class Quad(
        val label: String,
        val throttled: Boolean,
        val blocked: Boolean,
        val maxFrames: Int,
    )
}
