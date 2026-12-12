package com.m55.camera.engine

import java.util.concurrent.atomic.AtomicReference

/** Process-wide, not Activity-wide: detached saves may outlive their controller. */
internal object CaptureMemoryLane {
    private val owner = AtomicReference<Any?>(null)
    val busy get() = owner.get() != null || PortraitCapture.inferenceActive
    fun acquire(token: Any) = !PortraitCapture.inferenceActive && owner.compareAndSet(null, token)
    fun release(token: Any) { owner.compareAndSet(token, null) }
}
