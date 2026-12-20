package com.m55.camera.engine

import kotlin.math.roundToInt

enum class VideoQuality(val width: Int, val height: Int, val fps: Int, val label: String) {
    FHD30(1920, 1080, 30, "1080p30"),
    FHD60(1920, 1080, 60, "1080p60"),
    UHD30(3840, 2160, 30, "4K30");

    val frameNs get() = 1_000_000_000L / fps
    val halfShutterNs get() = frameNs / 2
    fun fitsStream(durationNs: Long) = durationNs in 1..(frameNs + 1L)
}

enum class VideoCodec(val label: String) { AVC("H.264"), HEVC("H.265") }
enum class Bitrate(val label: String, val scale: Double) {
    STANDARD("Standard", 1.0), HIGH("High", 1.35), PRO("Pro", 1.8)
}
enum class RecordingStage { IDLE, PREPARING, RECORDING, PAUSED, STOPPING }

data class VideoFormat(
    val quality: VideoQuality,
    val codec: VideoCodec,
    val nominalBitrate: Int,
    val minBitrate: Int,
    val maxBitrate: Int,
    val analysisSupported: Boolean,
) {
    fun bitrate(level: Bitrate) = (nominalBitrate * level.scale).roundToInt().coerceIn(minBitrate, maxBitrate)
}

data class VideoState(
    val formats: List<VideoFormat> = emptyList(),
    val format: VideoFormat? = null,
    val bitrate: Bitrate = Bitrate.STANDARD,
    val microphone: Boolean = false,
    val eis: Boolean = false,
    val torch: Boolean = false,
    val flat: Boolean = false,
    val unprocessedAudio: Boolean = false,
    val stage: RecordingStage = RecordingStage.IDLE,
) {
    val active get() = stage == RecordingStage.RECORDING || stage == RecordingStage.PAUSED
    val qualities get() = formats.map { it.quality }.distinct()
    val codecs get() = formats.filter { it.quality == format?.quality }.map { it.codec }

    fun select(quality: VideoQuality, codec: VideoCodec?): VideoState {
        val matching = formats.filter { it.quality == quality }
        val selected = matching.firstOrNull { it.codec == codec } ?: matching.firstOrNull() ?: return this
        return copy(format = selected)
    }
}

data class RecordingMeter(
    val elapsedSeconds: Long = 0L,
    val dbfs: Int? = null,
    val rmsDbfs: Int? = null,
)

/** Monotonic active time; a paused recorder must not accumulate wall time. */
internal class RecordingClock {
    private var started: Long? = null
    private var accumulated = 0L

    fun resume(now: Long) { if (started == null) started = now }
    fun pause(now: Long) {
        accumulated = elapsed(now)
        started = null
    }
    private fun elapsed(now: Long) = accumulated + (started?.let { (now - it).coerceAtLeast(0L) } ?: 0L)
    fun elapsedMs(now: Long) = elapsed(now)

    private val window = ArrayDeque<Int>()

    fun meter(now: Long, amplitude: Int?): RecordingMeter {
        if (amplitude != null) {
            window.addLast(amplitude)
            while (window.size > 8) window.removeFirst()
        }
        val peak = amplitude?.let { AudioLevels.peakDbfs(it) }
        val rms = if (window.isEmpty()) null else AudioLevels.rmsDbfs(window.toIntArray())
        return RecordingMeter(elapsed(now) / 1000L, peak, rms)
    }
}

/** Compressed SDR rendering, not log capture or additional sensor dynamic range. */
internal fun flatSdrCurve() = floatArrayOf(0f, .03f, .02f, .16f, .18f, .46f, .5f, .72f, 1f, .96f)
