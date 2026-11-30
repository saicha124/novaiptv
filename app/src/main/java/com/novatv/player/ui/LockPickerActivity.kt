package com.novatv.player.ui

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import com.novatv.player.App
import com.novatv.player.R
import com.novatv.player.data.Repo
import com.novatv.player.databinding.ActivityLockBinding
import com.novatv.player.ui.adapter.LockAdapter
import com.novatv.player.ui.adapter.LockRow
import com.novatv.player.util.Parental
import java.util.Locale

class LockPickerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityLockBinding
    private val repo: Repo by lazy { (application as App).repo }
    private lateinit var adapter: LockAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityLockBinding.inflate(layoutInflater)
        setContentView(binding.root)

        adapter = LockAdapter { row -> toggle(row) }
        binding.lockList.layoutManager = LinearLayoutManager(this)
        binding.lockList.adapter = adapter
        binding.btnDone.setOnClickListener { finish() }

        rebuild()
        binding.lockList.requestFocus()
    }

    private fun rebuild() {
        val store = repo.store
        val rows = ArrayList<LockRow>()
        rows.add(LockRow("h:groups", "Catégories", "", false, header = true))
        repo.visibleChannels().groupingBy { it.group }.eachCount().entries
            .sortedBy { it.key.lowercase(Locale.ROOT) }
            .forEach { entry ->
                rows.add(
                    LockRow(
                        key = "g:${entry.key}",
                        title = entry.key,
                        subtitle = "${entry.value} chaînes",
                        locked = store.lockedGroups.contains(entry.key)
                    )
                )
            }
        rows.add(LockRow("h:channels", "Chaînes", "", false, header = true))
        repo.visibleChannels().take(600).forEach { channel ->
            rows.add(
                LockRow(
                    key = "c:${channel.id}",
                    title = repo.displayName(channel),
                    subtitle = channel.group,
                    locked = store.lockedChannels.contains(channel.id)
                )
            )
        }
        adapter.submit(rows)
    }

    private fun toggle(row: LockRow) {
        val store = repo.store
        val currentlyLocked = row.locked
        val apply = {
            if (row.key.startsWith("g:")) {
                val name = row.key.removePrefix("g:")
                val set = store.lockedGroups
                if (currentlyLocked) set.remove(name) else set.add(name)
                store.lockedGroups = set
            } else {
                val id = row.key.removePrefix("c:")
                val set = store.lockedChannels
                if (currentlyLocked) set.remove(id) else set.add(id)
                store.lockedChannels = set
            }
            rebuild()
        }
        if (currentlyLocked && store.parentalEnabled && store.parentalPin.isNotBlank()) {
            Parental.requestPin(this, getString(R.string.locks_unlock)) { apply() }
        } else {
            apply()
        }
    }
}
