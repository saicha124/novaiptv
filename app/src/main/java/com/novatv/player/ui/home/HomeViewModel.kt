package com.novatv.player.ui.home

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.novatv.player.App
import com.novatv.player.data.FrenchFilter
import com.novatv.player.data.Repo
import com.novatv.player.model.Channel
import com.novatv.player.model.VodItem
import com.novatv.player.util.ImageUrls
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.abs

data class HomeFeatured(val title: String, val plot: String, val poster: String? = null, val vodItem: VodItem? = null)

data class HomeUiState(
    val loading: Boolean = true,
    val extendedReady: Boolean = false,
    val featured: HomeFeatured? = null,
    val rails: List<HomeRail> = emptyList()
)

class HomeViewModel(app: Application) : AndroidViewModel(app) {
    private val repo: Repo by lazy { (app as App).repo }
    private val _state = MutableStateFlow(HomeUiState())
    val state: StateFlow<HomeUiState> = _state

    // 15-min rotation tick
    private var rotationSeed: Long = System.currentTimeMillis() / (15 * 60 * 1000L)

    fun load() {
        viewModelScope.launch {
            _state.value = HomeUiState(loading = true)
            // t=0 : live rails first
            val liveRails = buildLiveRails()
            _state.value = HomeUiState(loading = false, extendedReady = false, rails = liveRails)

            // t=350ms : unlock VOD rails
            delay(350)
            _state.value = _state.value.copy(extendedReady = true, loading = true)

            val (movies, series) = withContext(kotlinx.coroutines.Dispatchers.IO) {
                val m = repo.cachedVod(VodItem.KIND_MOVIE)
                val s = repo.cachedVod(VodItem.KIND_SERIES)
                if (m.isEmpty() && s.isEmpty()) {
                    repo.vodPreview(VodItem.KIND_MOVIE, 40) to repo.vodPreview(VodItem.KIND_SERIES, 40)
                } else m to s
            }

            val films = dedupVods(movies.filter { FrenchFilter.isFrench(it) }.ifEmpty { movies })
            val seriesFr = dedupSeries(series.filter { FrenchFilter.isFrench(it) }.ifEmpty { series })

            val rails = ArrayList<HomeRail>()
            rails.addAll(liveRails)

            // Continue watching
            val recents = repo.store.vodRecent
                .filter { it.id in (movies + series).map { v -> v.id }.toSet() }
                .filter { FrenchFilter.isFrench(it) }
                .take(15)
            if (recents.isNotEmpty()) {
                rails.add(HomeRail("⏱️ Reprendre", recents.map { RailCard(it.name, subtitle = repo.store.vodPlot(it.id).ifBlank { it.year ?: it.category ?: "Description non disponible" }, imageUrl = ImageUrls.absolute(it.poster.orEmpty(), repo.imageBase()).takeIf { it.isNotBlank() }, vodItem = it) }))
            }

            // Hero featured selection order
            val newMovies = recentByYear(films).take(30)
            val top15 = films.sortedByDescending { it.rating?.toDoubleOrNull() ?: 0.0 }.take(15)
            val featuredItem = top15.firstOrNull { !it.poster.isNullOrBlank() }
                ?: newMovies.firstOrNull { !it.poster.isNullOrBlank() }
                ?: top15.firstOrNull()
                ?: newMovies.firstOrNull()
                ?: films.firstOrNull()
            val featured = featuredItem?.let { HomeFeatured(it.name, repo.store.vodPlot(it.id).ifBlank { it.year ?: it.category ?: "Description non disponible" }, ImageUrls.absolute(it.poster.orEmpty(), repo.imageBase()).takeIf { it.isNotBlank() }, it) }

            // Nouveautés
            if (newMovies.isNotEmpty()) {
                rails.add(HomeRail("🆕 Nouveautés Films", newMovies.take(20).map { RailCard(it.name, subtitle = repo.store.vodPlot(it.id).ifBlank { it.year ?: it.category ?: "Description non disponible" }, imageUrl = ImageUrls.absolute(it.poster.orEmpty(), repo.imageBase()).takeIf { it.isNotBlank() }, vodItem = it) }))
            }
            val newSeries = recentByYear(seriesFr).take(30)
            if (newSeries.isNotEmpty()) {
                rails.add(HomeRail("🆕 Nouveautés Séries", newSeries.take(20).map { RailCard(it.name, subtitle = repo.store.vodPlot(it.id).ifBlank { it.year ?: it.category ?: "Description non disponible" }, imageUrl = ImageUrls.absolute(it.poster.orEmpty(), repo.imageBase()).takeIf { it.isNotBlank() }, vodItem = it) }))
            }

            // Top 100 by rating (local) - TMDB cross-match not ported
            val topFilms = films.sortedByDescending { it.rating?.toDoubleOrNull() ?: 0.0 }.take(20)
            if (topFilms.isNotEmpty()) {
                rails.add(HomeRail("🔥 Top film du moment", topFilms.map { RailCard(it.name, subtitle = repo.store.vodPlot(it.id).ifBlank { it.year ?: it.category ?: "Description non disponible" }, imageUrl = ImageUrls.absolute(it.poster.orEmpty(), repo.imageBase()).takeIf { it.isNotBlank() }, vodItem = it) }))
            }
            val topSeries = seriesFr.sortedByDescending { it.rating?.toDoubleOrNull() ?: 0.0 }.take(20)
            if (topSeries.isNotEmpty()) {
                rails.add(HomeRail("🔥 Top séries du moment", topSeries.map { RailCard(it.name, subtitle = repo.store.vodPlot(it.id).ifBlank { it.year ?: it.category ?: "Description non disponible" }, imageUrl = ImageUrls.absolute(it.poster.orEmpty(), repo.imageBase()).takeIf { it.isNotBlank() }, vodItem = it) }))
            }

            // Random rails with 15-min rotation
            val randomFilms = seededShuffle(films, rotationSeed).take(20)
            if (randomFilms.isNotEmpty()) {
                rails.add(HomeRail("🎲 20 films au hasard", randomFilms.map { RailCard(it.name, subtitle = repo.store.vodPlot(it.id).ifBlank { it.year ?: it.category ?: "Description non disponible" }, imageUrl = ImageUrls.absolute(it.poster.orEmpty(), repo.imageBase()).takeIf { it.isNotBlank() }, vodItem = it) }))
            }
            // Genre rails
            listOf("Action", "Comédie", "Thriller", "Animation", "Science", "Drame", "Horreur", "Romance").forEach { g ->
                val picks = films.filter { (it.category ?: "").contains(g, ignoreCase = true) || it.name.contains(g, ignoreCase = true) }
                val deduped = dedupVods(picks).take(20)
                if (deduped.size >= 2) {
                    val shuffled = seededShuffle(deduped, rotationSeed xor g.lowercase().hashCode().toLong()).take(20)
                    rails.add(HomeRail(g, shuffled.map { RailCard(it.name, subtitle = repo.store.vodPlot(it.id).ifBlank { it.year ?: it.category ?: "Description non disponible" }, imageUrl = ImageUrls.absolute(it.poster.orEmpty(), repo.imageBase()).takeIf { it.isNotBlank() }, vodItem = it) }))
                }
            }

            _state.value = HomeUiState(loading = false, extendedReady = true, featured = featured, rails = rails)
        }
    }

