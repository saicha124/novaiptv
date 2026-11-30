package com.novatv.player.rec

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import com.novatv.player.R
import com.novatv.player.data.M3u
import com.novatv.player.data.Recorder
import com.novatv.player.data.Store
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

class RecordingService : Service() {

    companion object {
        const val ACTION_START = "com.novatv.player.RECORD_START"
        const val ACTION_STOP = "com.novatv.player.RECORD_STOP"
        const val EXTRA_URL = "url"
        const val EXTRA_NAME = "name"
        const val EXTRA_DURATION = "duration_ms"
        private const val CHANNEL_ID = "novatv_recording"
        private const val NOTIFICATION_ID = 42

        @Volatile
        var running: Boolean = false
            private set

        fun start(
            context: Context,
            url: String,
            name: String,
            durationMs: Long = Long.MAX_VALUE
        ) {
            val intent = Intent(context, RecordingService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_URL, url)
                .putExtra(EXTRA_NAME, name)
                .putExtra(EXTRA_DURATION, durationMs)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, RecordingService::class.java)
                .setAction(ACTION_STOP)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }

    private lateinit var store: Store
    private var recorder: Recorder? = null
    private var worker: Thread? = null

    override fun onCreate() {
        super.onCreate()
        store = Store(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopRecording()
            ACTION_START -> {
                val url = intent.getStringExtra(EXTRA_URL).orEmpty()
                val name = intent.getStringExtra(EXTRA_NAME).orEmpty().ifBlank { "Enregistrement" }
                val duration = intent.getLongExtra(EXTRA_DURATION, Long.MAX_VALUE)
                if (url.isNotBlank()) startRecording(url, name, duration)
            }
        }
        return START_NOT_STICKY
    }

    private fun startRecording(url: String, name: String, durationMs: Long) {
        if (running) return
        val dir = store.recordingsDir()
        val stamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())
        val safeName = name.replace(Regex("[^\\p{L}\\p{N} _-]"), "").trim().ifBlank { "Enregistrement" }
        val target = File(dir, "${safeName}_$stamp.ts")

        store.activeRecPath = target.absolutePath
        store.activeRecName = safeName
        store.activeRecStart = System.currentTimeMillis()
        running = true

        startForegroundCompat(name)

        val rec = Recorder(
            okhttp3.OkHttpClient.Builder()
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .build()
        )
        recorder = rec
        val endTime = if (durationMs == Long.MAX_VALUE) Long.MAX_VALUE
        else System.currentTimeMillis() + durationMs
        worker = Thread({
            rec.record(url, target, endTime)
            running = false
            store.activeRecPath = ""
            store.activeRecName = ""
            store.activeRecStart = 0L
            stopForegroundCompat()
            stopSelf()
        }, "novatv-recorder").apply { isDaemon = true }
        worker?.start()
    }

    private fun stopRecording() {
        recorder?.stop()
        store.activeRecPath = ""
        store.activeRecName = ""
        store.activeRecStart = 0L
        running = false
        stopForegroundCompat()
        stopSelf()
    }

    private fun startForegroundCompat(name: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        "Enregistrements",
                        NotificationManager.IMPORTANCE_LOW
                    )
                )
            }
        }
        val notification = buildNotification(name)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(name: String): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, com.novatv.player.ui.MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, RecordingService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return androidx.core.app.NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_record)
            .setContentTitle("Enregistrement en cours")
            .setContentText(name)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(0, "Arrêter", stop)
            .build()
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        recorder?.stop()
        super.onDestroy()
    }
}
