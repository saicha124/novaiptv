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
import com.novatv.player.App
import com.novatv.player.R
import com.novatv.player.data.Repo
import com.novatv.player.databinding.ActivitySearchBinding
import com.novatv.player.model.Channel
import com.novatv.player.model.VodItem
import com.novatv.player.ui.adapter.ChannelAdapter
import com.novatv.player.ui.adapter.ChannelRow
import com.novatv.player.ui.adapter.PosterAdapter
import com.novatv.player.util.TimingLog
import com.novatv.player.util.levenshtein
import com.novatv.player.util.normalizeName
import com.novatv.player.util.searchScore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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

    // Indique si au moins une playlist a des données en cache pour chaque type.
    private var hasCachedChannels: Boolean = false
    private var hasCachedMovies: Boolean = false
    private var hasCachedSeries: Boolean = false

    private val debounceHandler = Handler(Looper.getMainLooper())
    private val debounceRunnable = Runnable { startSearch() }

    /** Résultats d'une IPTV, calculés hors du fil principal. */
    private class SourceHits(
        val channels: List<ChannelRow>,
        val movies: List<VodItem>,
        val series: List<VodItem>,
        val hasChannels: Boolean,
        val hasMovies: Boolean,
        val hasSeries: Boolean
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySearchBinding.inflate(layoutInflater)
        setContentView(binding.root)

        channelAdapter = ChannelAdapter(
            onClick = { row -> openChannel(row) },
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

        binding.tabAll.setOnClickListener { setFilter(FILTER_ALL) }
        binding.tabChannels.setOnClickListener { setFilter(FILTER_CHANNELS) }
        binding.tabMovies.setOnClickListener { setFilter(FILTER_MOVIES) }
        binding.tabSeries.setOnClickListener { setFilter(FILTER_SERIES) }

        binding.clearButton.setOnClickListener { binding.searchInput.setText("") }

        // Passer du mode « Tous » à la grille d'un type en touchant son titre.
        binding.channelTitleRow.setOnClickListener { setFilter(FILTER_CHANNELS) }
        binding.movieTitleRow.setOnClickListener { setFilter(FILTER_MOVIES) }
        binding.seriesTitleRow.setOnClickListener { setFilter(FILTER_SERIES) }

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

                val hideAdult = repo.store.hideAdult
                val activeId = repo.store.activePlaylistId

                // Recherche multi-sources : chaque IPTV enregistrée est
                // interrogée depuis son propre cache, avec ses propres favoris,
                // noms de chaînes et chaînes masquées.
                val playlists = repo.store.playlists
                val sources: List<Pair<String, String>> = if (playlists.isEmpty()) {
                    listOf(activeId to "IPTV active")
                } else {
                    playlists.map { it.id to it.displayName() }
                }

                val allChannelHits = ArrayList<ChannelRow>()
                val allMovieHits = ArrayList<VodItem>()
                val allSeriesHits = ArrayList<VodItem>()

                hasCachedChannels = false
                hasCachedMovies = false
                hasCachedSeries = false

                for ((pid, pname) in sources) {
                    val hits = withContext(Dispatchers.IO) {
                        val hidden = repo.store.hiddenChannelsFor(pid)
                        val names = repo.store.channelNamesFor(pid)
                        val favorites = repo.store.favoritesFor(pid)

                        // --- Chaînes (cache disque de la playlist, sans réseau) ---
                        val rawChannels = runCatching {
                            val cached = repo.store.loadChannelsForPlaylist(pid)
                            if (cached.isNotEmpty()) cached
                            else if (pid == activeId && repo.loadedForActivePlaylist()) repo.allChannelsRaw()
                            else emptyList()
                        }.getOrDefault(emptyList())
                        val filteredChannels = rawChannels.filterNot { ch ->
                            hidden.contains(ch.id) ||
                                (hideAdult && com.novatv.player.util.Adult.matches(ch.name, ch.group))
                        }
                        val chRes = filteredChannels.filter { ch ->
                            val name = names[ch.id]?.takeIf { it.isNotBlank() } ?: ch.name
                            val nnName = normalizeName(name)
                            val nnRaw = normalizeName(ch.name)
                            name.lowercase().contains(q) ||
                                ch.name.lowercase().contains(q) ||
                                nnName.contains(nq) ||
                                nnRaw.contains(nq) ||
                                normalizeName(ch.group).contains(nq) ||
                                (nq.length >= 4 && (levenshtein(nnName, nq) <= 2 || levenshtein(nnRaw, nq) <= 2))
                        }.map { ch ->
                            val name = names[ch.id]?.takeIf { it.isNotBlank() } ?: ch.name
                            ChannelRow(ch, ch.group, favorites.contains(ch.id), name, pid)
                        }.sortedWith(compareBy({ searchScore(it.title, nq) }, { it.title.length }))

                        // --- Films/séries : uniquement les données déjà en cache ---
                        val mvCached = runCatching {
                            repo.store.loadCachedVod(VodItem.KIND_MOVIE, pid)
                        }.getOrDefault(emptyList())
                        val mvRes = mvCached.filter { item ->
                            val nn = normalizeName(item.name.orEmpty())
                            item.name.orEmpty().lowercase().contains(q) ||
                                nn.contains(nq) ||
                                normalizeName(item.category.orEmpty()).contains(nq) ||
                                (nq.length >= 4 && levenshtein(nn, nq) <= 2)
                        }.sortedWith(compareBy({ searchScore(it.name.orEmpty(), nq) }, { it.name.orEmpty().length }))

                        val srCached = runCatching {
                            repo.store.loadCachedVod(VodItem.KIND_SERIES, pid)
                        }.getOrDefault(emptyList())
                        val srRes = srCached.filter { item ->
                            val nn = normalizeName(item.name.orEmpty())
                            item.name.orEmpty().lowercase().contains(q) ||
                                nn.contains(nq) ||
                                normalizeName(item.category.orEmpty()).contains(nq) ||
                                (nq.length >= 4 && levenshtein(nn, nq) <= 2)
                        }.sortedWith(compareBy({ searchScore(it.name.orEmpty(), nq) }, { it.name.orEmpty().length }))

                        SourceHits(
                            chRes,
                            mvRes,
                            srRes,
                            rawChannels.isNotEmpty(),
                            mvCached.isNotEmpty(),
                            srCached.isNotEmpty()
                        )
                    }

                    if (hits.hasChannels) hasCachedChannels = true
                    if (hits.hasMovies) hasCachedMovies = true
                    if (hits.hasSeries) hasCachedSeries = true

                    // On n'affiche une source que si elle a au moins un résultat.
                    if (hits.channels.isEmpty() && hits.movies.isEmpty() && hits.series.isEmpty()) continue

                    val sid = pid.ifBlank { "default" }
                    sourceIds.add(sid)
                    sourceNames[sid] = pname
                    channelHits[sid] = ArrayList(hits.channels)
                    movieHits[sid] = ArrayList(hits.movies)
                    seriesHits[sid] = ArrayList(hits.series)

                    allChannelHits.addAll(hits.channels)
                    allMovieHits.addAll(hits.movies)
                    allSeriesHits.addAll(hits.series)
                }

                currentChannelHits = allChannelHits
                currentMovieHits = allMovieHits
                currentSeriesHits = allSeriesHits

                TimingLog.log(
                    "SearchActivity: q=\"$q\" channels=${allChannelHits.size} movies=${allMovieHits.size} series=${allSeriesHits.size} sources=${sourceIds.size}"
                )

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

    private fun deleteHistoryTerm(term: String) {
        // Store existant
        val list = repo.store.searchHistory.toMutableList()
        list.remove(term)
        repo.store.searchHistory = list
        // SharedPreferences dédié
        val prefs = getSharedPreferences("search_history", MODE_PRIVATE)
        val ordered = prefs.getString("history_ordered", "") ?: ""
        val hist = ordered.split("||").filter { it.isNotBlank() }.toMutableList()
        hist.remove(term)
        prefs.edit().putString("history_ordered", hist.joinToString("||")).apply()
        renderHistory()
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
        val existing = binding.historyGrid.adapter as? HistoryAdapter
        if (existing == null) {
            val a = HistoryAdapter(
                onClick = { term ->
                    binding.searchInput.setText(term)
                    binding.searchInput.setSelection(term.length)
                },
                onDelete = { term -> deleteHistoryTerm(term) }
            )
            binding.historyGrid.layoutManager = GridLayoutManager(this, 3)
            binding.historyGrid.adapter = a
            a.submit(history)
        } else {
            existing.submit(history)
        }
    }

    private fun render() {
        val hasQuery = query.isNotBlank()
        // Mise en évidence du terme recherché dans les résultats.
        channelAdapter.highlightQuery = query
        movieAdapter.highlightQuery = query
        seriesAdapter.highlightQuery = query
        renderHistory()

        val chAll = if (selectedSource == null) channelHits.values.flatten() else channelHits[selectedSource].orEmpty()
        val mvAll = if (selectedSource == null) movieHits.values.flatten() else movieHits[selectedSource].orEmpty()
        val srAll = if (selectedSource == null) seriesHits.values.flatten() else seriesHits[selectedSource].orEmpty()

        binding.tabAll.text = "Tous (${chAll.size + mvAll.size + srAll.size})"
        binding.tabChannels.text = "Chaînes (${chAll.size})"
        binding.tabMovies.text = "Films (${mvAll.size})"
        binding.tabSeries.text = "Séries (${srAll.size})"
        styleTabs()

        renderSourceTabs()

        val showChannels = filter == FILTER_ALL || filter == FILTER_CHANNELS
        val showMovies = filter == FILTER_ALL || filter == FILTER_MOVIES
        val showSeries = filter == FILTER_ALL || filter == FILTER_SERIES

        val showChannelGrid = hasQuery && showChannels && chAll.isNotEmpty()
        val showMovieGrid = hasQuery && showMovies && mvAll.isNotEmpty()
        val showSeriesGrid = hasQuery && showSeries && srAll.isNotEmpty()

        binding.channelTitleRow.visibility = if (showChannelGrid) View.VISIBLE else View.GONE
        binding.movieTitleRow.visibility = if (showMovieGrid) View.VISIBLE else View.GONE
        binding.seriesTitleRow.visibility = if (showSeriesGrid) View.VISIBLE else View.GONE
        binding.channelGridCount.text = chAll.size.toString()
        binding.movieGridCount.text = mvAll.size.toString()
        binding.seriesGridCount.text = srAll.size.toString()

        binding.channelGrid.visibility = if (showChannelGrid) View.VISIBLE else View.GONE
        binding.movieGrid.visibility = if (showMovieGrid) View.VISIBLE else View.GONE
        binding.seriesGrid.visibility = if (showSeriesGrid) View.VISIBLE else View.GONE

        if (showChannelGrid) channelAdapter.submit(chAll)
        if (showMovieGrid) movieAdapter.submit(mvAll)
        if (showSeriesGrid) seriesAdapter.submit(srAll)

        val total = chAll.size + mvAll.size + srAll.size
        val showEmpty = hasQuery && total == 0 && !loading
        binding.loadingBar.visibility = if (loading && hasQuery) View.VISIBLE else View.GONE
        binding.emptyState.visibility = if (showEmpty) View.VISIBLE else View.GONE
        if (showEmpty) {
            binding.emptyState.text = emptyStateMessage()
        } else {
            binding.emptyState.text = "Aucun résultat pour cette recherche"
        }

        // Auto-suggestions : jusqu'à 6 au total, réparties équitablement entre
        // chaînes / films / séries, en privilégiant les titres qui commencent par
        // la requête normalisée (puis ceux qui la contiennent), les plus courts
        // d'abord.
        val nq = nqSafe()
        fun ranked(names: List<String>): List<String> {
            if (nq.isBlank()) return emptyList()
            val starts = names.filter { normalizeName(it).startsWith(nq) }.sortedBy { it.length }
            val contains = names.filter { !normalizeName(it).startsWith(nq) && normalizeName(it).contains(nq) }.sortedBy { it.length }
            return (starts + contains).distinct().take(20)
        }
        val chSug = ranked(currentChannelHits.map { it.title })
        val mvSug = ranked(currentMovieHits.map { it.name.orEmpty() })
        val srSug = ranked(currentSeriesHits.map { it.name.orEmpty() })
        // Entrelacement pour diversifier les 6 suggestions.
        val suggestions = mutableListOf<String>()
        val maxLen = maxOf(chSug.size, mvSug.size, srSug.size)
        for (i in 0 until maxLen) {
            if (i < chSug.size && suggestions.size < 6) suggestions.add(chSug[i])
            if (i < mvSug.size && suggestions.size < 6) suggestions.add(mvSug[i])
            if (i < srSug.size && suggestions.size < 6) suggestions.add(srSug[i])
        }
        val finalSuggestions = suggestions.distinct().take(6)
        renderSuggestions(finalSuggestions)
    }

    /** Onglet de type sélectionné : pastille pleine, comme sur la maquette. */
    private fun styleTabs() {
        val tabs = listOf(
            binding.tabAll to FILTER_ALL,
            binding.tabChannels to FILTER_CHANNELS,
            binding.tabMovies to FILTER_MOVIES,
            binding.tabSeries to FILTER_SERIES
        )
        tabs.forEach { (tab, value) ->
            val active = filter == value
            tab.setBackgroundResource(if (active) R.drawable.bg_chip_selected else R.drawable.bg_chip)
            tab.setTextColor(
                androidx.core.content.ContextCompat.getColor(
                    this,
                    if (active) R.color.bg else R.color.text
                )
            )
        }
    }

    private fun nqSafe(): String = if (query.isBlank()) "" else normalizeName(query)

    /**
     * Message d'état vide adapté au mode de recherche « cache uniquement » :
     * explique quand aucun film/série/chaîne n'a encore été chargé en cache,
     * plutôt que d'afficher un simple « aucun résultat ».
     */
    private fun emptyStateMessage(): String {
        val noCacheAtAll = !hasCachedChannels && !hasCachedMovies && !hasCachedSeries
        if (noCacheAtAll) {
            return "Aucune donnée en cache pour la recherche. Chargez d'abord vos chaînes, films ou séries depuis l'accueil, puis réessayez."
        }
        return when (filter) {
            FILTER_CHANNELS -> if (!hasCachedChannels)
                "Aucune chaîne en cache. Rechargez votre playlist."
            else "Aucun résultat pour cette recherche"
            FILTER_MOVIES -> if (!hasCachedMovies)
                "Aucun film en cache. Ouvrez une catégorie dans Films pour charger les titres, puis relancez la recherche."
            else "Aucun résultat pour cette recherche"
            FILTER_SERIES -> if (!hasCachedSeries)
                "Aucune série en cache. Ouvrez une catégorie dans Séries pour charger les titres, puis relancez la recherche."
            else "Aucun résultat pour cette recherche"
            else -> {
                val parts = mutableListOf<String>()
                if (!hasCachedMovies) parts += "films"
                if (!hasCachedSeries) parts += "séries"
                if (!hasCachedChannels) parts += "chaînes"
                if (parts.isNotEmpty())
                    "Rien en cache pour : ${parts.joinToString(", ")}. Chargez les catégories correspondantes depuis l'accueil."
                else "Aucun résultat pour cette recherche"
            }
        }
    }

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
        chip.isSelected = selectedSource == sid
        chip.alpha = if (selectedSource == sid) 1f else 0.65f
        chip.isFocusable = true
        chip.isFocusableInTouchMode = true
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
            chip.isFocusable = true
            chip.isFocusableInTouchMode = true
            chip.setOnClickListener {
                binding.searchInput.setText(s)
                binding.searchInput.setSelection(s.length)
            }
            binding.suggestionsContainer.addView(chip)
        }
    }

    /**
     * Bascule sur l'IPTV qui fournit le contenu avant de l'ouvrir : sinon le
     * lecteur ou la fiche lit dans l'IPTV active et la chaîne/film/série est
     * introuvable.
     */
    private suspend fun ensureSource(pid: String) {
        if (pid.isBlank() || pid == repo.store.activePlaylistId) return
        repo.store.activatePlaylist(pid)
        repo.resetMemory()
        withContext(Dispatchers.IO) { repo.loadFromCache() }
    }

    private fun openChannel(row: ChannelRow) {
        lifecycleScope.launch {
            ensureSource(row.sourceId.orEmpty())
            val intent = Intent(this@SearchActivity, PlayerActivity::class.java)
            intent.putExtra(PlayerActivity.EXTRA_CHANNEL_ID, row.channel.id)
            intent.putExtra(PlayerActivity.EXTRA_LIST_KEY, "all")
            startActivity(intent)
        }
    }

    private fun openVod(item: VodItem) {
        lifecycleScope.launch {
            ensureSource(item.sourceId.orEmpty())
            val intent = Intent(this@SearchActivity, VodDetailActivity::class.java)
            intent.putExtra(VodDetailActivity.EXTRA_ITEM, item)
            startActivity(intent)
        }
    }

    private class HistoryAdapter(
        val onClick: (String) -> Unit,
        val onDelete: (String) -> Unit
    ) : androidx.recyclerview.widget.RecyclerView.Adapter<HistoryAdapter.VH>() {
        private val items = mutableListOf<String>()
        fun submit(list: List<String>) { items.clear(); items.addAll(list); notifyDataSetChanged() }
        override fun getItemCount() = items.size
        override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): VH {
            val v = android.view.LayoutInflater.from(parent.context)
                .inflate(R.layout.item_search_history, parent, false)
            return VH(v)
        }
        override fun onBindViewHolder(holder: VH, position: Int) {
            val term = items[position]
            holder.term.text = term
            holder.itemView.setOnClickListener { onClick(term) }
            holder.delete.setOnClickListener { onDelete(term) }
        }
        class VH(v: View) : androidx.recyclerview.widget.RecyclerView.ViewHolder(v) {
            val term: android.widget.TextView = v.findViewById(R.id.historyTerm)
            val delete: android.widget.TextView = v.findViewById(R.id.historyDelete)
        }
    }
}
