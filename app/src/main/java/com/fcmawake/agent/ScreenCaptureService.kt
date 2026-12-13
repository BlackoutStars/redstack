package com.fcmawake.agent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat

class ScreenCaptureService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        promoteToForeground()
        acquireKeepAliveWakeLock()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        promoteToForeground()
        acquireKeepAliveWakeLock()
        val deviceId = DeviceRegistry.getOrCreateDeviceId(applicationContext)
        DeviceRegistry.goOnline(deviceId)
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        val deviceId = DeviceRegistry.getOrCreateDeviceId(applicationContext)
        DeviceRegistry.goOnline(deviceId)
        promoteToForeground()
    }

    override fun onDestroy() {
        releaseKeepAliveWakeLock()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun acquireKeepAliveWakeLock() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "RedStack::KeepAliveLock"
                ).apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire(12 * 60 * 60 * 1000L)
            }
        } catch (_: Exception) {}
    }

    private fun releaseKeepAliveWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {}
    }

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
                    "RedStack Background Service",
                    NotificationManager.IMPORTANCE_LOW
                )
                mgr?.createNotificationChannel(channel)
            } catch (_: Exception) {}
        }
    }

    private fun buildNotification(): Notification {
        return NotificationCompat.Builder(this, "redstack_capture")
            .setContentTitle("RedStack Active")
            .setContentText("Running in background for remote connection")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .build()
    }
}
