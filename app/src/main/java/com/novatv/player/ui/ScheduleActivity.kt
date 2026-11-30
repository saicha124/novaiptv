package com.novatv.player.ui

import android.os.Bundle
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.novatv.player.App
import com.novatv.player.R
import com.novatv.player.data.Repo
import com.novatv.player.data.ScheduledRecord
import com.novatv.player.databinding.ActivityScheduleBinding
import com.novatv.player.rec.Alarms
import com.novatv.player.util.formatDay
import com.novatv.player.util.startOfDay
import java.util.Calendar
import java.util.Locale
import java.util.UUID

/** Enregistrement personnalisé : date, heure, durée, répétition et nom. */
class ScheduleActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_CHANNEL_ID = "channel_id"
        const val EXTRA_START = "start"
        const val EXTRA_DURATION_MIN = "duration_min"
        private val DAY_LABELS = arrayOf("Lun", "Mar", "Mer", "Jeu", "Ven", "Sam", "Dim")
    }

    private lateinit var binding: ActivityScheduleBinding
    private val repo: Repo by lazy { (application as App).repo }
    private lateinit var channelId: String
    private lateinit var channelName: String
    private lateinit var channelUrl: String

    private var dayOffset = 0
    private var hour = 20
    private var minute = 0
    private var durationMin = 60
    private var repeatMask = 0
    private val chips = ArrayList<TextView>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityScheduleBinding.inflate(layoutInflater)
        setContentView(binding.root)

        channelId = intent.getStringExtra(EXTRA_CHANNEL_ID).orEmpty()
        val channel = repo.channelById(channelId)
        channelName = channel?.name.orEmpty().ifBlank { "Chaîne" }
        channelUrl = channel?.url.orEmpty()

        val now = Calendar.getInstance()
        hour = now.get(Calendar.HOUR_OF_DAY)
        minute = ((now.get(Calendar.MINUTE) / 5) * 5 + 5).let { if (it >= 60) 0 else it }
        if (minute == 0 && now.get(Calendar.MINUTE) >= 55) hour = (hour + 1) % 24

        val requestedStart = intent.getLongExtra(EXTRA_START, 0L)
        val requestedDuration = intent.getIntExtra(EXTRA_DURATION_MIN, 0)
        if (requestedStart > 0L) {
            val target = Calendar.getInstance().apply { timeInMillis = requestedStart }
            val dayDiff = ((startOfDay(requestedStart) - startOfDay()) / (24L * 60L * 60L * 1000L)).toInt()
            dayOffset = dayDiff.coerceIn(0, 14)
            hour = target.get(Calendar.HOUR_OF_DAY)
            minute = target.get(Calendar.MINUTE)
        }
        if (requestedDuration > 0) durationMin = requestedDuration.coerceIn(15, 24 * 60)

        binding.channelLabel.text = "$channelName · ${repo.store.sourceMode.uppercase(Locale.ROOT)}"
        binding.scheduleName.setText(channelName)
        binding.btnSchedule.setOnClickListener { save() }
        binding.btnCancel.setOnClickListener { finish() }

        binding.btnDayMinus.setOnClickListener { dayOffset = (dayOffset - 1).coerceAtLeast(0); render() }
        binding.btnDayPlus.setOnClickListener { dayOffset = (dayOffset + 1).coerceAtMost(14); render() }
        binding.btnHourMinus.setOnClickListener { hour = (hour + 23) % 24; render() }
        binding.btnHourPlus.setOnClickListener { hour = (hour + 1) % 24; render() }
        binding.btnMinMinus.setOnClickListener { minute = (minute + 55) % 60; render() }
        binding.btnMinPlus.setOnClickListener { minute = (minute + 5) % 60; render() }
        binding.btnDurMinus.setOnClickListener {
            durationMin = (durationMin - 15).coerceAtLeast(15); render()
        }
        binding.btnDurPlus.setOnClickListener {
            durationMin = (durationMin + 15).coerceAtMost(24 * 60); render()
        }

        buildRepeatChips()
        render()
        binding.btnSchedule.requestFocus()
    }

    private fun buildRepeatChips() {
        binding.repeatChips.removeAllViews()
        chips.clear()
        DAY_LABELS.forEachIndexed { index, label ->
            val chip = tvButton(label)
            chip.setOnClickListener {
                repeatMask = repeatMask xor (1 shl index)
                render()
            }
            chips.add(chip)
            binding.repeatChips.addView(chip)
        }
    }

    private fun render() {
        val day = startOfDay() + dayOffset * 24L * 60L * 60L * 1000L
        binding.dayText.text = if (dayOffset == 0) "Aujourd'hui" else formatDay(day)
        binding.hourText.text = String.format(Locale.getDefault(), "%02d h", hour)
        binding.minText.text = String.format(Locale.getDefault(), "%02d", minute)
        binding.durText.text = when {
            durationMin >= 60 -> "${durationMin / 60} h ${durationMin % 60} min".replace(" 0 min", "")
            else -> "$durationMin min"
        }
        chips.forEachIndexed { index, chip -> chip.setChipSelected(repeatMask and (1 shl index) != 0) }
    }

    private fun startTime(): Long {
        val calendar = Calendar.getInstance()
        calendar.timeInMillis = startOfDay()
        calendar.add(Calendar.DAY_OF_YEAR, dayOffset)
        calendar.set(Calendar.HOUR_OF_DAY, hour)
        calendar.set(Calendar.MINUTE, minute)
        calendar.set(Calendar.SECOND, 0)
        calendar.set(Calendar.MILLISECOND, 0)
        return calendar.timeInMillis
    }

    private fun save() {
        if (channelUrl.isBlank()) {
            Toast.makeText(this, "Chaîne indisponible", Toast.LENGTH_SHORT).show()
            return
        }
        val name = binding.scheduleName.text.toString().trim().ifBlank { channelName }
        var start = startTime()
        val record = ScheduledRecord(
            id = UUID.randomUUID().toString().take(8),
            channelId = channelId,
            name = name,
            url = channelUrl,
            start = start,
            durationMin = durationMin,
            repeatMask = repeatMask
        )
        if (repeatMask != 0) {
            start = Alarms.nextOccurrence(record)
        } else if (start <= System.currentTimeMillis() + 10_000L) {
            Toast.makeText(this, "Choisissez une date et une heure à venir", Toast.LENGTH_SHORT).show()
            return
        }
        val saved = record.copy(start = start)
        repo.store.addScheduled(saved)
        Alarms.scheduleRecording(this, saved)
        Toast.makeText(this, "Enregistrement programmé", Toast.LENGTH_SHORT).show()
        finish()
    }
}
