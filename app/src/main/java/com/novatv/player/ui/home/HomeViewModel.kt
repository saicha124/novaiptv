package com.novatv.player.ui.home

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.novatv.player.App
import com.novatv.player.data.Charts
import com.novatv.player.data.FrenchFilter
import com.novatv.player.data.Repo
import com.novatv.player.data.Synopsis
import com.novatv.player.model.VodCategory
import com.novatv.player.model.VodItem
import com.novatv.player.ui.home.HomeRailBuilder.Prepared
import com.novatv.player.util.TimingLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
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
 *
 * Le bandeau est un film récent tiré au hasard, avec sa description et sa note.
 * Les rangées « Top du moment » suivent le classement de popularité TMDB (via
 * le worker du site), et non plus la seule note du portail.
 */
@kotlinx.coroutines.ExperimentalCoroutinesApi
class HomeViewModel(app: Application) : AndroidViewModel(app) {

    companion object {
        data class GenreSection(
            val key: String,
            val displayName: String,
            val searchKeyword: String,
            val altKeyword: String = ""
        )

        val RANDOM_MOVIE_CATEGORIES = listOf(
            GenreSection("all", "Toutes", ""),
            GenreSection("action", "Action", "Action"),
            GenreSection("comedie", "Comédie", "Comédie", "Comedie"),
            GenreSection("thriller", "Thriller", "Thriller", "Suspense"),
            GenreSection("scifi", "Sci-Fi", "Science", "Sci-Fi"),
            GenreSection("animation", "Animation", "Animation", "Anime"),
            GenreSection("horreur", "Horreur", "Horreur", "Horror"),
            GenreSection("drame", "Drame", "Drame", "Drama"),
            GenreSection("romance", "Romance", "Romance"),
            GenreSection("aventure", "Aventure", "Aventure", "Adventure"),
            GenreSection("policier", "Policier", "Policier", "Crime")
        )

        val RANDOM_SERIES_CATEGORIES = listOf(
            GenreSection("all", "Toutes", ""),
            GenreSection("action", "Action", "Action", "Adventure"),
            GenreSection("comedie", "Comédie", "Comédie", "Comedy"),
            GenreSection("drame", "Drame", "Drame", "Drama"),
            GenreSection("policier", "Policier", "Policier", "Crime"),
            GenreSection("scifi", "Sci-Fi", "Science", "Sci-Fi"),
            GenreSection("animation", "Animation", "Animation", "Anime"),
            GenreSection("thriller", "Thriller", "Thriller", "Mystery"),
            GenreSection("horreur", "Horreur", "Horreur", "Horror"),
            GenreSection("fantastique", "Fantastique", "Fantastique", "Fantasy")
        )
    }

    private val repo: Repo by lazy { (app as App).repo }
    private val _state = MutableStateFlow(HomeUiState())
    val state: StateFlow<HomeUiState> = _state
    private var loadJob: Job? = null

    // Rotation 15 min pour les rails aléatoires par catégorie.
    private val rotationTickFlow = flow {
        while (true) {
            emit(System.currentTimeMillis() / (15 * 60 * 1000L))
            delay(15 * 60 * 1000L)
        }
    }

    private data class RotInput(
        val genre: GenreSection,
        val trigger: Long,
        val tick: Long,
        val prepared: HomeRailBuilder.Prepared?
    )

    private val _preparedFlow = MutableStateFlow<HomeRailBuilder.Prepared?>(null)

    val selectedRandomMovieGenre = MutableStateFlow(RANDOM_MOVIE_CATEGORIES.first())
    val selectedRandomSeriesGenre = MutableStateFlow(RANDOM_SERIES_CATEGORIES.first())
    private val _movieRandomTrigger = MutableStateFlow(0L)
    private val _seriesRandomTrigger = MutableStateFlow(0L)
    private val _randomMoviePool = MutableStateFlow<List<VodItem>>(emptyList())
    private val _randomSeriesPool = MutableStateFlow<List<VodItem>>(emptyList())

    private data class RotInput2(
        val genre: GenreSection,
        val trigger: Long,
        val tick: Long,
        val prepared: HomeRailBuilder.Prepared?,
        val pool: List<VodItem>
    )

