package com.m55.camera

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import com.m55.camera.engine.DurableQueues
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Foreground service that keeps the durable Night/AEB queue alive while the
 * app is backgrounded (pass 7 §3A). API 35+ uses the `mediaProcessing` type
 * (6 h / 24 h budget); API 34 uses `shortService` (~3 min). Timeout stops the
 * service promptly and marks the queue blocked — jobs stay COMMITTED and
 * resume on the next foreground/enqueue. The service observing an empty
 * queue stops itself; start failures are contained here and by the starter,
 * leaving the in-process worker + startup recovery as the durability net.
 */
class MediaProcessingService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var timeoutHandled = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Saving photos", NotificationManager.IMPORTANCE_LOW),
        )
        scope.launch {
            DurableQueues.active?.uiState?.collectLatest { ui ->
                if (ui.serviceBlocked || ui.pendingCount == 0) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                } else if (!startForegroundSafely(notification(ui.pendingCount))) {
                    stopSelf()
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val ui = DurableQueues.active?.uiState?.value
        if (ui == null || ui.serviceBlocked || ui.pendingCount == 0) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!startForegroundSafely(notification(ui.pendingCount))) {
            stopSelf()
            return START_NOT_STICKY
        }
        DurableQueues.active?.kick()
        return START_NOT_STICKY
    }

    private fun startForegroundSafely(notification: Notification): Boolean {
        val result = runCatching { startForegroundCompat(notification) }
        if (result.isFailure) {
            // startForegroundService() can succeed while the service's
            // startForeground() call is subsequently refused by Android.
            // Do not let that runtime exception crash the camera process.
            Log.w(TAG, "Foreground service start failed", result.exceptionOrNull())
            return false
        }
        return true
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= 35) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING)
        } else {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE)
        }
    }

    private fun notification(pending: Int): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_save)
            .setContentTitle("M55 Camera")
            .setContentText(if (pending <= 1) "Saving photo…" else "Saving $pending photos…")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()

    private fun handleTimeout() {
        // Android 15 can invoke both timeout overloads for shortService.
        if (timeoutHandled) return
        timeoutHandled = true
        DurableQueues.active?.onServiceTimeout()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onTimeout(startId: Int) = handleTimeout()

    @RequiresApi(35)
    override fun onTimeout(startId: Int, foregroundServiceType: Int) = handleTimeout()

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private companion object {
        const val TAG = "MediaProcessingService"
        const val CHANNEL_ID = "m55_saving"
        const val NOTIFICATION_ID = 41
    }
}
