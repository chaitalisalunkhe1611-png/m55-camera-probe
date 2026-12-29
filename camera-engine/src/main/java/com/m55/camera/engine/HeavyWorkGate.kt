package com.m55.camera.engine

import java.util.concurrent.Semaphore

/**
 * Process-wide single-lane gate for heavy native work (pass 7 §3A): the
 * durable-queue worker, Portrait rendering and full-resolution look
 * application all take it, so exactly one heavy job runs at a time and RSS
 * peaks cannot stack. Fair (FIFO) so a queued Night job is not starved by
 * repeated portrait looks. This complements `CaptureMemoryLane` (which owns
 * capture-token lifetime); the gate owns *processing* lifetime.
 */
object HeavyWorkGate {
    private val permits = Semaphore(1, true)

    val busy: Boolean get() = permits.availablePermits() == 0

    fun <T> withGate(block: () -> T): T {
        permits.acquire()
        return try {
            block()
        } finally {
            permits.release()
        }
    }
}
