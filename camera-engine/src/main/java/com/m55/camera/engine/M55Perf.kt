package com.m55.camera.engine

import android.os.Debug
import android.util.Log
import kotlin.math.log2

/** One-line, local-only capture telemetry. It neither requests permissions nor sends data off-device. */
internal object M55Perf {
    data class Event(
        val mode: String,
        val lensId: String,
        val resolution: String,
        val frameCount: Int?,
        val noiseProfiles: Int,
        val thermalLevel: String,
        val exposureTimeNs: Long? = null,
        val iso: Int? = null,
        val audioSource: String = "none",
        val nativeMergeDemosaicMs: Long? = null,
        val nativePortraitMs: Long? = null,
        val heapUsedKb: Long? = null,
        val pssKb: Int? = null,
    )

    /** Pure formatter so log shape and null/number handling are unit-testable. */
    fun format(event: Event): String {
        val exposure = event.exposureTimeNs?.takeIf { it > 0L }
        val isoValue = event.iso?.takeIf { it > 0 }
        val ev100 = if (exposure != null && isoValue != null) {
            log2(100_000_000_000.0 / (exposure.toDouble() * isoValue))
        } else null
        fun token(value: String) = value.replace(Regex("[^A-Za-z0-9_.-]"), "_")
        fun number(value: Number?) = value?.toString() ?: "na"
        return listOf(
            "M55Perf",
            "mode=${token(event.mode)}",
            "lens=${token(event.lensId)}",
            "resolution=${token(event.resolution)}",
            "frames=${number(event.frameCount)}",
            "noiseProfiles=${event.noiseProfiles.coerceAtLeast(0)}",
            "thermal=${token(event.thermalLevel)}",
            "exposure_ns=${number(exposure)}",
            "iso=${number(isoValue)}",
            "ev100=${ev100?.let { "%.2f".format(java.util.Locale.US, it) } ?: "na"}",
            "audio=${token(event.audioSource)}",
            "native_merge_demosaic_ms=${number(event.nativeMergeDemosaicMs)}",
            "native_portrait_ms=${number(event.nativePortraitMs)}",
            "heap_used_kb=${number(event.heapUsedKb)}",
            "pss_kb=${number(event.pssKb)}",
        ).joinToString(" ")
    }

    /** Capture a lightweight process heap/PSS snapshot immediately before logging. */
    fun emit(event: Event) {
        val memory = runCatching {
            val info = Debug.MemoryInfo()
            Debug.getMemoryInfo(info)
            val runtime = Runtime.getRuntime()
            Event(
                mode = event.mode,
                lensId = event.lensId,
                resolution = event.resolution,
                frameCount = event.frameCount,
                noiseProfiles = event.noiseProfiles,
                thermalLevel = event.thermalLevel,
                exposureTimeNs = event.exposureTimeNs,
                iso = event.iso,
                audioSource = event.audioSource,
                nativeMergeDemosaicMs = event.nativeMergeDemosaicMs,
                nativePortraitMs = event.nativePortraitMs,
                heapUsedKb = (runtime.totalMemory() - runtime.freeMemory()) / 1024L,
                pssKb = info.getTotalPss(),
            )
        }.getOrElse { event }
        Log.i(DeviceProfile.LOG_TAG, format(memory))
    }
}
