package com.m55.camera.engine

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.Surface
import java.io.IOException

/** One MediaRecorder, one surface and one pending row per recording. Camera-thread only. */
internal class VideoRecorder(
    private val context: Context,
    private val options: VideoState,
) {
    private val pending = PendingMedia(context)
    private val clock = RecordingClock()
    private var descriptor: ParcelFileDescriptor? = null
    private var media: SavedMediaInfo? = null
    private var recorder: MediaRecorder? = null
    private var input: Surface? = null
    private var started = false
    private var paused = false
    private var finished = false
    var selectedAudioSourceLabel: String = "none"
        private set
    var recordedDurationMs: Long = 0L
        private set
    val surface: Surface get() = checkNotNull(input)

    fun prepare(id: String, orientation: Int, onFailure: (String) -> Unit) {
        check(recorder == null && !finished)
        check(CaptureMemoryLane.acquire(this)) { "Previous capture is still finishing" }
        val format = checkNotNull(options.format)
        val quality = format.quality
        val item = pending.create("${mediaName(id, "VIDEO")}.mp4", "video/mp4")
        media = item
        val file = context.contentResolver.openFileDescriptor(item.uri, "rw") ?: throw IOException("Cannot open movie")
        descriptor = file
        val mr = MediaRecorder(context)
        recorder = mr
        mr.setOnErrorListener { _, what, extra -> onFailure("Recorder error $what / $extra") }
        mr.setOnInfoListener { _, what, _ ->
            if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED ||
                what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED
            ) onFailure("Recorder limit reached")
        }
        if (options.microphone) {
            check(context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
            // Capability-gated source: UNPROCESSED only when the device
            // advertises it (CDD 5.11), camcorder processing otherwise.
            val property = runCatching {
                context.getSystemService(AudioManager::class.java)
                    ?.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED)
            }.getOrNull()
            val source = AudioSourcePolicy.select(options.unprocessedAudio, property)
            selectedAudioSourceLabel = when (source) {
                MediaRecorder.AudioSource.UNPROCESSED -> "UNPROCESSED"
                else -> "CAMCORDER"
            }
            mr.setAudioSource(source)
        }
        mr.setVideoSource(MediaRecorder.VideoSource.SURFACE)
        mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        mr.setOutputFile(file.fileDescriptor)
        mr.setVideoSize(quality.width, quality.height)
        mr.setVideoFrameRate(quality.fps)
        mr.setVideoEncodingBitRate(format.bitrate(options.bitrate))
        mr.setVideoEncoder(if (format.codec == VideoCodec.HEVC) MediaRecorder.VideoEncoder.HEVC else MediaRecorder.VideoEncoder.H264)
        if (options.microphone) {
            mr.setAudioChannels(1)
            mr.setAudioSamplingRate(48_000)
            mr.setAudioEncodingBitRate(128_000)
            mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
        }
        mr.setOrientationHint(orientation)
        mr.prepare()
        input = mr.surface
        check(surface.isValid) { "Invalid recorder surface" }
    }

    @SuppressLint("MissingPermission") // No audio source for muted clips. Re-check after async session configuration.
    fun start() {
        if (options.microphone && context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("Microphone permission revoked")
        }
        checkNotNull(recorder).start()
        started = true
        clock.resume(SystemClock.elapsedRealtime())
    }

    fun pauseOrResume() {
        check(started)
        val mr = checkNotNull(recorder)
        if (paused) {
            mr.resume()
            clock.resume(SystemClock.elapsedRealtime())
        } else {
            mr.pause()
            clock.pause(SystemClock.elapsedRealtime())
        }
        paused = !paused
    }

    fun meter(): RecordingMeter {
        val amplitude = when {
            !options.microphone -> null
            paused -> 0
            else -> runCatching { recorder?.maxAmplitude }.getOrNull()
        }
        return clock.meter(SystemClock.elapsedRealtime(), amplitude)
    }

    /** Stop may throw for an immediate tap or failed encoder. Never publish that file. */
    fun finish(save: Boolean): SavedMediaInfo? {
        if (finished) return null
        recordedDurationMs = if (started) clock.elapsedMs(SystemClock.elapsedRealtime()) else 0L
        finished = true
        try {
            return pending.use {
                try {
                    if (started) recorder?.stop()
                } finally {
                    // stop() is documented to throw for clips with no encoded samples.
                    // Reset/release even then; pending.use rolls the row back on every failure.
                    runCatching { recorder?.reset() }
                    runCatching { recorder?.release() }
                    recorder = null
                    runCatching { input?.release() }
                    input = null
                    val file = descriptor
                    descriptor = null
                    file?.use { if (started && save && it.statSize == 0L) throw IOException("Empty recording") }
                }
                if (started && save) {
                    pending.publish()
                    media
                } else null
            }
        } finally { CaptureMemoryLane.release(this) }
    }
}
