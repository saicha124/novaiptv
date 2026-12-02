package com.novatv.player.ui

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.novatv.player.App
import com.novatv.player.R
import com.novatv.player.data.PlaylistConfig
import com.novatv.player.data.Repo
import com.novatv.player.data.Store
import com.novatv.player.model.VodCategory
import com.novatv.player.databinding.ActivitySearchBinding
import com.novatv.player.model.Channel
import com.novatv.player.model.VodItem
import com.novatv.player.ui.adapter.ChannelAdapter
import com.novatv.player.ui.adapter.ChannelRow
import com.novatv.player.ui.adapter.PosterAdapter
import com.novatv.player.util.TimingLog
import com.novatv.player.util.normalizeName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SearchActivity : AppCompatActivity() {

    companion object {
        const val FILTER_ALL = 0
        const val FILTER_CHANNELS = 1
        const val FILTER_MOVIES = 2
        const val FILTER_SERIES = 3
        private const val DEBOUNCE_MS = 200L
    }

    private lateinit var binding: ActivitySearchBinding
    private val repo: Repo by lazy { (application as App).repo }

    private lateinit var channelAdapter: ChannelAdapter
    private lateinit var movieAdapter: PosterAdapter
    private lateinit var seriesAdapter: PosterAdapter
    private lateinit var channelRailAdapter: ChannelAdapter
    private lateinit var movieRailAdapter: PosterAdapter
    private lateinit var seriesRailAdapter: PosterAdapter

    private var query: String = ""
    private var filter: Int = FILTER_ALL
    private var selectedSource: String? = null
    private var searchJob: Job? = null
    private var loading: Boolean = false

    private val sourceIds = ArrayList<String>()
    private val sourceNames = LinkedHashMap<String, String>()
    private val channelHits = LinkedHashMap<String, MutableList<ChannelRow>>()
    private val movieHits = LinkedHashMap<String, MutableList<VodItem>>()
    private val seriesHits = LinkedHashMap<String, MutableList<VodItem>>()

    // Films/séries trouvés pour la recherche en cours (pour suggestions).
    private var currentMovieHits: List<VodItem> = emptyList()
    private var currentSeriesHits: List<VodItem> = emptyList()
    private var currentChannelHits: List<ChannelRow> = emptyList()

    private val debounceHandler = Handler(Looper.getMainLooper())
    private val debounceRunnable = Runnable { startSearch() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySearchBinding.inflate(layoutInflater)
        setContentView(binding.root)

        channelAdapter = ChannelAdapter(
            onClick = { row -> openChannel(row.channel) },
            onLongClick = { }
        )
        binding.channelGrid.layoutManager = GridLayoutManager(this, 3)
        binding.channelGrid.adapter = channelAdapter

        movieAdapter = PosterAdapter { item -> openVod(item) }
        binding.movieGrid.layoutManager = GridLayoutManager(this, 5)
        binding.movieGrid.adapter = movieAdapter

        seriesAdapter = PosterAdapter { item -> openVod(item) }
        binding.seriesGrid.layoutManager = GridLayoutManager(this, 5)
        binding.seriesGrid.adapter = seriesAdapter

        channelRailAdapter = ChannelAdapter(
            onClick = { row -> openChannel(row.channel) },
            onLongClick = { }
        ).apply { grid = true }
        binding.channelRail.layoutManager = LinearLayoutManager(this, RecyclerView.HORIZONTAL, false)
        binding.channelRail.adapter = channelRailAdapter

        movieRailAdapter = PosterAdapter { item -> openVod(item) }
        binding.movieRail.layoutManager = LinearLayoutManager(this, RecyclerView.HORIZONTAL, false)
        binding.movieRail.adapter = movieRailAdapter

        seriesRailAdapter = PosterAdapter { item -> openVod(item) }
        binding.seriesRail.layoutManager = LinearLayoutManager(this, RecyclerView.HORIZONTAL, false)
        binding.seriesRail.adapter = seriesRailAdapter

        binding.tabAll.setOnClickListener { setFilter(FILTER_ALL) }
        binding.tabChannels.setOnClickListener { setFilter(FILTER_CHANNELS) }
        binding.tabMovies.setOnClickListener { setFilter(FILTER_MOVIES) }
        binding.tabSeries.setOnClickListener { setFilter(FILTER_SERIES) }

        binding.clearButton.setOnClickListener { binding.searchInput.setText("") }

        binding.clearHistory.setOnClickListener {
            repo.store.searchHistory = emptyList()
            // Historique persistant au format demandé (clé history_ordered, ||)
            getSharedPreferences("search_history", MODE_PRIVATE).edit().remove("history_ordered").apply()
            renderHistory()
        }

        binding.searchInput.doAfterTextChanged { text ->
            val typed = text?.toString().orEmpty()
            if (typed == query) return@doAfterTextChanged
            query = typed
            debounceHandler.removeCallbacks(debounceRunnable)
            if (query.isBlank()) {
                searchJob?.cancel()
                loading = false
                clearHits()
                render()
            } else {
                searchJob?.cancel()
                loading = true
                render()
                debounceHandler.postDelayed(debounceRunnable, DEBOUNCE_MS)
            }
        }

        if (!repo.loaded) repo.loadFromCache()
        if (repo.allChannelsRaw().isEmpty() && repo.store.hasSource) {
            lifecycleScope.launch {
                runCatching { repo.refresh(includeEpg = false) }
                render()
            }
        }
        TimingLog.log(
            "SearchActivity: onCreate channels=${repo.allChannelsRaw().size} " +
                "playlists=${repo.store.playlists.size} active=${repo.store.activePlaylistId.ifBlank { "(aucune)" }}"
        )
        // Pas d'auto-focus : l'utilisateur sélectionne la case de recherche avec la télécommande
        // avant de lancer la recherche (évite l'ouverture directe du clavier).
        renderHistory()
        render()
    }

    private fun setFilter(f: Int) {
        filter = f
        render()
    }

    override fun onDestroy() {
        debounceHandler.removeCallbacks(debounceRunnable)
        searchJob?.cancel()
        super.onDestroy()
    }

    private fun clearHits() {
        sourceIds.clear()
        sourceNames.clear()
        channelHits.clear()
        movieHits.clear()
        seriesHits.clear()
        selectedSource = null
        currentChannelHits = emptyList()
        currentMovieHits = emptyList()
        currentSeriesHits = emptyList()
    }

    private fun startSearch() {
        searchJob?.cancel()
        loading = true
        clearHits()
        render()
        searchJob = lifecycleScope.launch {
            val q = query.trim().lowercase()
            if (q.isBlank()) {
                loading = false
                clearHits()
                render()
                return@launch
            }
            val nq = normalizeName(q)
            try {
                if (!repo.loaded) repo.loadFromCache()

                // --- Canaux (synchrone, données en mémoire/cache) ---
                val hidden = repo.store.hiddenChannels
                val hideAdult = repo.store.hideAdult
                val rawChannels = repo.visibleChannels().ifEmpty { repo.allChannelsRaw() }
                val filteredChannels = rawChannels.filterNot { ch ->
                    hidden.contains(ch.id) || (hideAdult && com.novatv.player.util.Adult.matches(ch.name, ch.group))
                }
                val chRes = filteredChannels.filter { ch ->
                    val name = repo.displayName(ch)
                    name.lowercase().contains(q) ||
                        ch.name.lowercase().contains(q) ||
                        normalizeName(name).contains(nq) ||
                        normalizeName(ch.name).contains(nq) ||
                        normalizeName(ch.group).contains(nq)
                }.map { ch ->
                    ChannelRow(ch, ch.group, repo.isFavorite(ch.id), repo.displayName(ch))
                }
                currentChannelHits = chRes

                val sid = repo.store.activePlaylistId.ifBlank { "default" }
                val sname = repo.store.activePlaylist?.displayName() ?: "Source"
                sourceIds.add(sid)
                sourceNames[sid] = sname
                channelHits[sid] = ArrayList(chRes)
                movieHits[sid] = ArrayList()
                seriesHits[sid] = ArrayList()
                loading = false
                render()

                TimingLog.log(
                    "SearchActivity: channels q=\"$q\" ${filteredChannels.size}->${chRes.size}"
                )

                // --- Films (par catégorie pour Stalker, sinon catalogue complet) ---
                val mvRes = ArrayList<VodItem>()
                if (repo.store.sourceMode == com.novatv.player.data.Store.MODE_STALKER) {
                    val categories = withContext(Dispatchers.IO) {
                        runCatching { repo.vodCategories(VodItem.KIND_MOVIE) }.getOrDefault(emptyList())
                    }
                    val cats = if (categories.isEmpty()) {
                        listOf(com.novatv.player.model.VodCategory("*", "Tout"))
                    } else categories
                    for (cat in cats) {
                        if (!isActive) return@launch
                        val list = withContext(Dispatchers.IO) {
                            runCatching { repo.loadVodCategory(VodItem.KIND_MOVIE, cat.id, cat.name) }.getOrDefault(emptyList())
                        }
                        list.forEach { item ->
                            if (item.name.lowercase().contains(q) ||
                                normalizeName(item.name).contains(nq) ||
                                normalizeName(item.category).contains(nq)
                            ) {
                                if (mvRes.none { it.id == item.id }) mvRes.add(item)
                            }
                        }
                        // mise à jour incrémentale
                        movieHits[sid] = ArrayList(mvRes)
                        currentMovieHits = ArrayList(mvRes)
                        render()
                    }
                } else {
                    val list = withContext(Dispatchers.IO) {
                        runCatching { repo.loadVod(VodItem.KIND_MOVIE) }.getOrDefault(emptyList())
                    }
                    list.forEach { item ->
                        if (item.name.lowercase().contains(q) ||
                            normalizeName(item.name).contains(nq) ||
                            normalizeName(item.category).contains(nq)
                        ) mvRes.add(item)
                    }
                    movieHits[sid] = ArrayList(mvRes)
                    currentMovieHits = ArrayList(mvRes)
                }
                TimingLog.log("SearchActivity: movies q=\"$q\" ->${mvRes.size}")

                // --- Séries ---
                val srRes = ArrayList<VodItem>()
                if (repo.store.sourceMode == com.novatv.player.data.Store.MODE_STALKER) {
                    val categories = withContext(Dispatchers.IO) {
                        runCatching { repo.vodCategories(VodItem.KIND_SERIES) }.getOrDefault(emptyList())
                    }
                    val cats = if (categories.isEmpty()) {
                        listOf(com.novatv.player.model.VodCategory("*", "Tout"))
                    } else categories
                    for (cat in cats) {
                        if (!isActive) return@launch
                        val list = withContext(Dispatchers.IO) {
                            runCatching { repo.loadVodCategory(VodItem.KIND_SERIES, cat.id, cat.name) }.getOrDefault(emptyList())
                        }
                        list.forEach { item ->
                            if (item.name.lowercase().contains(q) ||
                                normalizeName(item.name).contains(nq) ||
                                normalizeName(item.category).contains(nq)
                            ) {
                                if (srRes.none { it.id == item.id }) srRes.add(item)
                            }
                        }
                        seriesHits[sid] = ArrayList(srRes)
                        currentSeriesHits = ArrayList(srRes)
                        render()
                    }
                } else {
                    val list = withContext(Dispatchers.IO) {
                        runCatching { repo.loadVod(VodItem.KIND_SERIES) }.getOrDefault(emptyList())
                    }
                    list.forEach { item ->
                        if (item.name.lowercase().contains(q) ||
                            normalizeName(item.name).contains(nq) ||
                            normalizeName(item.category).contains(nq)
                        ) srRes.add(item)
                    }
                    seriesHits[sid] = ArrayList(srRes)
                    currentSeriesHits = ArrayList(srRes)
                }
                TimingLog.log("SearchActivity: series q=\"$q\" ->${srRes.size}")

                // Historique persistant (SharedPreferences search_history, clé history_ordered, ||)
                if (query.length >= 2) addToHistory(query)
                val totalHits = channelHits.values.sumOf { it.size } + movieHits.values.sumOf { it.size } + seriesHits.values.sumOf { it.size }
                TimingLog.log("SearchActivity: done totalHits=$totalHits")
            } catch (t: Throwable) {
                TimingLog.log("SearchActivity: erreur startSearch: ${t.message}")
            }
            loading = false
            render()
        }
    }

    private fun addToHistory(term: String) {
        // Store existant
        val list = repo.store.searchHistory.toMutableList()
        list.remove(term)
        list.add(0, term)
        repo.store.searchHistory = list.take(15)
        // SharedPreferences dédié (clé history_ordered, séparateur ||)
        val prefs = getSharedPreferences("search_history", MODE_PRIVATE)
        val ordered = prefs.getString("history_ordered", "") ?: ""
        val hist = ordered.split("||").filter { it.isNotBlank() }.toMutableList()
        hist.remove(term)
        hist.add(0, term)
        prefs.edit().putString("history_ordered", hist.take(15).joinToString("||")).apply()
        renderHistory()
    }

    private fun renderHistory() {
        // Préférer la clé history_ordered si présente
        val prefs = getSharedPreferences("search_history", MODE_PRIVATE)
        val ordered = prefs.getString("history_ordered", "") ?: ""
        val history = if (ordered.isNotBlank()) {
            ordered.split("||").filter { it.isNotBlank() }.take(15)
        } else {
            repo.store.searchHistory
        }
        val hasQuery = query.isNotBlank()
        binding.historyTitle.visibility = if (hasQuery) View.GONE else View.VISIBLE
        binding.historyGrid.visibility = if (hasQuery) View.GONE else View.VISIBLE
        binding.clearHistory.visibility = if (!hasQuery && history.isNotEmpty()) View.VISIBLE else View.GONE
        (binding.historyGrid.adapter as? HistoryAdapter)?.submit(history) ?: run {
            val a = HistoryAdapter { term ->
                binding.searchInput.setText(term)
                binding.searchInput.setSelection(term.length)
            }
            binding.historyGrid.layoutManager = GridLayoutManager(this, 3)
            binding.historyGrid.adapter = a
            a.submit(history)
        }
    }

    private fun render() {
        val hasQuery = query.isNotBlank()
        binding.historyTitle.visibility = if (hasQuery) View.GONE else View.VISIBLE
        binding.historyGrid.visibility = if (hasQuery) View.GONE else View.VISIBLE
        binding.clearHistory.visibility = if (!hasQuery && (repo.store.searchHistory.isNotEmpty())) View.VISIBLE else View.GONE

        val chAll = if (selectedSource == null) channelHits.values.flatten() else channelHits[selectedSource].orEmpty()
        val mvAll = if (selectedSource == null) movieHits.values.flatten() else movieHits[selectedSource].orEmpty()
        val srAll = if (selectedSource == null) seriesHits.values.flatten() else seriesHits[selectedSource].orEmpty()

        binding.tabAll.text = "Tous (${chAll.size + mvAll.size + srAll.size})"
        binding.tabChannels.text = "Chaînes (${chAll.size})"
        binding.tabMovies.text = "Films (${mvAll.size})"
        binding.tabSeries.text = "Séries (${srAll.size})"

        renderSourceTabs()

        val showChannels = filter == FILTER_ALL || filter == FILTER_CHANNELS
        val showMovies = filter == FILTER_ALL || filter == FILTER_MOVIES
        val showSeries = filter == FILTER_ALL || filter == FILTER_SERIES
        val allMode = filter == FILTER_ALL

        val showRails = hasQuery && allMode
        binding.channelRailTitle.visibility = if (showRails && chAll.isNotEmpty()) View.VISIBLE else View.GONE
        binding.channelRail.visibility = if (showRails && chAll.isNotEmpty()) View.VISIBLE else View.GONE
        binding.movieRailTitle.visibility = if (showRails && mvAll.isNotEmpty()) View.VISIBLE else View.GONE
        binding.movieRail.visibility = if (showRails && mvAll.isNotEmpty()) View.VISIBLE else View.GONE
        binding.seriesRailTitle.visibility = if (showRails && srAll.isNotEmpty()) View.VISIBLE else View.GONE
        binding.seriesRail.visibility = if (showRails && srAll.isNotEmpty()) View.VISIBLE else View.GONE

        if (showRails) {
            channelRailAdapter.submit(chAll)
            movieRailAdapter.submit(mvAll)
            seriesRailAdapter.submit(srAll)
        }

        val showChannelGrid = hasQuery && showChannels && !allMode && chAll.isNotEmpty()
        val showMovieGrid = hasQuery && showMovies && !allMode && mvAll.isNotEmpty()
        val showSeriesGrid = hasQuery && showSeries && !allMode && srAll.isNotEmpty()

        binding.channelGrid.visibility = if (showChannelGrid) View.VISIBLE else View.GONE
        binding.movieGrid.visibility = if (showMovieGrid) View.VISIBLE else View.GONE
        binding.seriesGrid.visibility = if (showSeriesGrid) View.VISIBLE else View.GONE

        if (showChannelGrid) channelAdapter.submit(chAll)
        if (showMovieGrid) movieAdapter.submit(mvAll)
        if (showSeriesGrid) seriesAdapter.submit(srAll)

        val total = chAll.size + mvAll.size + srAll.size
        val showEmpty = hasQuery && total == 0 && !loading
        binding.emptyState.visibility = if (showEmpty) View.VISIBLE else View.GONE

        // Auto-suggestions : 20 meilleurs résultats par catégorie, titres commençant par la requête normalisée, limité à 6.
        val suggestions = (
            currentChannelHits.map { it.title } +
                currentMovieHits.map { it.name } +
                currentSeriesHits.map { it.name }
            )
            .filter { normalizeName(it).startsWith(nqSafe()) }
            .distinct()
            .take(6)
        renderSuggestions(suggestions)
    }

    private fun nqSafe(): String = if (query.isBlank()) "" else normalizeName(query)

    private fun renderSourceTabs() {
        val container = binding.sourceTabsContainer
        container.removeAllViews()
        if (sourceIds.size <= 1) {
            binding.sourceTabsScroll.visibility = View.GONE
            return
        }
        binding.sourceTabsScroll.visibility = View.VISIBLE
        addSourceTab(container, null, "Toutes les sources")
        for (sid in sourceIds) {
            addSourceTab(container, sid, sourceNames[sid] ?: sid)
        }
    }

    private fun addSourceTab(container: android.widget.LinearLayout, sid: String?, label: String) {
        val chip = android.widget.TextView(this)
        chip.text = label
        chip.background = androidx.core.content.ContextCompat.getDrawable(this, R.drawable.bg_chip)
        val padH = (16 * resources.displayMetrics.density).toInt()
        val padV = (8 * resources.displayMetrics.density).toInt()
        chip.setPadding(padH, padV, padH, padV)
        val lp = android.widget.LinearLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT
        )
        lp.rightMargin = (8 * resources.displayMetrics.density).toInt()
        chip.layoutParams = lp
        chip.textSize = 13f
        chip.setTextColor(androidx.core.content.ContextCompat.getColor(this, R.color.text))
        val selected = selectedSource == sid
        chip.alpha = if (selected) 1f else 0.6f
        chip.setOnClickListener {
            selectedSource = sid
            render()
        }
        container.addView(chip)
    }

    private fun renderSuggestions(suggestions: List<String>) {
        binding.suggestionsContainer.removeAllViews()
        if (query.isBlank() || suggestions.isEmpty()) {
            binding.suggestionsContainer.visibility = View.GONE
            return
        }
        binding.suggestionsContainer.visibility = View.VISIBLE
        for (s in suggestions) {
            val chip = android.widget.TextView(this)
            chip.text = s
            chip.background = androidx.core.content.ContextCompat.getDrawable(this, R.drawable.bg_chip)
            val padH = (16 * resources.displayMetrics.density).toInt()
            val padV = (6 * resources.displayMetrics.density).toInt()
            chip.setPadding(padH, padV, padH, padV)
            val lp = android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.rightMargin = (8 * resources.displayMetrics.density).toInt()
            chip.layoutParams = lp
            chip.textSize = 13f
            chip.setTextColor(androidx.core.content.ContextCompat.getColor(this, R.color.text))
            chip.setOnClickListener {
                binding.searchInput.setText(s)
                binding.searchInput.setSelection(s.length)
            }
            binding.suggestionsContainer.addView(chip)
        }
    }

    private fun openChannel(channel: Channel) {
        val intent = Intent(this, PlayerActivity::class.java)
        intent.putExtra(PlayerActivity.EXTRA_CHANNEL_ID, channel.id)
        intent.putExtra(PlayerActivity.EXTRA_LIST_KEY, "all")
        startActivity(intent)
    }

    private fun openVod(item: VodItem) {
        val intent = Intent(this, VodDetailActivity::class.java)
        intent.putExtra(VodDetailActivity.EXTRA_ITEM, item)
        startActivity(intent)
    }

    private class HistoryAdapter(val onClick: (String) -> Unit) : androidx.recyclerview.widget.RecyclerView.Adapter<HistoryAdapter.VH>() {
        private val items = mutableListOf<String>()
        fun submit(list: List<String>) { items.clear(); items.addAll(list); notifyDataSetChanged() }
        override fun getItemCount() = items.size
        override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): VH {
            val tv = android.widget.TextView(parent.context)
            tv.setPadding(16, 12, 16, 12)
            tv.background = parent.context.let { androidx.core.content.ContextCompat.getDrawable(it, R.drawable.bg_chip) }
            return VH(tv)
        }
        override fun onBindViewHolder(holder: VH, position: Int) {
            val term = items[position]
            (holder.itemView as android.widget.TextView).text = term
            holder.itemView.setOnClickListener { onClick(term) }
        }
        class VH(v: View) : androidx.recyclerview.widget.RecyclerView.ViewHolder(v)
    }
}
