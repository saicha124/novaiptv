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

    // Grilles (mode filtré)
    private lateinit var channelAdapter: ChannelAdapter
    private lateinit var movieAdapter: PosterAdapter
    private lateinit var seriesAdapter: PosterAdapter

    // Rails horizontaux (mode Tous)
    private lateinit var channelRailAdapter: ChannelAdapter
    private lateinit var movieRailAdapter: PosterAdapter
    private lateinit var seriesRailAdapter: PosterAdapter

    private var query: String = ""
    private var filter: Int = FILTER_ALL
    private var selectedSource: String? = null
    private var searchJob: Job? = null
    private var loading: Boolean = false

    // Catalogues chargés une seule fois
    private var activeMovieCatalog: List<VodItem>? = null
    private var activeSeriesCatalog: List<VodItem>? = null

    // Résultats par source
    private val sourceIds = ArrayList<String>()
    private val sourceNames = LinkedHashMap<String, String>()
    private val channelHits = LinkedHashMap<String, MutableList<ChannelRow>>()
    private val movieHits = LinkedHashMap<String, MutableList<VodItem>>()
    private val seriesHits = LinkedHashMap<String, MutableList<VodItem>>()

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

        // Onglets de filtre par type
        binding.tabAll.setOnClickListener { setFilter(FILTER_ALL) }
        binding.tabChannels.setOnClickListener { setFilter(FILTER_CHANNELS) }
        binding.tabMovies.setOnClickListener { setFilter(FILTER_MOVIES) }
        binding.tabSeries.setOnClickListener { setFilter(FILTER_SERIES) }

        // Bouton vider la recherche
        binding.clearButton.setOnClickListener { binding.searchInput.setText("") }

        // Corbeille historique
        binding.clearHistory.setOnClickListener {
            repo.store.searchHistory = emptyList()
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
                // On garde les résultats précédents visibles pendant le debounce
                // pour éviter un écran vide, puis startSearch() les remplacera.
                render()
                debounceHandler.postDelayed(debounceRunnable, DEBOUNCE_MS)
            }
        }

        if (!repo.loaded) repo.loadFromCache()
        // Force le rechargement si les données sont encore vides (cache corrompu ou
        // premier lancement). On attend la fin avant d'afficher pour que la
        // recherche dispose déjà des chaînes.
        if (repo.allChannelsRaw().isEmpty() && repo.store.hasSource) {
            lifecycleScope.launch {
                runCatching { repo.refresh(includeEpg = false) }
                render()
            }
        }
        TimingLog.log(
            "SearchActivity: onCreate channels=${repo.visibleChannels().size} " +
                "playlists=${repo.store.playlists.size} active=${repo.store.activePlaylistId.ifBlank { "(aucune)" }}"
        )
        binding.searchInput.requestFocus()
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
    }

    private fun loadSourceCatalogs(
        pl: PlaylistConfig?,
        active: Boolean,
        activeChannels: List<Channel>
    ): Triple<List<Channel>, List<VodItem>, List<VodItem>> {
        return if (active) {
            Triple(
                activeChannels.ifEmpty { repo.allChannelsRaw().ifEmpty { repo.store.loadChannels() } },
                (activeMovieCatalog ?: emptyList()).ifEmpty { repo.store.loadVod(VodItem.KIND_MOVIE) },
                (activeSeriesCatalog ?: emptyList()).ifEmpty { repo.store.loadVod(VodItem.KIND_SERIES) }
            )
        } else {
            val ch = repo.store.loadChannelsForPlaylist(pl!!.id)
                .ifEmpty { repo.allChannelsRaw().ifEmpty { repo.store.loadChannels() } }
            val mv = repo.store.loadVodForPlaylist(VodItem.KIND_MOVIE, pl.id)
                .ifEmpty { repo.store.loadVod(VodItem.KIND_MOVIE) }
            val sr = repo.store.loadVodForPlaylist(VodItem.KIND_SERIES, pl.id)
                .ifEmpty { repo.store.loadVod(VodItem.KIND_SERIES) }
            Triple(ch, mv, sr)
        }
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
                withContext(Dispatchers.IO) {
                    // Si les données ne sont pas encore en mémoire (premier lancement,
                    // retour de profil…), on les charge depuis le cache disque, puis,
                    // si besoin, on force un rechargement réseau pour ne pas
                    // chercher dans le vide.
                    if (repo.allChannelsRaw().isEmpty() && repo.store.hasSource) {
                        runCatching { repo.refresh(includeEpg = false) }
                    }
                    repo.loadFromCache()

                    // Catalogues actifs chargés une seule fois (réessai si vide)
                    if (activeMovieCatalog == null || activeMovieCatalog!!.isEmpty())
                        activeMovieCatalog = repo.loadVod(VodItem.KIND_MOVIE)
                    if (activeMovieCatalog == null || activeMovieCatalog!!.isEmpty()) {
                        val pid = repo.store.activePlaylistId.ifBlank { "default" }
                        activeMovieCatalog = repo.store.loadVodForPlaylist(VodItem.KIND_MOVIE, pid)
                    }
                    if (activeMovieCatalog == null || activeMovieCatalog!!.isEmpty()) {
                        val merged = ArrayList<VodItem>()
                        if (repo.store.playlists.isEmpty()) {
                            merged.addAll(repo.store.loadVodForPlaylist(VodItem.KIND_MOVIE, ""))
                        } else {
                            for (pl in repo.store.playlists) {
                                merged.addAll(repo.store.loadVodForPlaylist(VodItem.KIND_MOVIE, pl.id))
                            }
                        }
                        if (merged.isNotEmpty()) activeMovieCatalog = merged.distinctBy { it.id }
                    }
                    // Dernier recours : rechargement réseau si le cache est vide.
                    if (activeMovieCatalog == null || activeMovieCatalog!!.isEmpty()) {
                        runCatching { activeMovieCatalog = repo.loadVod(VodItem.KIND_MOVIE, force = true) }
                    }

                    if (activeSeriesCatalog == null || activeSeriesCatalog!!.isEmpty())
                        activeSeriesCatalog = repo.loadVod(VodItem.KIND_SERIES)
                    if (activeSeriesCatalog == null || activeSeriesCatalog!!.isEmpty()) {
                        val pid = repo.store.activePlaylistId.ifBlank { "default" }
                        activeSeriesCatalog = repo.store.loadVodForPlaylist(VodItem.KIND_SERIES, pid)
                    }
                    if (activeSeriesCatalog == null || activeSeriesCatalog!!.isEmpty()) {
                        val merged = ArrayList<VodItem>()
                        if (repo.store.playlists.isEmpty()) {
                            merged.addAll(repo.store.loadVodForPlaylist(VodItem.KIND_SERIES, ""))
                        } else {
                            for (pl in repo.store.playlists) {
                                merged.addAll(repo.store.loadVodForPlaylist(VodItem.KIND_SERIES, pl.id))
                            }
                        }
                        if (merged.isNotEmpty()) activeSeriesCatalog = merged.distinctBy { it.id }
                    }
                    if (activeSeriesCatalog == null || activeSeriesCatalog!!.isEmpty()) {
                        runCatching { activeSeriesCatalog = repo.loadVod(VodItem.KIND_SERIES, force = true) }
                    }

                    var activeChannels = repo.allChannelsRaw()
                    if (activeChannels.isEmpty()) activeChannels = repo.store.loadChannels()
                    val hidden = repo.store.hiddenChannels
                    val hideAdult = repo.store.hideAdult
                    activeChannels = activeChannels.filterNot { ch ->
                        hidden.contains(ch.id) || (hideAdult && com.novatv.player.util.Adult.matches(ch.name, ch.group))
                    }
                    if (activeChannels.isEmpty() && repo.store.playlists.isNotEmpty()) {
                        val pid = repo.store.activePlaylistId.ifBlank { repo.store.playlists.first().id }
                        activeChannels = repo.store.loadChannelsForPlaylist(pid)
                    }
                    if (activeChannels.isEmpty()) {
                        val merged = ArrayList<Channel>()
                        if (repo.store.playlists.isEmpty()) {
                            merged.addAll(repo.store.loadChannelsForPlaylist(""))
                        } else {
                            for (pl in repo.store.playlists) {
                                merged.addAll(repo.store.loadChannelsForPlaylist(pl.id))
                            }
                        }
                        if (merged.isNotEmpty()) activeChannels = merged.distinctBy { it.id }
                    }
                    // Dernier recours réseau pour les chaînes.
                    if (activeChannels.isEmpty() && repo.store.hasSource) {
                        runCatching { repo.refresh(includeEpg = false) }
                        activeChannels = repo.allChannelsRaw().filterNot { ch ->
                            hidden.contains(ch.id) || (hideAdult && com.novatv.player.util.Adult.matches(ch.name, ch.group))
                        }
                    }

                    TimingLog.log(
                        "SearchActivity: startSearch q=\"$q\" channels=${activeChannels.size} " +
                            "movies=${activeMovieCatalog?.size ?: 0} series=${activeSeriesCatalog?.size ?: 0} " +
                            "playlists=${repo.store.playlists.size}"
                    )

                    val playlists = repo.store.playlists
                    val activeIdResolved = repo.store.activePlaylistId.ifBlank {
                        playlists.firstOrNull()?.id.orEmpty()
                    }
                    val activeId = activeIdResolved.ifBlank { "default" }
                    val activeName = repo.store.activePlaylist?.displayName()
                        ?: playlists.firstOrNull()?.displayName() ?: "Source"
                    val sources = if (playlists.isEmpty()) listOf<com.novatv.player.data.PlaylistConfig?>(null) else playlists

                    for (pl in sources) {
                        val isActiveSource = pl == null || pl.id == activeIdResolved
                        val sid = if (isActiveSource) activeId else pl!!.id
                        val sname = if (isActiveSource) activeName else pl!!.displayName()

                        val (channels, movies, series) = loadSourceCatalogs(pl, isActiveSource, activeChannels)

                        val chRes = channels.filter { ch ->
                            val name = if (isActiveSource) repo.displayName(ch) else ch.name
                            val original = ch.name
                            name.lowercase().contains(q) ||
                                original.lowercase().contains(q) ||
                                normalizeName(name).contains(nq) ||
                                normalizeName(original).contains(nq) ||
                                normalizeName(ch.group).contains(nq)
                        }.map { ch ->
                            val title = if (isActiveSource) repo.displayName(ch) else ch.name
                            ChannelRow(ch, ch.group, repo.isFavorite(ch.id), title)
                        }
                        val mvRes = movies.filter {
                            it.name.lowercase().contains(q) ||
                                normalizeName(it.name).contains(nq) ||
                                normalizeName(it.category).contains(nq)
                        }
                        val srRes = series.filter {
                            it.name.lowercase().contains(q) ||
                                normalizeName(it.name).contains(nq) ||
                                normalizeName(it.category).contains(nq)
                        }

                        TimingLog.log(
                            "SearchActivity: source=\"$sname\" channels=${channels.size}->${chRes.size} " +
                                "movies=${movies.size}->${mvRes.size} series=${series.size}->${srRes.size}"
                        )

                        if (chRes.isNotEmpty() || mvRes.isNotEmpty() || srRes.isNotEmpty()) {
                            sourceIds.add(sid)
                            sourceNames[sid] = sname
                            channelHits[sid] = ArrayList(chRes)
                            movieHits[sid] = ArrayList(mvRes)
                            seriesHits[sid] = ArrayList(srRes)
                        }
                    }
                }
            } catch (t: Throwable) {
                TimingLog.log("SearchActivity: erreur startSearch: ${t.message}")
            }
            // Historique
            loading = false
            if (query.length >= 2) addToHistory(query)
            val totalHits = channelHits.values.sumOf { it.size } + movieHits.values.sumOf { it.size } + seriesHits.values.sumOf { it.size }
            TimingLog.log("SearchActivity: done totalHits=$totalHits sources=${sourceIds.size}")
            render()
        }
    }

    private fun addToHistory(term: String) {
        val list = repo.store.searchHistory.toMutableList()
        list.remove(term)
        list.add(0, term)
        repo.store.searchHistory = list.take(15)
        renderHistory()
    }

    private fun renderHistory() {
        val history = repo.store.searchHistory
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
        binding.clearHistory.visibility = if (!hasQuery && repo.store.searchHistory.isNotEmpty()) View.VISIBLE else View.GONE

        // Agrégation selon la source sélectionnée
        val chAll = if (selectedSource == null) channelHits.values.flatten() else channelHits[selectedSource].orEmpty()
        val mvAll = if (selectedSource == null) movieHits.values.flatten() else movieHits[selectedSource].orEmpty()
        val srAll = if (selectedSource == null) seriesHits.values.flatten() else seriesHits[selectedSource].orEmpty()

        // Compteurs
        binding.tabAll.text = "Tous (${chAll.size + mvAll.size + srAll.size})"
        binding.tabChannels.text = "Chaînes (${chAll.size})"
        binding.tabMovies.text = "Films (${mvAll.size})"
        binding.tabSeries.text = "Séries (${srAll.size})"

        renderSourceTabs()

        val showChannels = filter == FILTER_ALL || filter == FILTER_CHANNELS
        val showMovies = filter == FILTER_ALL || filter == FILTER_MOVIES
        val showSeries = filter == FILTER_ALL || filter == FILTER_SERIES

        val allMode = filter == FILTER_ALL

        // Rails (mode Tous)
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

        // Grilles (mode filtré ou résultats par type)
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
        if (showEmpty) {
            binding.emptyState.text =
                "Aucun résultat pour \"$query\"\n\n" +
                    "Données disponibles :\n" +
                    "• chaînes : ${repo.allChannelsRaw().size}\n" +
                    "• films : ${activeMovieCatalog?.size ?: 0}\n" +
                    "• séries : ${activeSeriesCatalog?.size ?: 0}\n" +
                    "• playlists : ${repo.store.playlists.size}\n\n" +
                    "Essayez un mot plus court ou vérifiez l'orthographe."
        } else {
            binding.emptyState.text = "Aucun résultat pour cette recherche"
        }
        // Masquer les rails/grilles déjà gérés ; rien de plus.

        // Suggestions
        val suggestions = (chAll.map { it.title } + mvAll.map { it.name } + srAll.map { it.name })
            .filter { it.lowercase().startsWith(query.lowercase()) }
            .distinct()
            .take(6)
        renderSuggestions(suggestions)
    }

    private fun renderSourceTabs() {
        val container = binding.sourceTabsContainer
        container.removeAllViews()
        if (sourceIds.size <= 1) {
            binding.sourceTabsScroll.visibility = View.GONE
            return
        }
        binding.sourceTabsScroll.visibility = View.VISIBLE
        // Onglet "Toutes"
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

    // --- Adaptateur interne pour l'historique ---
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