package com.novatv.player.ui.home

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.novatv.player.App
import com.novatv.player.data.FrenchFilter
import com.novatv.player.data.Repo
import com.novatv.player.model.VodItem
import com.novatv.player.ui.home.HomeRailBuilder.Prepared
import com.novatv.player.util.TimingLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Accueil Compose.
 *
 * Le chargement est découpé en trois publications pour que l'écran ne reste
 * jamais vide : le direct d'abord, puis le bandeau et les rangées de catalogue,
 * puis les genres. Tout le travail lourd (lecture du catalogue, index des
 * titres) se fait hors du fil principal. Chaque étape écrit sa durée dans le
 * journal du streaming.
 */
class HomeViewModel(app: Application) : AndroidViewModel(app) {
    private val repo: Repo by lazy { (app as App).repo }
    private val _state = MutableStateFlow(HomeUiState())
    val state: StateFlow<HomeUiState> = _state
    private var loadJob: Job? = null

    // Rotation des rangées « au hasard » : un tirage par quart d'heure.
    private val rotationSeed: Long = System.currentTimeMillis() / (15 * 60 * 1000L)

    fun load() {
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            val tAll = System.currentTimeMillis()
            val tDirect = System.currentTimeMillis()
            _state.value = HomeUiState(loading = true)

            // 1. Direct : chaînes et reprises, sans lire le catalogue.
            val liveInput = withContext(Dispatchers.IO) {
                HomeInputs(
                    channels = repo.visibleChannels(),
                    recent = repo.store.vodRecent,
                    plots = HashMap(repo.store.vodPlots),
                    imageBase = repo.imageBase().orEmpty()
                )
            }
            val liveRails = withContext(Dispatchers.Default) {
                HomeRailBuilder.liveRails(liveInput)
            }
            _state.value = HomeUiState(loading = true, rails = liveRails)
            TimingLog.log(
                "accueil: direct en ${System.currentTimeMillis() - tDirect} ms · " +
                    "${liveInput.channels.size} chaînes · ${liveRails.size} rangées"
            )

            // 2. Catalogue : mémoire quand il est déjà chargé, sinon disque.
            val tCatalog = System.currentTimeMillis()
            val catalog = withContext(Dispatchers.IO) { readCatalog() }
            TimingLog.log(
                "accueil: catalogue en ${System.currentTimeMillis() - tCatalog} ms · " +
                    "${catalog.movies.size} films · ${catalog.series.size} séries · " +
                    if (catalog.fromMemory) "depuis la mémoire" else "lu sur le disque"
            )

            val tIndex = System.currentTimeMillis()
            val prepared = withContext(Dispatchers.Default) { buildPrepared(liveInput, catalog) }
            TimingLog.log(
                "accueil: index en ${System.currentTimeMillis() - tIndex} ms · " +
                    "${prepared.films.size} films · ${prepared.series.size} séries"
            )

            val tCore = System.currentTimeMillis()
            val core = withContext(Dispatchers.Default) {
                HomeRailBuilder.core(prepared, rotationSeed)
            }
            _state.value = HomeUiState(
                loading = false,
                extendedReady = true,
                featured = core.featured,
                rails = liveRails + core.rails
            )
            TimingLog.log(
                "accueil: rangées en ${System.currentTimeMillis() - tCore} ms · ${core.rails.size} rangées"
            )

            // 3. Genres : derniers, sur le même index (aucune lecture disque).
            val tGenres = System.currentTimeMillis()
            val genres = withContext(Dispatchers.Default) {
                HomeRailBuilder.genres(prepared, rotationSeed)
            }
            if (genres.isNotEmpty()) {
                _state.value = _state.value.copy(rails = liveRails + core.rails + genres)
            }
            TimingLog.log(
                "accueil: genres en ${System.currentTimeMillis() - tGenres} ms · ${genres.size} rangées"
            )
            TimingLog.log("accueil: total en ${System.currentTimeMillis() - tAll} ms")
        }
    }

    private class Catalog(
        val movies: List<VodItem>,
        val series: List<VodItem>,
        val fromMemory: Boolean
    )

    private suspend fun readCatalog(): Catalog {
        val moviesInMemory = repo.hasVodInMemory(VodItem.KIND_MOVIE)
        val seriesInMemory = repo.hasVodInMemory(VodItem.KIND_SERIES)
        var movies = repo.cachedVod(VodItem.KIND_MOVIE)
        var series = repo.cachedVod(VodItem.KIND_SERIES)
        if (movies.isEmpty() && series.isEmpty()) {
            movies = repo.vodPreview(VodItem.KIND_MOVIE, 40)
            series = repo.vodPreview(VodItem.KIND_SERIES, 40)
            return Catalog(movies, series, fromMemory = false)
        }
        return Catalog(movies, series, fromMemory = moviesInMemory && seriesInMemory)
    }

    private fun buildPrepared(input: HomeInputs, catalog: Catalog): Prepared {
        val films = catalog.movies.filter { FrenchFilter.isFrench(it) }.ifEmpty { catalog.movies }
        val series = catalog.series.filter { FrenchFilter.isFrench(it) }.ifEmpty { catalog.series }
        return HomeRailBuilder.prepare(
            HomeInputs(
                channels = emptyList(),
                recent = emptyList(),
                films = films,
                series = series,
                plots = input.plots,
                imageBase = input.imageBase
            )
        )
    }
}
