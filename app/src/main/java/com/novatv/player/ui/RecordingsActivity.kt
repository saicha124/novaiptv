package com.novatv.player.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import com.novatv.player.App
import com.novatv.player.R
import com.novatv.player.data.Repo
import com.novatv.player.databinding.ActivityRecordingsBinding
import com.novatv.player.model.Recording
import com.novatv.player.ui.adapter.RecordingAdapter

class RecordingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityRecordingsBinding
    private val repo: Repo by lazy { (application as App).repo }
    private lateinit var adapter: RecordingAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityRecordingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        adapter = RecordingAdapter(
            onClick = { recording -> play(recording) },
            onLongClick = { recording -> confirmDelete(recording) },
            onDelete = { recording -> confirmDelete(recording) }
        )
        binding.recordingList.layoutManager = LinearLayoutManager(this)
        binding.recordingList.adapter = adapter

        binding.btnSchedules.setOnClickListener {
            startActivity(Intent(this, SchedulesActivity::class.java))
        }
        binding.btnReminders.setOnClickListener {
            startActivity(Intent(this, RemindersActivity::class.java))
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        val list = repo.store.recordings()
        adapter.submit(list)
        val active = repo.store.activeRecName
        if (list.isEmpty()) {
            binding.emptyText.visibility = View.VISIBLE
            binding.emptyText.text = if (active.isNotBlank()) {
                "Enregistrement en cours : $active"
            } else {
                getString(R.string.recordings_empty)
            }
        } else {
            binding.emptyText.visibility =
                if (active.isNotBlank()) View.VISIBLE else View.GONE
            if (active.isNotBlank()) binding.emptyText.text = "Enregistrement en cours : $active"
        }
        if (list.isNotEmpty()) binding.recordingList.requestFocus()
    }

    private fun play(recording: Recording) {
        val uri = Uri.fromFile(java.io.File(recording.path)).toString()
        startActivity(
            Intent(this, PlayerActivity::class.java)
                .putExtra(PlayerActivity.EXTRA_URL, uri)
                .putExtra(PlayerActivity.EXTRA_TITLE, recording.name)
        )
    }

    private fun confirmDelete(recording: Recording) {
        AlertDialog.Builder(this)
            .setTitle(recording.name)
            .setMessage(R.string.delete_recording)
            .setPositiveButton(R.string.delete) { _, _ ->
                repo.store.deleteRecording(recording)
                Toast.makeText(this, R.string.recording_deleted, Toast.LENGTH_SHORT).show()
                refresh()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