    private fun buildLiveRails(): List<HomeRail> {
        val out = ArrayList<HomeRail>()
        val channels = repo.visibleChannels()
        val french = channels.filter { ch ->
            val n = "${ch.group} ${ch.name}".lowercase(Locale.ROOT)
            n.contains("fr:") || n.contains("fr|") || n.contains("france") || n.contains("tnt") || n.contains("[fr]")
        }.filter { ch ->
            val n = "${ch.group} ${ch.name}".lowercase(Locale.ROOT)
            !n.contains("4k") && !n.contains("uhd") && !n.contains("hevc") && !n.contains("afrique")
        }.distinctBy { normalizeChannel(it.name) }.take(25)
        if (french.isNotEmpty()) {
            out.add(HomeRail("📺 En ce moment à la TV", french.map { RailCard(it.name, subtitle = it.group, imageUrl = ImageUrls.absolute(it.logo, repo.imageBase()).takeIf { it.isNotBlank() }, channel = it) }))
        }
        val sport = channels.filter { ch ->
            val n = "${ch.group} ${ch.name}".lowercase(Locale.ROOT)
            n.contains("sport") || n.contains("bein") || n.contains("foot") || n.contains("rmc") || n.contains("eurosport") || n.contains("dazn")
        }.filter { ch ->
            val n = "${ch.group} ${ch.name}".lowercase(Locale.ROOT)
            !n.contains("4k") && !n.contains("uhd") && !n.contains("hevc")
        }.distinctBy { normalizeChannel(it.name) }.take(20)
        if (sport.isNotEmpty()) {
            out.add(HomeRail("⚽ Chaînes Sport en direct", sport.map { RailCard(it.name, subtitle = it.group, imageUrl = ImageUrls.absolute(it.logo, repo.imageBase()).takeIf { it.isNotBlank() }, channel = it) }))
        }
        val recent = repo.store.vodRecent.take(15)
        if (recent.isNotEmpty()) {
            out.add(HomeRail("🕒 Chaînes récentes", recent.map { RailCard(it.name, subtitle = repo.store.vodPlot(it.id).ifBlank { it.year ?: it.category ?: "Description non disponible" }, imageUrl = ImageUrls.absolute(it.poster.orEmpty(), repo.imageBase()).takeIf { it.isNotBlank() }, vodItem = it) }))
        }
        return out
    }

