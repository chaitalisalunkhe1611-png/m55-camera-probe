package com.m55.camera.engine

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import android.util.Log
import java.util.concurrent.Executor

/** Battery thresholds are conservative app policy, not Samsung thermal limits. */
data class ThermalGuardState(
    val thermalStatus: Int = PowerManager.THERMAL_STATUS_NONE,
    val batteryTempC: Float = 0f,
    val batteryPercent: Int = 100,
) {
    val isThrottled get() = thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE || batteryTempC >= 41f
    val burstBlocked get() = thermalStatus >= PowerManager.THERMAL_STATUS_CRITICAL || batteryTempC >= 45f
    val maxNightFrames get() = if (isThrottled) 4 else 8
    val statusLabel get() = when {
        burstBlocked -> "CRITICAL"
        thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE || batteryTempC >= 43f -> "HOT"
        isThrottled || batteryTempC >= 39f -> "WARM"
        else -> "COOL"
    }

    fun blocksVideo(quality: VideoQuality): Boolean = burstBlocked ||
        (quality.width >= 3840 && (thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE || batteryTempC >= 43f))
}

/**
 * One admission rule for every multi-frame capture (Night, AEB, Sharpest, Focus Bracket,
 * Long Exposure): refused at CRITICAL / hot battery, before any spool or sensor request.
 * Single-frame Photo and Portrait are not bursts and stay allowed. Evaluated on a fresh
 * reading. Returns the user-facing refusal, or null when the capture may start.
 *
 * Why AEB matches Night: both run a multi-frame sensor sequence and an NEON merge/fusion
 * whose work is deferred to the durable queue. That queue only claims jobs below SEVERE,
 * so refusing new bursts at CRITICAL keeps the device from adding sensor load while the
 * deferred work is still waiting to run.
 */
internal fun burstRefusal(mode: CaptureMode, thermal: ThermalGuardState): String? {
    val multiFrame = when (mode) {
        CaptureMode.NIGHT, CaptureMode.AEB, CaptureMode.SHARPEST,
        CaptureMode.FOCUS_BRACKET, CaptureMode.LONG_EXPOSURE -> true
        else -> false
    }
    return if (multiFrame && thermal.burstBlocked) "Too hot for ${mode.label} · cool down first" else null
}

/** Registration, refresh and notifications all run on the camera queue. */
internal class ThermalGuard(private val context: Context, private val onChange: (ThermalGuardState) -> Unit) {
    private val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    private var registered = false
    private val listener = PowerManager.OnThermalStatusChangedListener { status ->
        if (registered) onChange(read(status))
    }

    fun start(executor: Executor) {
        if (registered) return
        runCatching {
            power.addThermalStatusListener(executor, listener)
            registered = true
        }.onFailure { Log.w(DeviceProfile.LOG_TAG, "Thermal listener unavailable; polling", it) }
    }

    fun stop() {
        if (!registered) return
        registered = false
        runCatching { power.removeThermalStatusListener(listener) }
    }

    fun refresh() = read(runCatching { power.currentThermalStatus }.getOrDefault(PowerManager.THERMAL_STATUS_NONE))

    private fun read(status: Int): ThermalGuardState {
        val battery = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val temp = battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, 100) ?: 100
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        return ThermalGuardState(status, temp / 10f, (level * 100 / scale.coerceAtLeast(1)).coerceIn(0, 100))
    }
}
