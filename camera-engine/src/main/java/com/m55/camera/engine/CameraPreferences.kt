package com.m55.camera.engine

import android.content.Context

/** Store preferences only. Never restore a permission, active recording, torch or stale capability. */
internal class CameraPreferences(context: Context) {
    private val prefs = context.getSharedPreferences("camera_preferences_v2", Context.MODE_PRIVATE)
    private inline fun <reified T : Enum<T>> read(key: String, fallback: T): T =
        enumValues<T>().firstOrNull { it.name == prefs.getString(key, null) } ?: fallback

    fun initial() = CameraEngineState(
        captureFormat = read("format", CaptureFormat.RAW_AND_JPEG),
        localToneMappingEnabled = prefs.getBoolean("ltm", true),
        hotPixelCorrection = prefs.getBoolean("hot_pixels", false),
        aebFusionEnabled = prefs.getBoolean("aeb_hdr", true),
        colorLook = read("look", ColorLook.ORIGINAL),
        customLookName = prefs.getString("custom_look", null),
        shutterSound = prefs.getBoolean("shutter_sound", true),
    )

    fun selected(video: VideoState): VideoState {
        val quality = read("quality", VideoQuality.FHD30)
        val codec = read("codec", VideoCodec.AVC)
        return video.select(quality, codec)
    }

    fun changed(old: CameraEngineState, next: CameraEngineState) {
        if (old.captureFormat == next.captureFormat && old.localToneMappingEnabled == next.localToneMappingEnabled &&
            old.hotPixelCorrection == next.hotPixelCorrection && old.aebFusionEnabled == next.aebFusionEnabled &&
            old.video.format == next.video.format && old.colorLook == next.colorLook &&
            old.customLookName == next.customLookName && old.shutterSound == next.shutterSound) return
        val edit = prefs.edit()
        for ((key, value) in preferenceValues(next)) {
            when (value) {
                null -> edit.remove(key)
                is Boolean -> edit.putBoolean(key, value)
                else -> edit.putString(key, value.toString())
            }
        }
        edit.apply()
    }
}

/**
 * Every persisted value and its key. Pure so the key set is host-tested: [CameraPreferences.initial]
 * reads each of these keys back, so each one must be written here or it is silently lost on restart.
 * Video quality and codec are written only when a video format is selected.
 */
internal fun preferenceValues(state: CameraEngineState): Map<String, Any?> = buildMap {
    put("format", state.captureFormat.name)
    put("ltm", state.localToneMappingEnabled)
    put("hot_pixels", state.hotPixelCorrection)
    put("aeb_hdr", state.aebFusionEnabled)
    put("look", state.colorLook.name)
    put("custom_look", state.customLookName)
    put("shutter_sound", state.shutterSound)
    state.video.format?.let {
        put("quality", it.quality.name)
        put("codec", it.codec.name)
    }
}
