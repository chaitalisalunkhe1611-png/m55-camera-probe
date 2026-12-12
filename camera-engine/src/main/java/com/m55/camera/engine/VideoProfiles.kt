package com.m55.camera.engine

import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.media.CamcorderProfile
import android.media.EncoderProfiles
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaRecorder
import android.util.Size
import android.view.SurfaceHolder

/** Regular Camera2 sessions only. A constrained high-speed tuple is not a regular FPS range. */
internal object VideoProfiles {
    fun query(chars: CameraCharacteristics, caps: LensCapabilities): List<VideoFormat> {
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return emptyList()
        val preview = caps.videoPreviewSize ?: return emptyList()
        val sizes = map.getOutputSizes(MediaRecorder::class.java).orEmpty()
        val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES).orEmpty()
        val previewNs = map.getOutputMinFrameDuration(SurfaceHolder::class.java, preview)
        val analysisNs = caps.videoAnalysisSize?.let {
            map.getOutputMinFrameDuration(ImageFormat.YUV_420_888, it)
        } ?: 0L
        val hardware = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter {
            it.isEncoder && it.isHardwareAccelerated && !it.isAlias
        }
        return buildList {
            for (quality in VideoQuality.entries) {
                val size = Size(quality.width, quality.height)
                if (size !in sizes || !quality.fitsStream(previewNs) ||
                    ranges.none { it.lower == quality.fps && it.upper == quality.fps }
                ) continue
                val duration = runCatching { map.getOutputMinFrameDuration(MediaRecorder::class.java, size) }
                    .getOrNull() ?: continue
                if (!quality.fitsStream(duration)) continue
                val level = if (quality == VideoQuality.UHD30) CamcorderProfile.QUALITY_2160P
                    else CamcorderProfile.QUALITY_1080P
                val profiles = runCatching { CamcorderProfile.getAll(caps.cameraId, level) }
                    .getOrNull()?.videoProfiles.orEmpty().filter {
                        it.width == size.width && it.height == size.height && it.frameRate >= quality.fps &&
                            it.bitDepth == 8 && it.hdrFormat == EncoderProfiles.VideoProfile.HDR_NONE && it.bitrate > 0
                    }
                if (profiles.isEmpty()) continue
                for (codec in VideoCodec.entries) {
                    val mime = if (codec == VideoCodec.AVC) MediaFormat.MIMETYPE_VIDEO_AVC
                        else MediaFormat.MIMETYPE_VIDEO_HEVC
                    val encoder = hardware.firstNotNullOfOrNull { info ->
                        runCatching {
                            val c = info.getCapabilitiesForType(mime)
                            if (MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface !in c.colorFormats) null
                            else c.videoCapabilities?.takeIf {
                                it.areSizeAndRateSupported(size.width, size.height, quality.fps.toDouble())
                            }
                        }.getOrNull()
                    } ?: continue
                    // A device can expose a single default camcorder codec and a second HW encoder.
                    val nominal = profiles.firstOrNull { it.mediaType == mime }?.bitrate ?: profiles.first().bitrate
                    val bitrates = encoder.bitrateRange
                    add(VideoFormat(quality, codec, nominal, bitrates.lower, bitrates.upper, quality.fitsStream(analysisNs)))
                }
            }
        }
    }
}
