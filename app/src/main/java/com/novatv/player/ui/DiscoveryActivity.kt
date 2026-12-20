package com.novatv.player.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.novatv.player.App
import com.novatv.player.R
import com.novatv.player.discovery.DiscoveryCache
import com.novatv.player.discovery.DiscoveryConfig
import com.novatv.player.discovery.DiscoveryRepository
import com.novatv.player.ui.adapter.DiscoveryAdapter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class DiscoveryActivity : AppCompatActivity() {

    private lateinit var container: LinearLayout
    private lateinit var loadingPane: View
    private lateinit var emptyPane: View
    private lateinit var emptyTitle: TextView
    private lateinit var emptyText: TextView

    private var repo: DiscoveryRepository? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_discovery)
        container = findViewById(R.id.sectionsContainer)
        loadingPane = findViewById(R.id.loadingPane)
        emptyPane = findViewById(R.id.emptyPane)
        emptyTitle = findViewById(R.id.emptyTitle)
        emptyText = findViewById(R.id.emptyText)

        val tmdbKey = DiscoveryConfig.apiKey(this)
        val traktKey = DiscoveryConfig.traktClientId(this)
        if (tmdbKey.isBlank() && traktKey.isBlank()) {
            showEmpty("Clé API manquante",
                "Ajoutez une clé TMDB (tmdb.api.key) ou un client id Trakt (trakt.client.id).")
            return
        }
        val cache = DiscoveryCache(this)
        val repository = DiscoveryRepository(tmdbKey, traktKey, cache) {
            val r = (application as? App)?.repo
            (r?.cachedVod(com.novatv.player.model.VodItem.KIND_MOVIE).orEmpty() +
                r?.cachedVod(com.novatv.player.model.VodItem.KIND_SERIES).orEmpty())
        }
        repo = repository

        loadingPane.isVisible = true
        lifecycleScope.launch {
            val data = withContext(Dispatchers.IO) { repository.loadAll(false) }
            withContext(Dispatchers.Main) {
                loadingPane.isVisible = false
                render(data)
            }
        }
    }

    private fun render(data: com.novatv.player.discovery.DiscoveryRepository.DiscoveryData) {
        container.removeAllViews()
        var hasAny = false
        // Films
        addSectionHeader("Films")
        for ((cat, entries) in data.movies) {
            // Ne garder que les films réellement présents dans le catalogue IPTV.
            val playable = entries.filter { it.hasPlayable }
            if (playable.isEmpty()) continue
            hasAny = true
            addRail(cat, playable)
        }
        addSectionHeader("Séries")
        for ((cat, entries) in data.series) {
            val playable = entries.filter { it.hasPlayable }
            if (playable.isEmpty()) continue
            hasAny = true
            addRail(cat, playable)
        }
        if (!hasAny) {
            showEmpty("Aucune donnée", "Vérifiez votre connexion Internet et votre clé API TMDB.")
        }
    }

    private fun addSectionHeader(text: String) {
        val tv = TextView(this).apply {
            this.text = text
            textSize = 18f
            setTextColor(getColor(R.color.accent))
            setPadding(0, 24, 0, 8)
        }
        container.addView(tv)
    }

    private fun addRail(title: String, entries: List<com.novatv.player.discovery.DiscoveryEntry>) {
        val label = TextView(this).apply {
            text = title
            textSize = 14f
            setTextColor(getColor(R.color.textDim))
            setPadding(0, 8, 0, 4)
        }
        container.addView(label)

        val rv = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@DiscoveryActivity, LinearLayoutManager.HORIZONTAL, false)
            adapter = DiscoveryAdapter { entry ->
                val intent = Intent(this@DiscoveryActivity, DiscoveryDetailActivity::class.java)
                intent.putExtra("entry_title", entry.media.title)
                intent.putExtra("entry_overview", entry.media.overview)
                intent.putExtra("entry_poster", entry.media.posterUrl)
                intent.putExtra("entry_backdrop", entry.media.backdropUrl)
                intent.putExtra("entry_rating", entry.media.rating)
                intent.putExtra("entry_year", entry.media.year)
                if (entry.vod != null) intent.putExtra(VodDetailActivity.EXTRA_ITEM, entry.vod)
                startActivity(intent)
            }
            (adapter as DiscoveryAdapter).submit(entries)
            isFocusable = false
        }
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        container.addView(rv, lp)
    }

    private fun showEmpty(title: String, text: String) {
        emptyTitle.text = title
        emptyText.text = text
        emptyPane.isVisible = true
    }
}
