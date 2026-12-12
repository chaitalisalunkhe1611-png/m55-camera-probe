package com.m55.camera.engine

/**
 * One bounded join per shutter press, confined to the camera queue. Images have
 * sensor timestamps, not request tags; only the corresponding result supplies
 * the slot. Never associate a RAW with the nth result by arrival order.
 */
internal class FramePairer<Result : Any, Raw : Any, Jpeg : Any>(
    private val expected: List<Expected>,
    val deadlineMs: Long,
) {
    data class Expected(val raw: Boolean, val jpeg: Boolean)
    data class Frame<R, B, J>(val result: R, val raw: B?, val jpeg: J?)

    private class Entry<R, B, J>(var result: R? = null, var raw: B? = null, var jpeg: J? = null)
    private val slots = arrayOfNulls<Long>(expected.size)
    private val entries = mutableMapOf<Long, Entry<Result, Raw, Jpeg>>()
    private var closed = false
    val captured get() = entries.values.count { it.raw != null || it.jpeg != null }

    init {
        require(expected.size in 1..8 && expected.all { it.raw || it.jpeg })
    }

    private fun entry(ts: Long): Entry<Result, Raw, Jpeg> {
        check(!closed && ts > 0L) { "Invalid capture timestamp" }
        return entries.getOrPut(ts) {
            check(entries.size < expected.size) { "Unexpected image timestamp" }
            Entry()
        }
    }

    fun result(ts: Long, index: Int, result: Result) {
        val e = entry(ts)
        check(index in slots.indices && slots[index] == null && e.result == null) { "Duplicate result" }
        slots[index] = ts
        e.result = result
    }

    fun raw(ts: Long, buffer: Raw) {
        val e = entry(ts)
        check(e.raw == null) { "Duplicate RAW" }
        e.raw = buffer
    }

    fun jpeg(ts: Long, buffer: Jpeg) {
        val e = entry(ts)
        check(e.jpeg == null) { "Duplicate JPEG" }
        e.jpeg = buffer
    }

    fun takeReady(nowMs: Long): List<Frame<Result, Raw, Jpeg>>? {
        check(!expire(nowMs)) { "Capture timed out" }
        val frames = slots.mapIndexed { i, ts ->
            val e = entries[ts ?: return null] ?: return null
            val want = expected[i]
            check((want.raw || e.raw == null) && (want.jpeg || e.jpeg == null)) { "Wrong output for frame" }
            if (want.raw && e.raw == null || want.jpeg && e.jpeg == null) return null
            Frame(e.result ?: return null, e.raw, e.jpeg)
        }
        clear()
        return frames
    }

    // Also called from a delayed watchdog: no later image or shutter is needed to evict.
    fun expire(nowMs: Long): Boolean {
        if (closed || nowMs < deadlineMs) return false
        clear()
        return true
    }

    fun clear() {
        closed = true
        entries.clear()
        slots.fill(null)
    }
}