    val rotatingMovies: StateFlow<List<VodItem>> = combine(
        selectedRandomMovieGenre, _movieRandomTrigger, rotationTickFlow, _preparedFlow, _randomMoviePool
    ) { genre, trigger, tick, prepared, pool ->
        RotInput2(genre, trigger, tick, prepared, pool)
    }.flatMapLatest { input ->
        val genre = input.genre
        val trigger = input.trigger
        val tick = input.tick
        val prepared = input.prepared
        val pool = input.pool
        if (prepared == null) flowOf(emptyList())
        else flow {
            val base = if (genre.searchKeyword.isBlank()) prepared.films
            else if (pool.isNotEmpty()) pool
            else {
                val filtered = prepared.films.filter { matchesKeyword(it, genre.searchKeyword, genre.altKeyword) }
                if (filtered.isNotEmpty()) filtered else prepared.films
            }
            val deduped = dedupByTitle(base).take(80)
            emit(if (deduped.isEmpty()) emptyList() else deduped.shuffled(java.util.Random(trigger xor tick)).take(20))
        }
    }.flowOn(kotlinx.coroutines.Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    val rotatingSeries: StateFlow<List<VodItem>> = combine(
        selectedRandomSeriesGenre, _seriesRandomTrigger, rotationTickFlow, _preparedFlow, _randomSeriesPool
    ) { genre, trigger, tick, prepared, pool ->
        RotInput2(genre, trigger, tick, prepared, pool)
    }.flatMapLatest { input ->
        val genre = input.genre
        val trigger = input.trigger
        val tick = input.tick
        val prepared = input.prepared
        val pool = input.pool
        if (prepared == null) flowOf(emptyList())
        else flow {
            val base = if (genre.searchKeyword.isBlank()) prepared.series
            else if (pool.isNotEmpty()) pool
            else {
                val filtered = prepared.series.filter { matchesKeyword(it, genre.searchKeyword, genre.altKeyword) }
                if (filtered.isNotEmpty()) filtered else prepared.series
            }
            val deduped = dedupByTitle(base).take(80)
            emit(if (deduped.isEmpty()) emptyList() else deduped.shuffled(java.util.Random((trigger xor tick) xor 0x5DEECE66DL)).take(20))
        }
    }.flowOn(kotlinx.coroutines.Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    // Rotation des rangées « au hasard » : horloge de 15 minutes combinée à un
    // déclencheur manuel (bouton « Mélanger », changement de puce) par XOR.
    private var randomTick: Long = System.currentTimeMillis() / (15 * 60 * 1000L)
    private var randomTrigger: Long = 0L

    private fun currentSeed(): Long = randomTrigger xor randomTick

    /** Catalogue indexé gardé pour « Mélanger » et pour le classement. */
    private var preparedCache: Prepared? = null
    private var liveCache: List<HomeRail> = emptyList()
    private var topFilmsCache: List<VodItem> = emptyList()
    private var topSeriesCache: List<VodItem> = emptyList()

    fun load() {
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            val tAll = System.currentTimeMillis()
            val hidden = withContext(Dispatchers.IO) { repo.store.homeHiddenRails.toSet() }
            // Les chaînes et le catalogue appartiennent à l'IPTV active : on les
            // lit depuis le cache avant d'afficher quoi que ce soit, et on
            // rafraîchit si la source n'est pas encore chargée (premier lancement
            // après le choix du profil).
            withContext(Dispatchers.IO) {
                if (!repo.loadedForActivePlaylist()) repo.loadFromCache()
                if (repo.visibleChannels().isEmpty() && repo.store.hasSource) {
                    runCatching { repo.refresh(includeEpg = true) { } }
                    if (!repo.loadedForActivePlaylist()) repo.loadFromCache()
                }
            }
            val tDirect = System.currentTimeMillis()
            _state.value = HomeUiState(loading = true, hidden = hidden)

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
            liveCache = liveRails
            _state.value = HomeUiState(loading = true, extendedReady = false, hidden = hidden, rails = liveRails)
            TimingLog.log(
                "accueil: direct en ${System.currentTimeMillis() - tDirect} ms · " +
                    "${liveInput.channels.size} chaînes · ${liveRails.size} rangées"
            )

            // Chargement échelonné : les rangées VOD n'arrivent qu'après un
            // court délai, pour que le direct s'affiche tout de suite.
            delay(350)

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
            preparedCache = prepared
            _preparedFlow.value = prepared
            if (selectedRandomMovieGenre.value.searchKeyword.isNotBlank())
                loadRandomMovieCategory(selectedRandomMovieGenre.value)
            if (selectedRandomSeriesGenre.value.searchKeyword.isNotBlank())
                loadRandomSeriesCategory(selectedRandomSeriesGenre.value)
            TimingLog.log(
                "accueil: index en ${System.currentTimeMillis() - tIndex} ms · " +
                    "${prepared.films.size} films · ${prepared.series.size} séries"
            )

            val tCore = System.currentTimeMillis()
            randomTick = System.currentTimeMillis() / (15 * 60 * 1000L)
            val seed = currentSeed()
            val core = withContext(Dispatchers.Default) {
                HomeRailBuilder.core(prepared, seed)
            }
            val ordered = orderRails(liveRails + core.rails)
            _state.value = HomeUiState(
                loading = false,
                extendedReady = true,
                featured = core.featured,
                rails = ordered,
                hidden = hidden
            )
            TimingLog.log(
                "accueil: rangées en ${System.currentTimeMillis() - tCore} ms · ${core.rails.size} rangées"
            )

            // 2b. Classement de popularité (TMDB) et description du bandeau :
            //     publiés dès qu'ils arrivent, sans bloquer l'écran.
            launch { updatePopularity(prepared, hidden) }
            launch { loadFeaturedPlot(liveInput, prepared) }

            // 3. Genres : derniers, sur le même index (aucune lecture disque).
            val tGenres = System.currentTimeMillis()
            val genres = withContext(Dispatchers.Default) {
                HomeRailBuilder.genres(prepared, currentSeed())
            }
            _state.value = _state.value.copy(
                rails = orderRails((_state.value.rails + genres).distinctBy { it.id })
            )
            TimingLog.log(
                "accueil: genres en ${System.currentTimeMillis() - tGenres} ms · ${genres.size} rangées"
            )
            TimingLog.log("accueil: total en ${System.currentTimeMillis() - tAll} ms")

            // Si le catalogue en cache ne suffit pas (aucun film ou aucune rangée
            // de genre), on charge le catalogue complet du portail en arrière-plan
            // puis on republie l'accueil. Cela ramène les films des catégories.
            val hasAllGenreRails = HomeRailBuilder.GENRES.all { g ->
                _state.value.rails.any { it.id == g.id }
            }
            if (prepared.films.isEmpty() || prepared.series.isEmpty() || !hasAllGenreRails) {
                launch {
                    // Chargement ciblé : une catégorie du portail par genre, pour
                    // remplir les rangées de genre sans télécharger tout le portail.
                    val movies = withContext(Dispatchers.IO) {
                        val categories = runCatching { repo.vodCategories(VodItem.KIND_MOVIE) }
                            .getOrDefault(emptyList())
                        val used = mutableSetOf<String>()
                        val collected = LinkedHashMap<String, VodItem>()
                        for (genre in HomeRailBuilder.GENRES) {
                            val match = categories.firstOrNull { cat ->
                                !used.contains(cat.id) &&
                                    genre.words.any { word ->
                                        HomeRailBuilder.fold(cat.name)
                                            .contains(HomeRailBuilder.fold(word))
                                    }
                            }
                            if (match == null) continue
                            used.add(match.id)
                            val items = runCatching {
                                repo.loadVodCategory(VodItem.KIND_MOVIE, match.id, match.name)
                            }.getOrDefault(emptyList())
                            items.forEach { collected[it.id] = it }
                        }
                        if (collected.isEmpty()) {
                            runCatching { repo.vodPreview(VodItem.KIND_MOVIE, 80) }
                                .getOrDefault(emptyList())
                        } else {
                            collected.values.toList()
                        }
                    }
                    val series = withContext(Dispatchers.IO) {
                        runCatching { repo.vodPreview(VodItem.KIND_SERIES, 80) }
                            .getOrDefault(emptyList())
                    }
                    if (movies.isEmpty() && series.isEmpty()) return@launch
                    val newFilms = if (movies.isNotEmpty()) {
                        val filtered = movies.filter { FrenchFilter.isFrench(it) }.ifEmpty { movies }
                        (prepared.films + filtered).distinctBy { it.id }
                    } else prepared.films
                    val newSeries = if (series.isNotEmpty()) {
                        val filtered = series.filter { FrenchFilter.isFrench(it) }.ifEmpty { series }
                        (prepared.series + filtered).distinctBy { it.id }
                    } else prepared.series
                    val newPrepared = withContext(Dispatchers.Default) {
                        HomeRailBuilder.prepare(
                            HomeInputs(
                                channels = emptyList(),
                                recent = emptyList(),
                                films = newFilms,
                                series = newSeries,
                                plots = liveInput.plots,
                                imageBase = liveInput.imageBase
                            )
                        )
                    }
                    preparedCache = newPrepared
                    _preparedFlow.value = newPrepared
                    val seed = currentSeed()
                    val core = withContext(Dispatchers.Default) {
                        HomeRailBuilder.core(newPrepared, seed, topFilmsCache, topSeriesCache)
                    }
                    val genres = withContext(Dispatchers.Default) {
                        HomeRailBuilder.genres(newPrepared, seed)
                    }
                    _state.value = _state.value.copy(
                        featured = core.featured ?: _state.value.featured,
                        rails = orderRails(liveCache + core.rails + genres).distinctBy { it.id }
                    )
                    // Rejouer le classement TMDB sur le catalogue fraîchement chargé.
                    launch { updatePopularity(newPrepared, hidden) }
                }
            }
        }
    }

    /**
     * Classement « du moment » : les titres les plus populaires de TMDB (films
     * et séries), complétés par le classement IMDb, rapprochés du catalogue de
     * l'abonnement. On garde l'ordre du site, donc les films récents passent
     * avant les anciens. Sans réseau, le classement local récent reste affiché.
     */
    private suspend fun updatePopularity(prepared: Prepared, hidden: Set<String>) {
        val t0 = System.currentTimeMillis()
        val tmdbMovies = withContext(Dispatchers.IO) {
            runCatching { repo.tmdbTrending(VodItem.KIND_MOVIE) }.getOrDefault(emptyList())
        }
        val tmdbSeries = withContext(Dispatchers.IO) {
            runCatching { repo.tmdbTrending(VodItem.KIND_SERIES) }.getOrDefault(emptyList())
        }
        val imdbMovies = withContext(Dispatchers.IO) {
            runCatching { repo.imdbMoviemeterCached(VodItem.KIND_MOVIE) }.getOrDefault(emptyList())
        }
        val imdbSeries = withContext(Dispatchers.IO) {
            runCatching { repo.imdbMoviemeterCached(VodItem.KIND_SERIES) }.getOrDefault(emptyList())
        }
        // Films : classement AlloCiné (français) en priorité, sinon TMDB + IMDb.
        val allocineMovies = withContext(Dispatchers.IO) {
            runCatching { repo.topChart(VodItem.KIND_MOVIE) }.getOrDefault(emptyList())
        }
        val movieChart = if (allocineMovies.isNotEmpty()) allocineMovies
        else (tmdbMovies + imdbMovies).distinct()
        val seriesChart = (tmdbSeries + imdbSeries).distinct()
        if (movieChart.isEmpty() && seriesChart.isEmpty()) {
            TimingLog.log("accueil: classement du moment indisponible, classement local gardé")
            return
        }
        val currentYear = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)
        val pair = withContext(Dispatchers.Default) {
            val recentFilms = prepared.films
            val recentSeries = prepared.series
            val films = if (movieChart.isEmpty()) emptyList()
            else Charts.ranked(recentFilms, movieChart, HomeRailBuilder.RAIL_CARDS)
            val series = if (seriesChart.isEmpty()) emptyList()
            else Charts.ranked(recentSeries, seriesChart, HomeRailBuilder.RAIL_CARDS)
            films to series
        }
        if (pair.first.size < 2 && pair.second.size < 2) return
        topFilmsCache = pair.first
        topSeriesCache = pair.second
        val cards = prepared.cards
        val rails = _state.value.rails.map { rail ->
            when {
                rail.id == "top_movies" && pair.first.isNotEmpty() ->
                    rail.copy(cards = cards.cards(pair.first))
                rail.id == "top_series" && pair.second.isNotEmpty() ->
                    rail.copy(cards = cards.cards(pair.second))
                else -> rail
            }
        }
        _state.value = _state.value.copy(rails = rails, hidden = hidden)
        TimingLog.log(
            "accueil: classement du moment en ${System.currentTimeMillis() - t0} ms · " +
                "${pair.first.size}/${movieChart.size} films · ${pair.second.size}/${seriesChart.size} séries"
        )
    }

