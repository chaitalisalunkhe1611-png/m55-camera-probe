package com.m55.camera.engine

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.TotalCaptureResult
import android.media.Image
import android.util.Log
import android.util.Size
import java.nio.ByteBuffer

class FramePairer(
    private val onPairReady: (PairedFrame) -> Unit,
) {
    data class CaptureRequestMeta(
        val cameraId: String,
        val expectRaw: Boolean,
        val jpegOrientation: Int,
        val characteristics: CameraCharacteristics,
    )

    data class RawPayload(
        val size: Size,
        val buffer: ByteBuffer,
        val isPooled: Boolean,
    )

    data class PairedFrame(
        val timestampNs: Long,
        val meta: CaptureRequestMeta,
        val captureResult: TotalCaptureResult,
        val jpegBytes: ByteArray,
        val rawPayload: RawPayload?,
    )

    private class PendingEntry(
        val createdWallMs: Long = System.currentTimeMillis(),
        var meta: CaptureRequestMeta? = null,
        var captureResult: TotalCaptureResult? = null,
        var jpegBytes: ByteArray? = null,
        var rawPayload: RawPayload? = null,
    )

    private val lock = Any()
    private val pending = LinkedHashMap<Long, PendingEntry>()

    private val pooledRawCapacity = 4096 * 3072 * 2
    private var pooledRawBuffer: ByteBuffer? = null
    private var pooledInUse = false

    fun onCaptureStarted(timestampNs: Long, meta: CaptureRequestMeta) {
        val ready = synchronized(lock) {
            pruneStaleLocked()
            val entry = pending.getOrPut(timestampNs) { PendingEntry() }
            entry.meta = meta
            tryExtractReadyLocked(timestampNs, entry)
        }
        ready?.let(onPairReady)
    }

    fun onCaptureCompleted(timestampNs: Long, result: TotalCaptureResult) {
        val ready = synchronized(lock) {
            val entry = pending.getOrPut(timestampNs) { PendingEntry() }
            entry.captureResult = result
            tryExtractReadyLocked(timestampNs, entry)
        }
        ready?.let(onPairReady)
    }

    fun onJpegImageAvailable(image: Image) {
        val timestampNs = image.timestamp
        val bytes = try {
            val buf = image.planes[0].buffer
            ByteArray(buf.remaining()).also { buf.get(it) }
        } finally {
            image.close()
        }

        val ready = synchronized(lock) {
            pruneStaleLocked()
            val entry = pending.getOrPut(timestampNs) { PendingEntry() }
            entry.jpegBytes = bytes
            tryExtractReadyLocked(timestampNs, entry)
        }
        ready?.let(onPairReady)
    }

    fun onRawImageAvailable(image: Image) {
        val timestampNs = image.timestamp
        val payload = try {
            copyRawToDirectBuffer(image)
        } finally {
            image.close()
        }

        val ready = synchronized(lock) {
            pruneStaleLocked()
            val entry = pending.getOrPut(timestampNs) { PendingEntry() }
            entry.rawPayload = payload
            tryExtractReadyLocked(timestampNs, entry)
        }
        ready?.let(onPairReady)
    }

    fun releaseRawPayload(payload: RawPayload?) {
        if (payload == null || !payload.isPooled) return
        synchronized(lock) {
            pooledInUse = false
        }
    }

    fun clearPending() {
        synchronized(lock) {
            for (entry in pending.values) {
                if (entry.rawPayload?.isPooled == true) {
                    pooledInUse = false
                }
            }
            pending.clear()
        }
    }

    private fun copyRawToDirectBuffer(image: Image): RawPayload {
        val width = image.width
        val height = image.height
        val plane = image.planes[0]
        val src = plane.buffer
        val rowStride = plane.rowStride
        val rowBytes = width * 2
        val neededBytes = rowBytes * height

        val (dst, isPooled) = synchronized(lock) {
            if (!pooledInUse && neededBytes <= pooledRawCapacity) {
                val buf = pooledRawBuffer ?: ByteBuffer.allocateDirect(pooledRawCapacity).also {
                    pooledRawBuffer = it
                }
                pooledInUse = true
                buf to true
            } else {
                ByteBuffer.allocateDirect(neededBytes) to false
            }
        }

        dst.clear()
        src.rewind()
        if (rowStride == rowBytes) {
            val prevLimit = src.limit()
            src.limit(neededBytes.coerceAtMost(src.capacity()))
            dst.put(src)
            src.limit(prevLimit)
        } else {
            val rowTmp = ByteArray(rowBytes)
            for (row in 0 until height) {
                src.position(row * rowStride)
                src.get(rowTmp, 0, rowBytes)
                dst.put(rowTmp)
            }
        }
        dst.flip()
        return RawPayload(Size(width, height), dst, isPooled)
    }

    private fun tryExtractReadyLocked(timestampNs: Long, entry: PendingEntry): PairedFrame? {
        val meta = entry.meta ?: return null
        val result = entry.captureResult ?: return null
        val jpeg = entry.jpegBytes ?: return null
        if (meta.expectRaw && entry.rawPayload == null) return null

        pending.remove(timestampNs)
        return PairedFrame(
            timestampNs = timestampNs,
            meta = meta,
            captureResult = result,
            jpegBytes = jpeg,
            rawPayload = if (meta.expectRaw) entry.rawPayload else null,
        )
    }

    private fun pruneStaleLocked() {
        val now = System.currentTimeMillis()
        val iterator = pending.entries.iterator()
        while (iterator.hasNext()) {
            val (ts, entry) = iterator.next()
            if (now - entry.createdWallMs > 18_000L) {
                Log.w(DeviceProfile.LOG_TAG, "Pruning stale unpaired capture ts=$ts")
                if (entry.rawPayload?.isPooled == true) {
                    pooledInUse = false
                }
                iterator.remove()
            }
        }
    }
}
