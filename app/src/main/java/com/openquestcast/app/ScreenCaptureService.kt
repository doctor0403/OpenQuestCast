package com.openquestcast.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Binder
import android.os.Build
import android.os.IBinder

class ScreenCaptureService : Service() {

    inner class LocalBinder : Binder() {
        fun getService(): ScreenCaptureService = this@ScreenCaptureService
    }

    private val binder = LocalBinder()
    var resultCode: Int = 0
        private set
    var resultData: Intent? = null
        private set
    var mediaProjection: MediaProjection? = null
        private set

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("OpenQuestCast")
            .setContentText("Ready to cast Quest 3 screen")
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .build()
        startForeground(NOTIFICATION_ID, notification)
    }

    fun storePermissionResult(code: Int, data: Intent) {
        resultCode = code
        resultData = data
    }

    fun obtainMediaProjection(): MediaProjection? {
        if (mediaProjection != null) return mediaProjection
        val data = resultData ?: return null
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection = manager.getMediaProjection(resultCode, data)
        return mediaProjection
    }

    fun releaseMediaProjection() {
        runCatching { mediaProjection?.stop() }
        mediaProjection = null
    }

    override fun onDestroy() {
        releaseMediaProjection()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Screen Casting",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    companion object {
        private const val CHANNEL_ID = "openquestcast_channel"
        private const val NOTIFICATION_ID = 1001
    }
}
