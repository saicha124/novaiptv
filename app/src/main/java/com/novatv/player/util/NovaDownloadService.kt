package com.novatv.player.util

import android.app.Notification
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadNotificationHelper
import androidx.media3.exoplayer.offline.DownloadService
import com.novatv.player.R

@UnstableApi
class NovaDownloadService : DownloadService(1) {

    private val notificationHelper by lazy {
        DownloadNotificationHelper(this, NOTIFICATION_CHANNEL)
    }

    override fun onCreate() {
        super.onCreate()
        OfflineDownloads.ensureChannel(this)
    }

    override fun getDownloadManager(): androidx.media3.exoplayer.offline.DownloadManager =
        OfflineDownloads.downloadManager(this)

    override fun getScheduler(): androidx.media3.exoplayer.scheduler.Scheduler? = null

    override fun getForegroundNotification(
        downloads: MutableList<Download>,
        notMetRequirements: Int
    ): Notification =
        notificationHelper.buildProgressNotification(
            this,
            R.drawable.ic_launcher,
            null,
            "Téléchargement hors-ligne",
            downloads,
            notMetRequirements
        )

    companion object {
        private const val NOTIFICATION_CHANNEL = "novatv_downloads"
    }
}