    /**
     * Description du film à l'affiche : elle vient du portail quand il la donne,
     * sinon de la fiche publique (TMDB/IMDb/Wikipédia). Le bandeau affiche
     * toujours une description, jamais un texte vide.
     */
    private suspend fun loadFeaturedPlot(input: HomeInputs, prepared: Prepared) {
        val shown = _state.value.featured ?: return
        if (shown.plot.length > 40) return
        val currentYear = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)
        val candidates = prepared.films.filter { film ->
            val year = film.year.orEmpty().filter { it.isDigit() }.take(4).toIntOrNull() ?: 0
            !film.poster.isNullOrBlank() && (year == 0 || year >= currentYear - 1)
        }.take(6)
        if (candidates.isEmpty()) return
        for (candidate in candidates) {
            val known = input.plots[candidate.id].orEmpty()
            val plot = if (known.length > 40) known else withContext(Dispatchers.IO) {
                runCatching {
                    val year = candidate.year.orEmpty().filter { it.isDigit() }.take(4).toIntOrNull() ?: 0
                    Synopsis.fetch(repo.httpClient(), candidate.name, year)
                }.getOrDefault("")
            }
            if (plot.length > 40) {
                val featured = _state.value.featured
                if (featured?.vodItem?.id == shown.vodItem?.id) {
                    _state.value = _state.value.copy(
                        featured = featured?.copy(
                            plot = plot,
                            title = if (featured.vodItem?.id == candidate.id) candidate.name
                            else featured.title,
                            poster = prepared.cards.poster(candidate) ?: featured.poster,
                            backdrop = prepared.cards.poster(candidate) ?: featured.backdrop,
                            rating = candidate.rating.orEmpty().trim().replace('.', ','),
                            vodItem = candidate
                        )
                    )
                }
                return
            }
        }
    }

    /** Ordre d'affichage des rangées selon le guide (accueil). */
    private fun orderRails(rails: List<HomeRail>): List<HomeRail> {
        val order = listOf(
            "live", "primetime", "recent_movies", "recent_series", "sport", "resume",
            "top_movies", "random_movies"
        ) + HomeRailBuilder.GENRES.map { it.id } + listOf("top_series", "random_series")
        val index = order.withIndex().associate { it.value to it.index }
        return rails.sortedBy { index[it.id] ?: Int.MAX_VALUE }
    }

    /** Coche ou décoche une ligne : le choix est gardé d'un lancement à l'autre. */
    fun setRailHidden(id: String, hidden: Boolean) {
        val set = _state.value.hidden.toMutableSet()
        if (hidden) set.add(id) else set.remove(id)
        _state.value = _state.value.copy(hidden = set)
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { repo.store.homeHiddenRails = set.toMutableSet() }
        }
    }

    private fun matchesKeyword(item: VodItem, keyword: String, alt: String): Boolean {
        if (keyword.isBlank()) return true
        val text = HomeRailBuilder.fold(item.name + " " + (item.category ?: ""))
        if (text.contains(HomeRailBuilder.fold(keyword))) return true
        if (alt.isNotBlank() && text.contains(HomeRailBuilder.fold(alt))) return true
        return false
    }

    private fun dedupByTitle(items: List<VodItem>): List<VodItem> {
        val groups = LinkedHashMap<String, VodItem>()
        for (item in items) {
            val key = HomeRailBuilder.keyOf(item.name)
            if (key !in groups) groups[key] = item
        }
        return groups.values.toList()
    }

    fun selectRandomMovieGenre(genre: GenreSection) {
        selectedRandomMovieGenre.value = genre
        _movieRandomTrigger.value = System.nanoTime()
        if (genre.searchKeyword.isNotBlank()) loadRandomMovieCategory(genre)
        else _randomMoviePool.value = emptyList()
    }

    private fun loadRandomMovieCategory(genre: GenreSection) {
        viewModelScope.launch {
            val categories = withContext(Dispatchers.IO) {
                runCatching { repo.vodCategories(VodItem.KIND_MOVIE) }.getOrDefault(emptyList())
            }
            val match = categories.firstOrNull { cat ->
                val n = HomeRailBuilder.fold(cat.name)
                n.contains(HomeRailBuilder.fold(genre.searchKeyword)) ||
                    (genre.altKeyword.isNotBlank() &&
                        n.contains(HomeRailBuilder.fold(genre.altKeyword)))
            }
            if (match == null) {
                _randomMoviePool.value = emptyList()
                return@launch
            }
            val items = withContext(Dispatchers.IO) {
                runCatching { repo.loadVodCategory(VodItem.KIND_MOVIE, match.id, match.name) }
                    .getOrDefault(emptyList())
            }
            _randomMoviePool.value = items.filter { FrenchFilter.isFrench(it) }.ifEmpty { items }
        }
    }

    fun triggerRandomMoviesRefresh() {
        _movieRandomTrigger.value = System.nanoTime()
    }

    fun selectRandomSeriesGenre(genre: GenreSection) {
        selectedRandomSeriesGenre.value = genre
        _seriesRandomTrigger.value = System.nanoTime()
        if (genre.searchKeyword.isNotBlank()) loadRandomSeriesCategory(genre)
        else _randomSeriesPool.value = emptyList()
    }

    private fun loadRandomSeriesCategory(genre: GenreSection) {
        viewModelScope.launch {
            val categories = withContext(Dispatchers.IO) {
                runCatching { repo.vodCategories(VodItem.KIND_SERIES) }.getOrDefault(emptyList())
            }
            val match = categories.firstOrNull { cat ->
                val n = HomeRailBuilder.fold(cat.name)
                n.contains(HomeRailBuilder.fold(genre.searchKeyword)) ||
                    (genre.altKeyword.isNotBlank() &&
                        n.contains(HomeRailBuilder.fold(genre.altKeyword)))
            }
            if (match == null) {
                _randomSeriesPool.value = emptyList()
                return@launch
            }
            val items = withContext(Dispatchers.IO) {
                runCatching { repo.loadVodCategory(VodItem.KIND_SERIES, match.id, match.name) }
                    .getOrDefault(emptyList())
            }
            _randomSeriesPool.value = items.filter { FrenchFilter.isFrench(it) }.ifEmpty { items }
        }
    }

    fun triggerRandomSeriesRefresh() {
        _seriesRandomTrigger.value = System.nanoTime()
    }

    /** « Mélanger » : nouveau tirage des rangées aléatoires, sans relire le disque. */
    fun mix() {
        val prepared = preparedCache ?: return
        randomTrigger = System.nanoTime()
        _preparedFlow.value = prepared
        _movieRandomTrigger.value = System.nanoTime()
        _seriesRandomTrigger.value = System.nanoTime()
        val seed = currentSeed()
        viewModelScope.launch {
            val core = withContext(Dispatchers.Default) {
                HomeRailBuilder.core(prepared, seed, topFilmsCache, topSeriesCache)
            }
            val genres = withContext(Dispatchers.Default) {
                HomeRailBuilder.genres(prepared, seed)
            }
            _state.value = _state.value.copy(
                featured = core.featured ?: _state.value.featured,
                rails = orderRails(liveCache + core.rails + genres)
            )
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
