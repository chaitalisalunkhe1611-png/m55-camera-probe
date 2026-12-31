package com.m55.camera.engine

import kotlin.math.abs

/**
 * Publish gate for the accelerometer roll readout. The sensor fires at UI rate and the
 * filtered angle jitters by a few hundredths of a degree, which is far below what the
 * horizon overlay can show. Publishing every event recomposes the HUD for no visible
 * change, so a new value is published only after it moves [MIN_CHANGE_DEG] from the last
 * published one. Comparing with the last *published* value (not the last sample) means a
 * slow drift still arrives once it has moved far enough.
 */
object RollDeadband {
    const val MIN_CHANGE_DEG = 0.1f

    fun shouldPublish(lastPublished: Float, next: Float): Boolean {
        if (!next.isFinite()) return false
        if (!lastPublished.isFinite()) return true
        return abs(next - lastPublished) >= MIN_CHANGE_DEG
    }
}
