package com.novatv.player.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import com.novatv.player.App
import com.novatv.player.R
import com.novatv.player.data.Catchup
import com.novatv.player.data.Repo
import com.novatv.player.databinding.ActivityReplayBinding
import com.novatv.player.model.Channel
import com.novatv.player.model.Program
import com.novatv.player.ui.adapter.ChannelAdapter
import com.novatv.player.ui.adapter.ChannelRow
import com.novatv.player.ui.adapter.ProgramLineAdapter
import com.novatv.player.util.Parental
import com.novatv.player.util.formatDay
import com.novatv.player.util.startOfDay
import java.util.Locale

class ReplayActivity : AppCompatActivity() {

    private lateinit var binding: ActivityReplayBinding
    private val repo: Repo by lazy { (application as App).repo }

    private lateinit var channelAdapter: ChannelAdapter
    private lateinit var programAdapter: ProgramLineAdapter

    private var channels: List<Channel> = emptyList()
    private var selected: Channel? = null
    private var dayStart: Long = startOfDay()
    private val dayChips = ArrayList<TextView>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityReplayBinding.inflate(layoutInflater)
        setContentView(binding.root)

        channels = repo.catchupChannels().ifEmpty { repo.visibleChannels() }
        binding.replayCount.text = "${channels.size} chaînes"
        binding.replayHint.text = getString(R.string.replay_hint)

        channelAdapter = ChannelAdapter(onClick = { row -> select(row.channel) })
        binding.replayChannels.layoutManager = LinearLayoutManager(this)
        binding.replayChannels.adapter = channelAdapter

        programAdapter = ProgramLineAdapter { program -> play(program) }
        binding.programList.layoutManager = LinearLayoutManager(this)
        binding.programList.adapter = programAdapter

        buildDayChips()

        if (channels.isEmpty()) {
            binding.replayChannel.text = getString(R.string.no_channels)
            binding.replayHint.visibility = View.VISIBLE
            return
        }
        channelAdapter.submit(
            channels.map { channel -> ChannelRow(channel, channel.group, false) }
        )
        select(channels.first())
        binding.replayChannels.requestFocus()
    }

    private fun buildDayChips() {
        binding.dayChips.removeAllViews()
        dayChips.clear()
        val today = startOfDay()
        for (offset in 0..6) {
            val day = today - offset * 24 * 60 * 60 * 1000L
            val label = when (offset) {
                0 -> "Aujourd'hui"
                1 -> "Hier"
                else -> formatDay(day)
            }
            val chip = tvButton(label)
            chip.setOnClickListener {
                dayStart = day
                highlightDay(day)
                renderPrograms()
                binding.programList.requestFocus()
            }
            dayChips.add(chip)
            binding.dayChips.addView(chip)
        }
        highlightDay(dayStart)
    }

    private fun highlightDay(day: Long) {
        val today = startOfDay()
        dayChips.forEachIndexed { index, chip ->
            val chipDay = today - index * 24 * 60 * 60 * 1000L
            chip.setChipSelected(chipDay == day)
        }
    }

    private fun select(channel: Channel) {
        selected = channel
        binding.replayChannel.text = channel.name
        val days = channel.catchupDays
        binding.replayMode.text = when {
            channel.catchupSource.isNotBlank() -> "Archive du fournisseur"
            days > 0 -> "Replay sur $days jour(s)"
            else -> "Replay indisponible"
        }
        renderPrograms()
    }

    private fun renderPrograms() {
        val channel = selected ?: return
        if (!Catchup.available(channel)) {
            programAdapter.submit(emptyList())
            binding.replayHint.text = getString(R.string.replay_unavailable)
            return
        }
        val now = System.currentTimeMillis()
        var programs = repo.programsForDay(channel, dayStart)
            .filter { it.stop <= now + 60_000L }
        if (programs.isEmpty()) {
            programs = hourlySlots()
            binding.replayHint.text = getString(R.string.replay_no_epg)
        } else {
            binding.replayHint.text = getString(R.string.replay_hint)
        }
        programAdapter.submit(programs)
    }

    private fun hourlySlots(): List<Program> {
        val now = System.currentTimeMillis()
        val output = ArrayList<Program>()
        for (hour in 0 until 24) {
            val start = dayStart + hour * 60 * 60 * 1000L
            val stop = start + 60 * 60 * 1000L
            if (stop > now) break
            output.add(
                Program(
                    start = start,
                    stop = stop,
                    title = String.format(Locale.getDefault(), "Créneau %02d:00 - %02d:00", hour, hour + 1)
                )
            )
        }
        return output.reversed()
    }

    private fun play(program: Program) {
        val channel = selected ?: return
        val url = repo.catchupUrl(channel, program)
        if (url.isNullOrBlank()) {
            Toast.makeText(this, R.string.replay_unavailable, Toast.LENGTH_SHORT).show()
            return
        }
        Parental.gate(this, repo, channel) {
            startActivity(
                Intent(this, PlayerActivity::class.java)
                    .putExtra(PlayerActivity.EXTRA_URL, url)
                    .putExtra(PlayerActivity.EXTRA_TITLE, "${channel.name} · ${program.title}")
            )
        }
    }
}
