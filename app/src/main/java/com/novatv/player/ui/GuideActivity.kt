package com.novatv.player.ui

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.novatv.player.App
import com.novatv.player.R
import com.novatv.player.data.Repo
import com.novatv.player.databinding.ActivityGuideBinding
import com.novatv.player.model.Channel
import com.novatv.player.model.Program
import com.novatv.player.ui.adapter.GuideAdapter
import com.novatv.player.ui.adapter.GuideEntry
import com.novatv.player.ui.adapter.ScrollSync
import com.novatv.player.ui.adapter.TimeAdapter
import com.novatv.player.util.formatClock
import com.novatv.player.util.formatTime
import kotlinx.coroutines.launch
import java.util.Calendar

/**
 * Guide TV : le tableau des chaînes groupées par catégorie, avec leur programme.
 * L'écran s'ouvre directement (plus de choix de catégorie préalable).
 */
class GuideActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_GROUP = "group"
        private const val HALF_HOUR = 30 * 60 * 1000L
        private const val WINDOW_MS = 6 * 60 * 60 * 1000L

        /** Garde l'écran fluide sur la box, même sur un portail à 10 000 chaînes. */
        private const val MAX_ROWS = 500
    }

    private lateinit var binding: ActivityGuideBinding
    private val repo: Repo by lazy { (application as App).repo }
    private val scrollSync = ScrollSync()
    private val handler = Handler(Looper.getMainLooper())

    private var groupKey = "all"
    private lateinit var guideAdapter: GuideAdapter

    private val clockTick = object : Runnable {
        override fun run() {
            binding.clock.text = formatClock(System.currentTimeMillis())
            handler.postDelayed(this, 20_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityGuideBinding.inflate(layoutInflater)
        setContentView(binding.root)

        groupKey = intent.getStringExtra(EXTRA_GROUP) ?: "all"
        val entries = buildEntries(groupKey)
        if (entries.none { it is GuideEntry.Row }) {
            binding.emptyText.visibility = View.VISIBLE
            binding.rowList.visibility = View.GONE
            binding.timeList.visibility = View.GONE
            return
        }

        val startMs = alignedStart()
        val density = resources.displayMetrics.density
        val pxPerMinute = 4f * density
        val minWidthPx = (60 * density).toInt()

        val slotWidth = (HALF_HOUR / 60_000L * pxPerMinute).toInt()
        val slots = (WINDOW_MS / HALF_HOUR).toInt()
        val labels = (0 until slots).map { index -> formatTime(startMs + index * HALF_HOUR) }

        binding.timeList.layoutManager =
            LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.timeList.adapter = TimeAdapter(labels, slotWidth)
        scrollSync.attach(binding.timeList)

        guideAdapter = GuideAdapter(
            entries = entries,
            startMs = startMs,
            endMs = startMs + WINDOW_MS,
            pxPerMinute = pxPerMinute,
            minWidthPx = minWidthPx,
            programsProvider = { channel -> repo.programsFor(channel) },
            onChannelClick = { channel -> open(channel, groupKey) },
            scrollSync = scrollSync,
            onProgramLongClick = { channel, program -> showProgramOptions(channel, program) },
            nameOf = { channel -> repo.displayName(channel) }
        )
        binding.rowList.layoutManager = LinearLayoutManager(this)
        binding.rowList.adapter = guideAdapter
        binding.rowList.itemAnimator = null

        binding.clock.text = formatClock(System.currentTimeMillis())
        binding.rowList.requestFocus()

        fillGuideFromInternet()
    }

    /**
     * Chaînes sans programme : le guide public francophone complète la grille en
     * tâche de fond. Le guide du fournisseur n'est jamais remplacé, et l'écran
     * reste utilisable pendant le téléchargement.
     */
    private fun fillGuideFromInternet() {
        if (!repo.needsFallbackEpg()) return
        lifecycleScope.launch {
            val filled = runCatching { repo.loadInternetEpg() }.getOrDefault(false)
            if (!filled || isFinishing || isDestroyed) return@launch
            // Seuls les programmes sont arrivés : les chaînes et leurs catégories
            // sont inchangées, un simple re-liaison suffit (pas de remontée en haut).
            guideAdapter.refresh()
        }
    }

    /** Tableau du guide : intertitres de catégorie puis les chaînes de chacune. */
    private fun buildEntries(key: String): List<GuideEntry> {
        val entries = ArrayList<GuideEntry>()
        // Une seule liste de chaînes pour tout le tableau : la recalculer par
        // catégorie coûtait plusieurs secondes sur les grosses playlists.
        val visible = repo.visibleChannels()
        if (key != "all" && key.isNotBlank()) {
            val group = repo.groups().firstOrNull { it.key == key }
            val channels = repo.channelsFor(key, visible).take(MAX_ROWS)
            if (channels.isNotEmpty()) {
                entries.add(GuideEntry.Category(cleanTitle(group?.title ?: "Chaînes"), channels.size))
                channels.forEach { entries.add(GuideEntry.Row(it)) }
            }
            return entries
        }

        val seen = HashSet<String>()
        var rows = 0
        for (group in repo.groups().filter { it.key.startsWith("g:") }) {
            if (rows >= MAX_ROWS) break
            val channels = repo.channelsFor(group.key, visible)
                .filter { seen.add(it.id) }
                .take(MAX_ROWS - rows)
            if (channels.isEmpty()) continue
            entries.add(GuideEntry.Category(cleanTitle(group.title), channels.size))
            channels.forEach { entries.add(GuideEntry.Row(it)) }
            rows += channels.size
        }

        // Chaînes dont la catégorie est masquée dans le menu : elles restent visibles ici.
        val rest = visible
            .filter { seen.add(it.id) }
            .take((MAX_ROWS - rows).coerceAtLeast(0))
        if (rest.isNotEmpty()) {
            entries.add(GuideEntry.Category("Autres chaînes", rest.size))
            rest.forEach { entries.add(GuideEntry.Row(it)) }
        }
        return entries
    }

    /** Le menu ajoute le nombre de chaînes au titre : le guide a déjà sa colonne. */
    private fun cleanTitle(raw: String): String =
        raw.replace(Regex("\\s*\\(\\d+\\)$"), "").trim()

    override fun onResume() {
        super.onResume()
        handler.post(clockTick)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(clockTick)
    }

    private fun alignedStart(): Long {
        val calendar = Calendar.getInstance()
        calendar.timeInMillis = System.currentTimeMillis()
        val minute = calendar.get(Calendar.MINUTE)
        calendar.set(Calendar.MINUTE, if (minute >= 30) 30 else 0)
        calendar.set(Calendar.SECOND, 0)
        calendar.set(Calendar.MILLISECOND, 0)
        return calendar.timeInMillis - HALF_HOUR
    }

    private fun showProgramOptions(channel: Channel, program: Program) {
        val future = program.start > System.currentTimeMillis()
        val labels = if (future) {
            arrayOf("Regarder la chaîne", "Programmer un enregistrement", "Créer un rappel")
        } else {
            arrayOf("Regarder la chaîne", "Programmer un enregistrement")
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(program.title)
            .setMessage("${formatTime(program.start)} - ${formatTime(program.stop)}")
            .setItems(labels) { _, which ->
                when (which) {
                    0 -> open(channel, "g:${channel.group}")
                    1 -> startActivity(
                        Intent(this, ScheduleActivity::class.java)
                            .putExtra(ScheduleActivity.EXTRA_CHANNEL_ID, channel.id)
                            .putExtra(ScheduleActivity.EXTRA_START, program.start)
                            .putExtra(
                                ScheduleActivity.EXTRA_DURATION_MIN,
                                ((program.stop - program.start) / 60_000L).toInt().coerceAtLeast(15)
                            )
                    )
                    else -> createReminder(channel, program)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun createReminder(channel: Channel, program: Program) {
        val reminder = com.novatv.player.data.ReminderItem(
            id = java.util.UUID.randomUUID().toString().take(8),
            channelId = channel.id,
            channelName = channel.name,
            url = channel.url,
            title = program.title,
            start = program.start
        )
        repo.store.addReminder(reminder)
        com.novatv.player.rec.Alarms.scheduleReminder(this, reminder, repo.store.reminderLeadMin)
        android.widget.Toast.makeText(
            this,
            "Rappel : ${program.title} à ${formatTime(program.start)}",
            android.widget.Toast.LENGTH_SHORT
        ).show()
    }

    private fun open(channel: Channel, groupKey: String) {
        com.novatv.player.util.Parental.gate(this, repo, channel) {
            repo.addRecent(channel.id)
            val intent = Intent(this, PlayerActivity::class.java)
                .putExtra(PlayerActivity.EXTRA_CHANNEL_ID, channel.id)
                .putExtra(PlayerActivity.EXTRA_LIST_KEY, groupKey)
            startActivity(intent)
        }
    }
}
