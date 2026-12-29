package com.m55.camera

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.annotation.RequiresApi
import com.m55.camera.engine.HapticEngine
import com.m55.camera.engine.ShutterTier
import com.m55.camera.engine.ShutterTierChooser
import kotlinx.coroutines.delay

/**
 * Android-backed [HapticEngine] (pass 7 §3B). Detents and the level snap go
 * through the window view's `performHapticFeedback` (SEGMENT_TICK /
 * SEGMENT_FREQUENT_TICK / CONFIRM, all API 34+ — minSdk is 34). The shutter
 * click walks the tier ladder in [ShutterTierChooser]: API-36 envelope
 * effects when supported, clamped by the vibrator's own limits; otherwise a
 * PRIMITIVE_CLICK composition; otherwise a predefined click. The forbidden
 * `VibrationEffect.Builder` / `WaveformEnvelopeBuilder` shapes are not used.
 */
class AndroidHapticEngine(
    context: Context,
    private val viewProvider: () -> View,
) : HapticEngine {

    private val vibrator: Vibrator? =
        (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator

    @Volatile
    var lastTier: ShutterTier = ShutterTier.PREDEFINED
        private set

    override fun detent(dense: Boolean) {
        runCatching {
            viewProvider().performHapticFeedback(
                if (dense) HapticFeedbackConstants.SEGMENT_FREQUENT_TICK
                else HapticFeedbackConstants.SEGMENT_TICK,
            )
        }
    }

    override fun levelSnap() {
        runCatching { viewProvider().performHapticFeedback(HapticFeedbackConstants.CONFIRM) }
    }

    override fun shutterClick(): Int {
        val v = vibrator ?: return 0
        var chosen: Pair<VibrationEffect, Int>? = null
        if (Build.VERSION.SDK_INT >= 36) chosen = envelopeClick(v)
        if (chosen == null) chosen = compositionClick(v)
        if (chosen == null) chosen = predefinedClick()
        val (effect, durationMs) = chosen
        runCatching { v.vibrate(effect) }
        return durationMs
    }

    override suspend fun shutterClickAndAwait() {
        val durationMs = shutterClick()
        if (durationMs > 0) delay(durationMs.toLong())
    }

    /** API 36 envelope tier: peak point then a mandatory intensity-0 end point. */
    @RequiresApi(36)
    private fun envelopeClick(v: Vibrator): Pair<VibrationEffect, Int>? = runCatching {
        if (!v.areEnvelopeEffectsSupported()) return@runCatching null
        val info = v.getEnvelopeEffectInfo() ?: return@runCatching null
        val minMs = info.minControlPointDurationMillis.toLong()
        val maxMs = info.maxControlPointDurationMillis.toLong()
        val maxTotal = info.maxDurationMillis.toLong()
        val peakMs = 45L.coerceIn(minMs, maxMs)
        val tailMs = 25L.coerceIn(minMs, maxMs)
        if (peakMs + tailMs > maxTotal) return@runCatching null
        val effect = VibrationEffect.BasicEnvelopeBuilder()
            .addControlPoint(0f, 0f, 0L)
            .addControlPoint(1f, 0.6f, peakMs)
            .addControlPoint(0f, 0.6f, tailMs)
            .build()
        lastTier = ShutterTier.ENVELOPE
        effect to (peakMs + tailMs).toInt()
    }.getOrNull()

    private fun compositionClick(v: Vibrator): Pair<VibrationEffect, Int>? = runCatching {
        val supported = v.arePrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_CLICK)
        if (supported.isEmpty() || !supported[0]) return@runCatching null
        val durations = v.getPrimitiveDurations(VibrationEffect.Composition.PRIMITIVE_CLICK)
        val duration = durations.firstOrNull()?.coerceIn(1, 500) ?: 30
        val effect = VibrationEffect.startComposition()
            .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 1f, duration)
            .compose()
        lastTier = ShutterTier.COMPOSITION
        effect to duration
    }.getOrNull()

    private fun predefinedClick(): Pair<VibrationEffect, Int> {
        lastTier = ShutterTier.PREDEFINED
        return VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK) to 50
    }
}
