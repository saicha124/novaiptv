package com.novatv.player.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import com.novatv.player.App
import com.novatv.player.R
import com.novatv.player.data.Repo
import com.novatv.player.databinding.ActivitySearchBinding
import com.novatv.player.model.Channel
import com.novatv.player.model.VodItem
import com.novatv.player.ui.adapter.ChannelAdapter
import com.novatv.player.ui.adapter.ChannelRow
import com.novatv.player.ui.adapter.PosterAdapter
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
    }

    private lateinit var binding: ActivitySearchBinding
    private val repo: Repo by lazy { (application as App).repo }

    private lateinit var channelAdapter: ChannelAdapter
    private lateinit var movieAdapter: PosterAdapter
    private lateinit var seriesAdapter: PosterAdapter

    private var query: String = ""
    private var filter: Int = FILTER_ALL
    private var searchJob: Job? = null

    private var channelResults: List<Channel> = emptyList()
    private var movieResults: List<VodItem> = emptyList()
    private var seriesResults: List<VodItem> = emptyList()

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

        // Onglets de filtre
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
            if (query.isBlank()) {
                searchJob?.cancel()
                channelResults = emptyList()
                movieResults = emptyList()
                seriesResults = emptyList()
                render()
            } else {
                startSearch()
            }
        }

        binding.searchInput.requestFocus()
        renderHistory()
        render()
    }

    private fun setFilter(f: Int) {
        filter = f
        render()
    }

    private fun startSearch() {
        searchJob?.cancel()
        searchJob = lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                val q = query.lowercase()
                channelResults = repo.visibleChannels().filter { repo.displayName(it).lowercase().contains(q) }
                val movies = repo.loadVod(VodItem.KIND_MOVIE)
                val series = repo.loadVod(VodItem.KIND_SERIES)
                movieResults = movies.filter { it.name.lowercase().contains(q) }
                seriesResults = series.filter { it.name.lowercase().contains(q) }
            }
            // Ajouter à l'historique si la requête est significative
            if (query.length >= 2) addToHistory(query)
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
        binding.historyTitle.visibility = if (query.isBlank()) View.VISIBLE else View.GONE
        binding.historyGrid.visibility = if (query.isBlank()) View.VISIBLE else View.GONE
        binding.clearHistory.visibility = if (query.isBlank() && history.isNotEmpty()) View.VISIBLE else View.GONE
        // Remplir l'adaptateur d'historique via un RecyclerView simple
        // (réutilisation d'un adapter générique n'est pas disponible ; on utilise
        //  un adapter interne minimal).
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

        // Compteurs
        binding.tabAll.text = "Tous (${channelResults.size + movieResults.size + seriesResults.size})"
        binding.tabChannels.text = "Chaînes (${channelResults.size})"
        binding.tabMovies.text = "Films (${movieResults.size})"
        binding.tabSeries.text = "Séries (${seriesResults.size})"

        // Visibilité des zones selon le filtre
        val showChannels = filter == FILTER_ALL || filter == FILTER_CHANNELS
        val showMovies = filter == FILTER_ALL || filter == FILTER_MOVIES
        val showSeries = filter == FILTER_ALL || filter == FILTER_SERIES

        binding.channelGrid.visibility = if (showChannels && channelResults.isNotEmpty()) View.VISIBLE else View.GONE
        binding.movieGrid.visibility = if (showMovies && movieResults.isNotEmpty()) View.VISIBLE else View.GONE
        binding.seriesGrid.visibility = if (showSeries && seriesResults.isNotEmpty()) View.VISIBLE else View.GONE

        // En mode Tous, on affiche les rails ; en filtré, les grilles.
        // (Ici on réutilise les grilles pour tous les cas pour rester simple.)

        channelAdapter.submit(channelResults.map { ChannelRow(it, it.group, false, repo.displayName(it)) })
        movieAdapter.submit(movieResults)
        seriesAdapter.submit(seriesResults)

        // Suggestions : titres commençant par la saisie
        val suggestions = (channelResults.map { repo.displayName(it) } + movieResults.map { it.name } + seriesResults.map { it.name })
            .filter { it.lowercase().startsWith(query.lowercase()) }
            .distinct()
            .take(6)
        renderSuggestions(suggestions)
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
            chip.setPadding(24, 12, 24, 12)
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