    private fun recentByYear(items: List<VodItem>): List<VodItem> {
        val currentYear = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)
        return items.sortedWith(
            compareByDescending<VodItem> { yearOf(it) == currentYear }
                .thenByDescending { yearOf(it) }
        )
    }

    private fun yearOf(item: VodItem): Int {
        val y = item.year ?: ""
        return Regex("\\d{4}").find(y)?.value?.toIntOrNull() ?: 0
    }

    private fun dedupVods(items: List<VodItem>): List<VodItem> {
        val groups = LinkedHashMap<String, MutableList<VodItem>>()
        for (v in items) {
            val key = normalizeVodName(v.name)
            groups.getOrPut(key) { mutableListOf() }.add(v)
        }
        val out = ArrayList<VodItem>()
        for ((_, group) in groups) {
            if (group.size == 1) { out.add(group[0]); continue }
            val best = group.maxByOrNull { qualityScore(it.name) } ?: group[0]
            out.add(best)
        }
        return out
    }

    private fun dedupSeries(items: List<VodItem>): List<VodItem> = dedupVods(items)

    private fun normalizeVodName(name: String): String {
        var s = name.lowercase(Locale.ROOT)
        s = s.replace(Regex("\\[fr\\]|\\(19\\d{2}\\)|\\(20\\d{2}\\)"), " ")
        s = s.replace(Regex("4k|uhd|fhd|1080p|720p|hd|sd|hevc|h265|hdr|atmos|bluray|truefrench|multi|vf|vostfr"), " ")
        s = s.replace(Regex("[^a-z0-9 ]"), " ")
        s = s.replace(Regex("\\s+"), " ").trim()
        return s
    }

    private fun normalizeChannel(name: String): String {
        var s = name.lowercase(Locale.ROOT)
        s = s.replace(Regex("\\[fr\\]|fr:|fr\\||tnt"), " ")
        s = s.replace(Regex("4k|uhd|fhd|hd|hevc"), " ")
        s = s.replace(Regex("[^a-z0-9 ]"), " ")
        s = s.replace(Regex("\\s+"), " ").trim()
        return s
    }

    private fun qualityScore(name: String): Int {
        val n = name.lowercase(Locale.ROOT)
        return when {
            n.contains("720") || n.contains("hd") -> 5
            n.contains("1080") || n.contains("fhd") -> 4
            n.contains("4k") || n.contains("uhd") || n.contains("2160") -> 3
            else -> 2
        }
    }

    private fun seededShuffle(items: List<VodItem>, seed: Long): List<VodItem> {
        return items.shuffled(java.util.Random(seed))
    }
}