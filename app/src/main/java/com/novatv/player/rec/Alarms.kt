package com.novatv.player.rec

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.novatv.player.data.ReminderItem
import com.novatv.player.data.ScheduledRecord
import com.novatv.player.util.Adult
import java.util.Calendar

/** Programme les alarmes d'enregistrement et de rappel. */
object Alarms {

    const val ACTION_RECORD = "com.novatv.player.ALARM_RECORD"
    const val ACTION_REMIND = "com.novatv.player.ALARM_REMIND"

    private fun pendingIntent(context: Context, action: String, id: String): PendingIntent {
        val intent = Intent(context, AlarmReceiver::class.java)
            .setAction(action)
            .putExtra("id", id)
        var flags = PendingIntent.FLAG_UPDATE_CURRENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags = flags or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getBroadcast(context, (action + id).hashCode(), intent, flags)
    }

    private fun set(context: Context, at: Long, action: String, id: String) {
        if (at <= System.currentTimeMillis()) return
        val manager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = pendingIntent(context, action, id)
        val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            manager.canScheduleExactAlarms()
        runCatching {
            if (canExact) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent)
                } else {
                    manager.setExact(AlarmManager.RTC_WAKEUP, at, intent)
                }
            } else {
                manager.set(AlarmManager.RTC_WAKEUP, at, intent)
            }
        }
    }

    private fun cancel(context: Context, action: String, id: String) {
        val manager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        manager.cancel(pendingIntent(context, action, id))
    }

    fun scheduleRecording(context: Context, record: ScheduledRecord) {
        cancel(context, ACTION_RECORD, record.id)
        if (!record.enabled) return
        set(context, record.start, ACTION_RECORD, record.id)
    }

    fun cancelRecording(context: Context, id: String) = cancel(context, ACTION_RECORD, id)

    fun scheduleReminder(context: Context, reminder: ReminderItem, leadMin: Int) {
        cancel(context, ACTION_REMIND, reminder.id)
        val at = reminder.start - leadMin * 60_000L
        set(context, at, ACTION_REMIND, reminder.id)
    }

    fun cancelReminder(context: Context, id: String) = cancel(context, ACTION_REMIND, id)

    /** Replanifie toutes les alarmes futures (après redémarrage ou création). */
    fun rescheduleAll(context: Context, store: com.novatv.player.data.Store) {
        store.scheduled.filter { it.enabled }.forEach { scheduleRecording(context, it) }
        store.reminders
            .filter { it.start > System.currentTimeMillis() }
            .filterNot { store.hideAdult && Adult.matches(it.channelName) }
            .forEach { scheduleReminder(context, it, store.reminderLeadMin) }
    }

    /** Prochaine occurrence d'un enregistrement hebdomadaire, ou null. */
    fun nextOccurrence(record: ScheduledRecord): Long {
        if (record.repeatMask == 0) return record.start
        val calendar = Calendar.getInstance()
        calendar.timeInMillis = record.start
        val hour = calendar.get(Calendar.HOUR_OF_DAY)
        val minute = calendar.get(Calendar.MINUTE)
        val now = Calendar.getInstance()
        for (offset in 0..14) {
            val candidate = Calendar.getInstance()
            candidate.timeInMillis = System.currentTimeMillis()
            candidate.add(Calendar.DAY_OF_YEAR, offset)
            candidate.set(Calendar.HOUR_OF_DAY, hour)
            candidate.set(Calendar.MINUTE, minute)
            candidate.set(Calendar.SECOND, 0)
            candidate.set(Calendar.MILLISECOND, 0)
            val dayBit = (candidate.get(Calendar.DAY_OF_WEEK) + 5) % 7
            if (record.repeatMask and (1 shl dayBit) == 0) continue
            if (candidate.timeInMillis <= now.timeInMillis + 30_000L) continue
            return candidate.timeInMillis
        }
        return record.start
    }
}
