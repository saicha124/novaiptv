package com.novatv.player.ui

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.novatv.player.App
import com.novatv.player.R
import com.novatv.player.data.Repo
import com.novatv.player.databinding.ActivityGuideBinding
import com.novatv.player.model.Channel
import com.novatv.player.model.GroupItem
import com.novatv.player.model.Program
import com.novatv.player.ui.adapter.GuideAdapter
import com.novatv.player.ui.adapter.GroupAdapter
import com.novatv.player.ui.adapter.ScrollSync
import com.novatv.player.ui.adapter.TimeAdapter
import com.novatv.player.util.formatClock
import com.novatv.player.util.formatTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * Guide TV en deux temps : la liste des bouquets, puis les chaînes du bouquet
 * choisi avec leur programme. Le tableau suit l'ordre de l'onglet TV
 * (catégories françaises d'abord) sans pastille de filtrage.
 *
 * La liste des bouquets s'affiche immédiatement ; le tableau d'un bouquet est
 * construit hors du fil principal, la grille ne montre donc qu'une catégorie à
 * la fois même sur un portail à plusieurs milliers de chaînes.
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

    /** Bouquet ouvert ; vide quand la liste des bouquets est affichée. */
    private var groupKey = ""

    private lateinit var guideAdapter: GuideAdapter
    private lateinit var bouquetAdapter: GroupAdapter

    /** Bouquets connus, pour retrouver le libellé de celui qui est ouvert. */
    private var bouquets: List<GroupItem> = emptyList()

    /** Grille en cours de construction : une nouvelle demande annule l'ancienne. */
    private var loadJob: Job? = null
    private var bouquetJob: Job? = null

    /** Vrai dès que le focus a été posé une première fois sur la grille. */
    private var focusedOnce = false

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

        binding.guideDate.text = SimpleDateFormat("EEEE d MMMM", Locale.FRENCH)
            .format(System.currentTimeMillis())
            .replaceFirstChar { it.titlecase(Locale.FRENCH) }
        binding.clock.text = formatClock(System.currentTimeMillis())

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

        // Les bouquets d'abord : un clic ouvre les chaînes du bouquet avec leur
        // programme. Un écran venu du lecteur peut demander un bouquet précis.
        bouquetAdapter = GroupAdapter(onClick = { item -> openBouquet(item.key) })
        binding.bouquetList.layoutManager = LinearLayoutManager(this)
        binding.bouquetList.adapter = bouquetAdapter
        binding.bouquetList.itemAnimator = null
        binding.guideBack.setOnClickListener { showBouquets() }

        val requested = intent.getStringExtra(EXTRA_GROUP).orEmpty()
        if (requested.isNotBlank()) {
            openBouquet(requested)
        } else {
            showBouquets()
        }
        loadBouquets()
        fillGuideFromInternet()
    }

    /** Liste des bouquets (catégories de la playlist, comme l'onglet TV). */
    private fun loadBouquets() {
        bouquetJob?.cancel()
        bouquetJob = lifecycleScope.launch {
            val items = withContext(Dispatchers.Default) { repo.groups() }
            if (!isActive || isFinishing || isDestroyed) return@launch
            bouquets = items
            updateList(binding.bouquetList) { bouquetAdapter.submit(items, groupKey) }
            if (groupKey.isBlank()) {
                binding.guideCount.text = when {
                    items.size > 1 -> "${items.size} bouquets"
                    items.size == 1 -> "1 bouquet"
                    else -> ""
                }
            } else {
                // Écran ouvert directement sur un bouquet : son libellé arrive ici.
                bouquets.firstOrNull { it.key == groupKey }?.let { item ->
                    binding.guideGroupName.text = cleanTitle(item.title)
                }
            }
        }
    }

    /** Retour à la liste des bouquets. */
    private fun showBouquets() {
        groupKey = ""
        loadJob?.cancel()
        binding.guidePane.visibility = View.GONE
        binding.bouquetPane.visibility = View.VISIBLE
        binding.guideCount.text = when {
            bouquets.size > 1 -> "${bouquets.size} bouquets"
            bouquets.size == 1 -> "1 bouquet"
            else -> ""
        }
        binding.bouquetList.post { if (bouquetAdapter.itemCount > 0) binding.bouquetList.requestFocus() }
    }

    /** Ouvre un bouquet : ses chaînes et leurs programmes. */
    private fun openBouquet(key: String) {
        if (key.isBlank()) return
        groupKey = key
        binding.bouquetPane.visibility = View.GONE
        binding.guidePane.visibility = View.VISIBLE
        binding.guideGroupName.text = bouquets.firstOrNull { it.key == key }
            ?.let { cleanTitle(it.title) }
            ?: "Chaînes"
        binding.rowList.visibility = View.GONE
        binding.timeList.visibility = View.GONE
        binding.guideBack.requestFocus()
        focusedOnce = false
        loadGuide()
    }

    /** Chaînes du bouquet courant, calculées hors du fil principal. */
    private fun loadGuide() {
        val key = groupKey
        if (key.isBlank()) return
        loadJob?.cancel()
        binding.guideStatus.visibility = View.VISIBLE
        binding.guideStatus.text = getString(R.string.guide_loading)
        loadJob = lifecycleScope.launch {
            val channels = withContext(Dispatchers.Default) {
                repo.channelsFor(key, repo.visibleChannels()).take(MAX_ROWS)
            }
            if (!isActive || isFinishing || isDestroyed || key != groupKey) return@launch
            binding.guideCount.text = when {
                channels.size > 1 -> "${channels.size} chaînes"
                channels.size == 1 -> "1 chaîne"
                else -> ""
            }
            if (channels.isEmpty()) {
                binding.guideStatus.text = getString(R.string.no_channels)
                binding.guideStatus.visibility = View.VISIBLE
                binding.rowList.visibility = View.GONE
                binding.timeList.visibility = View.GONE
                return@launch
            }
            binding.guideStatus.visibility = View.GONE
            binding.rowList.visibility = View.VISIBLE
            binding.timeList.visibility = View.VISIBLE
            updateList(binding.rowList) { guideAdapter.submit(channels) }
            binding.rowList.scrollToPosition(0)
            if (!focusedOnce) {
                focusedOnce = true
                binding.rowList.requestFocus()
            }
        }
    }

    /**
     * Une notification d'adaptateur pendant un layout fait planter l'application.
     * La mise à jour attend alors la fin du passage de layout.
     */
    private fun updateList(rv: RecyclerView, block: () -> Unit) {
        if (isFinishing || isDestroyed) return
        if (rv.isComputingLayout || rv.scrollState != RecyclerView.SCROLL_STATE_IDLE) {
            rv.post { if (!isFinishing && !isDestroyed) block() }
        } else {
            block()
        }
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
            // Seuls les programmes sont arrivés : les chaînes sont inchangées,
            // un simple re-liaison suffit (pas de remontée en haut).
            if (binding.guidePane.visibility == View.VISIBLE) {
                updateList(binding.rowList) { guideAdapter.refresh() }
            }
        }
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
        loadJob?.cancel()
        bouquetJob?.cancel()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            handleBack()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    @Deprecated("Remplace par onKeyDown, garde pour le bouton de retour du telephone")
    override fun onBackPressed() {
        handleBack()
    }

    /** Retour depuis un bouquet : la liste des bouquets revient au lieu de fermer. */
    private fun handleBack() {
        if (binding.guidePane.visibility == View.VISIBLE) {
            showBouquets()
            return
        }
        finish()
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
                    0 -> open(channel, if (groupKey.isBlank()) "g:${channel.group}" else groupKey)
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

    private fun open(channel: Channel, listKey: String) {
        com.novatv.player.util.Parental.gate(this, repo, channel) {
            repo.addRecent(channel.id)
            val intent = Intent(this, PlayerActivity::class.java)
                .putExtra(PlayerActivity.EXTRA_CHANNEL_ID, channel.id)
                .putExtra(
                    PlayerActivity.EXTRA_LIST_KEY,
                    listKey.ifBlank { "g:${channel.group}" }
                )
            startActivity(intent)
        }
    }
}
