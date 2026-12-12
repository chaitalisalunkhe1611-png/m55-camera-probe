package com.m55.camera.night

import java.nio.ByteBuffer

object RawCorrections {
    init { System.loadLibrary("m55_night") }
    fun hotPixels(raw: ByteBuffer, width: Int, height: Int) {
        require(raw.isDirect && width in 16..4096 && height in 16..4096 && raw.remaining() == width*height*2)
        check(nativeHotPixels(raw.slice(), width, height)) { "Hot pixel correction failed" }
    }
    private external fun nativeHotPixels(raw: ByteBuffer, width: Int, height: Int): Boolean
}
