package com.vibesave.anime

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build

class VibeSaveApp : Application() {

    companion object {
        const val DOWNLOAD_CHANNEL_ID = "vibesave_downloads"
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                DOWNLOAD_CHANNEL_ID,
                "VibeSave Downloads",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Live progress for local yt-dlp downloads"
                setShowBadge(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }
}
