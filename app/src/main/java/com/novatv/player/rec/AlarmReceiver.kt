package com.novatv.player.rec

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.novatv.player.R
import com.novatv.player.data.Store
import com.novatv.player.ui.MainActivity
import com.novatv.player.util.Adult
import com.novatv.player.ui.PlayerActivity

/** Reçoit les alarmes : démarre un enregistrement ou affiche un rappel. */
class AlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val store = Store(context)
        val id = intent.getStringExtra("id").orEmpty()
        when (intent.action) {
            Alarms.ACTION_RECORD -> {
                val record = store.scheduled.firstOrNull { it.id == id } ?: return
                if (!record.enabled) return
                RecordingService.start(
                    context,
                    record.url,
                    record.name.ifBlank { "Enregistrement" },
                    record.durationMin * 60_000L
                )
                if (record.repeats()) {
                    val next = Alarms.nextOccurrence(record)
                    val updated = record.copy(start = next)
                    store.updateScheduled(updated)
                    Alarms.scheduleRecording(context, updated)
                } else {
                    store.updateScheduled(record.copy(enabled = false))
                }
            }
            Alarms.ACTION_REMIND -> {
                val reminder = store.reminders.firstOrNull { it.id == id } ?: return
                if (store.hideAdult && Adult.matches(reminder.channelName)) {
                    store.removeReminder(id)
                    return
                }
                if (store.reminderWake) wakeDevice(context)
                notify(context, store, reminder.channelId, reminder.channelName, reminder.url, reminder.title)
                store.removeReminder(id)
            }
            Intent.ACTION_BOOT_COMPLETED, "android.intent.action.QUICKBOOT_POWERON" -> {
                Alarms.rescheduleAll(context, store)
            }
        }
    }

    private fun notify(
        context: Context,
        store: Store,
        channelId: String,
        channelName: String,
        url: String,
        title: String
    ) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (manager.getNotificationChannel(CHANNEL_REMINDER) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_REMINDER,
                        "Rappels de programmes",
                        NotificationManager.IMPORTANCE_HIGH
                    )
                )
            }
        }
        val open = if (store.reminderAction == "watch") {
            Intent(context, PlayerActivity::class.java)
                .putExtra(PlayerActivity.EXTRA_CHANNEL_ID, channelId)
                .putExtra(PlayerActivity.EXTRA_LIST_KEY, "all")
        } else {
            Intent(context, MainActivity::class.java)
        }
        val pending = PendingIntent.getActivity(
            context,
            10,
            open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val popupMs = store.reminderPopupSec.coerceIn(5, 120) * 1000L
        val builder = NotificationCompat.Builder(context, CHANNEL_REMINDER)
            .setSmallIcon(R.drawable.ic_guide)
            .setContentTitle("$channelName · bientôt")
            .setContentText(title)
            .setAutoCancel(true)
            .setTimeoutAfter(popupMs)
            .setContentIntent(pending)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
        if (store.reminderWake) {
            // Affiche le rappel même si l'écran était en veille.
            builder.setFullScreenIntent(pending, true)
            builder.setCategory(NotificationCompat.CATEGORY_ALARM)
        }
        runCatching {
            NotificationManagerCompat.from(context).notify(channelId.hashCode(), builder.build())
        }
    }

    /** Allume l'écran si l'appareil est en veille (réglage « Réveiller l'appareil »). */
    private fun wakeDevice(context: Context) {
        runCatching {
            val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            if (power.isInteractive) return
            @Suppress("DEPRECATION")
            val lock = power.newWakeLock(
                PowerManager.FULL_WAKE_LOCK or
                    PowerManager.ACQUIRE_CAUSES_WAKEUP or
                    PowerManager.ON_AFTER_RELEASE,
                "NovaTV:reminder"
            )
            lock.acquire(15_000L)
        }
    }

    companion object {
        private const val CHANNEL_REMINDER = "novatv_reminders"
    }
}
