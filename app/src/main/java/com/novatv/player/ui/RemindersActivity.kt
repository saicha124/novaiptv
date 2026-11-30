package com.novatv.player.ui

import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import com.novatv.player.App
import com.novatv.player.R
import com.novatv.player.data.Repo
import com.novatv.player.databinding.ActivityRemindersBinding
import com.novatv.player.rec.Alarms
import com.novatv.player.ui.adapter.Row
import com.novatv.player.ui.adapter.RowAdapter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class RemindersActivity : AppCompatActivity() {

    private lateinit var binding: ActivityRemindersBinding
    private val repo: Repo by lazy { (application as App).repo }
    private lateinit var adapter: RowAdapter
    private val format = SimpleDateFormat("EEE d MMM · HH:mm", Locale.getDefault())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityRemindersBinding.inflate(layoutInflater)
        setContentView(binding.root)

        adapter = RowAdapter(onClick = { row -> confirmDelete(row.key) })
        binding.reminderList.layoutManager = LinearLayoutManager(this)
        binding.reminderList.adapter = adapter
        binding.btnDone.setOnClickListener { finish() }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        val visibleIds = repo.visibleChannels().map { it.id }.toSet()
        val rows = repo.store.reminders
            .filter { reminder ->
                if (repo.store.hideAdult && com.novatv.player.util.Adult.matches(reminder.channelName)) {
                    false
                } else {
                    visibleIds.isEmpty() || visibleIds.contains(reminder.channelId) || reminder.channelId.isBlank()
                }
            }
            .sortedBy { it.start }
            .map { reminder ->
            Row(
                key = reminder.id,
                title = reminder.title,
                subtitle = "${reminder.channelName} · ${format.format(Date(reminder.start))}",
                badge = "Rappel"
            )
        }
        adapter.submit(rows)
        binding.emptyText.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
        if (rows.isNotEmpty()) binding.reminderList.requestFocus() else binding.btnDone.requestFocus()
    }

    private fun confirmDelete(id: String) {
        val reminder = repo.store.reminders.firstOrNull { it.id == id } ?: return
        AlertDialog.Builder(this)
            .setTitle(reminder.title)
            .setMessage("Supprimer ce rappel ?")
            .setPositiveButton(R.string.delete) { _, _ ->
                Alarms.cancelReminder(this, id)
                repo.store.removeReminder(id)
                refresh()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
