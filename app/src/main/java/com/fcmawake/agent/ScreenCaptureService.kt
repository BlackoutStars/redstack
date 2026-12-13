package com.fcmawake.agent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat

class ScreenCaptureService : Service() {

    override fun onCreate() {
        super.onCreate()
        createChannel()
        promoteToForeground()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        promoteToForeground()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun promoteToForeground() {
        try {
            val notification = buildNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    1001,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                )
            } else {
                startForeground(1001, notification)
            }
        } catch (_: Exception) {}
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                val mgr = getSystemService(NotificationManager::class.java)
                val channel = NotificationChannel(
                    "redstack_capture",
                    "RedStack Service",
                    NotificationManager.IMPORTANCE_LOW
                )
                mgr?.createNotificationChannel(channel)
            } catch (_: Exception) {}
        }
    }

    private fun buildNotification(): Notification {
        return NotificationCompat.Builder(this, "redstack_capture")
            .setContentTitle("RedStack")
            .setContentText("Remote session ready")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .build()
    }
}
