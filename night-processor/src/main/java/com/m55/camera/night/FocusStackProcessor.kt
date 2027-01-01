package com.m55.camera.night

import java.nio.ByteBuffer

class FocusStackProcessor : AutoCloseable {
    private var handle: Long = 0L
    private var width: Int = 0
    private var height: Int = 0

    sealed interface AddResult {
        data object Ok : AddResult
        data object BadRegistration : AddResult
        data object Failed : AddResult
    }

    data class Output(val width: Int, val height: Int, val clamped: Int, val rgba: ByteBuffer)

    @Synchronized
    fun begin(width: Int, height: Int, refIndex: Int, frameCount: Int) {
        close()
        this.width = width
        this.height = height
        handle = nativeBeginStack(width, height, refIndex, frameCount)
        check(handle != 0L) { "Cannot allocate focus stack session" }
    }

    @Synchronized
    fun addFrame(rgba: ByteBuffer, index: Int): AddResult {
        check(handle != 0L) { "Focus stack session not begun" }
        require(rgba.isDirect && rgba.remaining() >= width * height * 4)
        return when (nativeAddFrameStack(handle, rgba.slice(), index)) {
            0 -> AddResult.Ok
            -2 -> AddResult.BadRegistration
            else -> AddResult.Failed
        }
    }

    @Synchronized
    fun finish(): Output? {
        val h = handle
        if (h == 0L) return null
        try {
            val out = ByteBuffer.allocateDirect(width * height * 4)
            val dims = IntArray(3)
            val ok = nativeFinishStack(h, out, dims)
            handle = 0L // native finish consumes the token on every return path
            if (!ok) return null
            out.rewind()
            return Output(dims[0], dims[1], dims[2], out)
        } catch (failure: Throwable) {
            if (handle == h) {
                handle = 0L
                runCatching { nativeCancelStack(h) }
            }
            throw failure
        }
    }

    @Synchronized
    override fun close() {
        if (handle != 0L) {
            nativeCancelStack(handle)
            handle = 0L
        }
    }

    private external fun nativeBeginStack(
        width: Int,
        height: Int,
        refIndex: Int,
        frameCount: Int,
    ): Long

    private external fun nativeAddFrameStack(
        handle: Long,
        rgba: ByteBuffer,
        index: Int,
    ): Int

    private external fun nativeFinishStack(
        handle: Long,
        outRgba: ByteBuffer,
        dims: IntArray,
    ): Boolean

    private external fun nativeCancelStack(handle: Long)

    companion object {
        init {
            System.loadLibrary("m55_night")
        }
    }
}
