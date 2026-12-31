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
        mirrorFrontPhotos = prefs.getBoolean("mirror_front", true),
    )

    fun selected(video: VideoState): VideoState {
        val quality = read("quality", VideoQuality.FHD30)
        val codec = read("codec", VideoCodec.AVC)
        return video.select(quality, codec)
    }

    fun changed(old: CameraEngineState, next: CameraEngineState) {
        if (old.captureFormat == next.captureFormat && old.localToneMappingEnabled == next.localToneMappingEnabled &&
            old.hotPixelCorrection == next.hotPixelCorrection && old.aebFusionEnabled == next.aebFusionEnabled &&
            old.mirrorFrontPhotos == next.mirrorFrontPhotos &&
            old.video.format == next.video.format) return
        val edit = prefs.edit().putString("format", next.captureFormat.name)
            .putBoolean("ltm", next.localToneMappingEnabled).putBoolean("hot_pixels", next.hotPixelCorrection)
            .putBoolean("aeb_hdr", next.aebFusionEnabled).putBoolean("mirror_front", next.mirrorFrontPhotos)
        next.video.format?.let { edit.putString("quality", it.quality.name).putString("codec", it.codec.name) }
        edit.apply()
    }
}
