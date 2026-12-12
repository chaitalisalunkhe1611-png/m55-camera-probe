package com.m55.camera.engine

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.os.Handler
import java.util.concurrent.Executor

/**
 * Camera-queue confined. No wait on the queue that must deliver onOpened/onClosed.
 * A close while opening invalidates the callback but keeps its slot until the HAL replies.
 */
internal class CameraConnection(
    private val context: Context,
    private val handler: Handler,
    private val executor: Executor,
    private val changed: () -> Unit,
    private val lost: (String) -> Unit,
) {
    val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var generation = 0L
    private var opening: Long? = null
    private var closing: CameraDevice? = null
    var device: CameraDevice? = null
        private set

    fun ensureOpen(lens: CameraLens): CameraDevice? {
        if (opening != null || closing != null) return null
        device?.let { check(it.id == lens.cameraId); return it }
        if (context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("Camera permission required")
        }
        val ticket = ++generation
        opening = ticket
        try {
            manager.openCamera(lens.cameraId, executor, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (opening != ticket) {
                        camera.close()
                        return
                    }
                    opening = null
                    if (generation != ticket) {
                        closeAndWait(camera)
                        return
                    }
                    device = camera
                    changed()
                }

                override fun onDisconnected(camera: CameraDevice) = fail(camera, "Camera disconnected")
                override fun onError(camera: CameraDevice, error: Int) = fail(camera, "Camera error $error")

                private fun fail(camera: CameraDevice, reason: String) {
                    val wasOpening = opening == ticket
                    if (wasOpening) opening = null
                    when {
                        generation == ticket && (wasOpening || device === camera) -> {
                            device = camera
                            lost(reason) // Owner invalidates requests and closes us before retry.
                        }
                        wasOpening -> closeAndWait(camera)
                        else -> runCatching { camera.close() }
                    }
                }

                override fun onClosed(camera: CameraDevice) {
                    if (closing === camera) {
                        closing = null
                        changed()
                    } else if (device === camera) {
                        device = null
                        lost("Camera closed unexpectedly")
                    }
                }
            })
            handler.postDelayed({
                if (opening == ticket) {
                    opening = null
                    if (generation == ticket) lost("Camera open timed out") else changed()
                }
            }, 6_000L)
        } catch (failure: Throwable) {
            opening = null
            throw failure
        }
        return null
    }

    fun close() {
        generation++
        val old = device ?: return
        device = null
        closeAndWait(old)
    }

    private fun closeAndWait(camera: CameraDevice) {
        closing = camera
        runCatching { camera.close() }
        handler.postDelayed({
            if (closing === camera) {
                closing = null
                changed()
            }
        }, 2_500L)
    }
}
