package com.novatv.player.ui

import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import com.novatv.player.App
import com.novatv.player.R
import com.novatv.player.data.Repo
import com.novatv.player.databinding.ActivitySchedulesBinding
import com.novatv.player.rec.Alarms
import com.novatv.player.ui.adapter.Row
import com.novatv.player.ui.adapter.RowAdapter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SchedulesActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySchedulesBinding
    private val repo: Repo by lazy { (application as App).repo }
    private lateinit var adapter: RowAdapter
    private val format = SimpleDateFormat("EEE d MMM · HH:mm", Locale.getDefault())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySchedulesBinding.inflate(layoutInflater)
        setContentView(binding.root)

        adapter = RowAdapter(
            onClick = { row -> confirmDelete(row.key) },
            onLongClick = { row -> toggle(row.key) }
        )
        binding.scheduleList.layoutManager = LinearLayoutManager(this)
        binding.scheduleList.adapter = adapter
        binding.btnDone.setOnClickListener { finish() }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        val rows = repo.store.scheduled.sortedBy { it.start }.map { record ->
            val repeat = if (record.repeatMask == 0) {
                "Une seule fois"
            } else {
                val days = arrayOf("Lun", "Mar", "Mer", "Jeu", "Ven", "Sam", "Dim")
                "Répétition : " + days.filterIndexed { index, _ ->
                    record.repeatMask and (1 shl index) != 0
                }.joinToString(" ")
            }
            Row(
                key = record.id,
                title = record.name,
                subtitle = "${format.format(Date(record.start))} · ${record.durationMin} min · $repeat",
                badge = if (record.enabled) "Programmé" else "Désactivé"
            )
        }
        adapter.submit(rows)
        binding.emptyText.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
        if (rows.isNotEmpty()) binding.scheduleList.requestFocus() else binding.btnDone.requestFocus()
    }

    private fun toggle(id: String) {
        val record = repo.store.scheduled.firstOrNull { it.id == id } ?: return
        val updated = record.copy(enabled = !record.enabled)
        repo.store.updateScheduled(updated)
        if (updated.enabled) Alarms.scheduleRecording(this, updated)
        else Alarms.cancelRecording(this, id)
        Toast.makeText(
            this,
            if (updated.enabled) "Enregistrement activé" else "Enregistrement désactivé",
            Toast.LENGTH_SHORT
        ).show()
        refresh()
    }

    private fun confirmDelete(id: String) {
        val record = repo.store.scheduled.firstOrNull { it.id == id } ?: return
        AlertDialog.Builder(this)
            .setTitle(record.name)
            .setMessage("Supprimer cet enregistrement programmé ?")
            .setPositiveButton(R.string.delete) { _, _ ->
                Alarms.cancelRecording(this, id)
                repo.store.removeScheduled(id)
                refresh()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
