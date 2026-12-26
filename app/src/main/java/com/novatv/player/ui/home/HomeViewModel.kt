package com.novatv.player.ui.home

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.novatv.player.App
import com.novatv.player.data.Charts
import com.novatv.player.data.FrenchFilter
import com.novatv.player.data.Repo
import com.novatv.player.ui.PlayerActivity
import com.novatv.player.data.Synopsis
import com.novatv.player.discovery.DiscoveryCache
import com.novatv.player.discovery.DiscoveryConfig
import com.novatv.player.discovery.DiscoveryRepository
import com.novatv.player.discovery.TmdbClient
import com.novatv.player.model.VodCategory
import com.novatv.player.model.VodItem
import com.novatv.player.ui.home.HomeRailBuilder.Prepared
import com.novatv.player.util.ImageUrls
import com.novatv.player.util.TimingLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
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
        /** Durée d'un tirage : 15 min, calé sur l'horloge (10:00, 10:15, 10:30…). */
        private const val ROTATION_SLOT_MS = 15 * 60 * 1000L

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

    private val _preparedFlow = MutableStateFlow<HomeRailBuilder.Prepared?>(null)

    val selectedRandomMovieGenre = MutableStateFlow(RANDOM_MOVIE_CATEGORIES.first())
    val selectedRandomSeriesGenre = MutableStateFlow(RANDOM_SERIES_CATEGORIES.first())
    private val _randomMoviePool = MutableStateFlow<List<VodItem>>(emptyList())
    private val _randomSeriesPool = MutableStateFlow<List<VodItem>>(emptyList())

    // Les listes aléatoires vivent dans l'état principal de l'écran : un clic
    // sur « Mélanger » ou sur un onglet remplace la liste et recrée la rangée
    // tout de suite, sans attendre le portail. Le tirage automatique reprend
    // toutes les 15 min.

    /** Quart d'heure affiché : change toutes les 15 min (10:00, 10:15, 10:30…). */
    private var lastRotationSlot: Long = System.currentTimeMillis() / ROTATION_SLOT_MS

    init {
        viewModelScope.launch {
            while (true) {
                val now = System.currentTimeMillis()
                val next = ((now / ROTATION_SLOT_MS) + 1) * ROTATION_SLOT_MS
                delay((next - now).coerceAtLeast(1_000L))
                refreshIfNewSlot()
            }
        }
    }

    /**
     * Nouveau tirage quand le quart d'heure a changé. Appelé par la minuterie
     * (écran allumé) et au retour dans l'application : Android gèle les
     * minuteurs en arrière-plan, donc le contrôle au réveil est nécessaire.
     */
    fun refreshIfNewSlot() {
        val slot = System.currentTimeMillis() / ROTATION_SLOT_MS
        if (slot <= lastRotationSlot) return
        lastRotationSlot = slot
        if (preparedCache == null) return
        TimingLog.log("accueil: renouvellement 15 min · quart d'heure=$slot")
        mix()
    }

    // Tirage synchrone : la liste change dans la même image que le clic, donc
    // un onglet ne peut plus laisser l'ancienne liste avec la nouvelle
    // étiquette pendant que la catégorie du portail se charge.
    private fun refreshRotatingMovies(seed: Long = System.nanoTime()) {
        if (_preparedFlow.value == null) return
        val genre = selectedRandomMovieGenre.value
        val pool = _randomMoviePool.value
        val tick = System.currentTimeMillis() / (15 * 60 * 1000L)
        // Le pool du portail est préféré (plus large). Avant qu'il ne soit
        // chargé, on retombe sur le catalogue en cache complet (et non sur le
        // sous-ensemble déjà préparé), pour garder de la variété à chaque
        // « Mélanger ».
        val base = if (pool.isNotEmpty()) pool
        else {
            val cached = repo.cachedVod(VodItem.KIND_MOVIE)
            val fallback = if (cached.isNotEmpty()) cached else _preparedFlow.value?.allFilms.orEmpty()
            frenchPrefer(keywordFilter(fallback, genre))
        }
        val items = mixByCategory(base, seed xor tick, 20)
        _state.update { it.copy(rotatingMovies = items, movieRotation = it.movieRotation + 1) }
        TimingLog.log(
            "accueil: mélange films · ${items.size} films · ${genre.displayName} · " +
                items.take(3).joinToString(" | ") { item -> item.name }
        )
    }

    private fun refreshRotatingSeries(seed: Long = System.nanoTime()) {
        if (_preparedFlow.value == null) return
        val genre = selectedRandomSeriesGenre.value
        val pool = _randomSeriesPool.value
        val tick = System.currentTimeMillis() / (15 * 60 * 1000L)
        val base = if (pool.isNotEmpty()) pool
        else {
            val cached = repo.cachedVod(VodItem.KIND_SERIES)
            val fallback = if (cached.isNotEmpty()) cached else _preparedFlow.value?.series.orEmpty()
            frenchPrefer(keywordFilter(fallback, genre))
        }
        val deduped = dedupByTitle(base).take(80)
        val items = if (deduped.isEmpty()) emptyList()
        else deduped.shuffled(java.util.Random((seed xor tick) xor 0x5DEECE66DL)).take(20)
        _state.update { it.copy(rotatingSeries = items, seriesRotation = it.seriesRotation + 1) }
        TimingLog.log(
            "accueil: mélange séries · ${items.size} séries · ${genre.displayName} · " +
                items.take(3).joinToString(" | ") { item -> item.name }
        )
    }

    // Rotation des rangées « au hasard » : horloge de 15 minutes combinée à un
    // déclencheur manuel (bouton « Mélanger », changement de puce) par XOR.
    private var randomTick: Long = System.currentTimeMillis() / ROTATION_SLOT_MS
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
            TimingLog.log(
                "accueil: démarrage · playlists=${repo.store.playlists.size} · " +
                    repo.channelsDiagnostics()
            )
            val (hidden, hasSource) = withContext(Dispatchers.IO) {
                // Une IPTV enregistrée (playlist) compte aussi comme source, même
                // si l'ancienne configuration héritée n'a pas de source directe.
                if (repo.store.playlists.isNotEmpty() && repo.store.activePlaylistId.isBlank()) {
                    repo.store.playlists.firstOrNull()?.let { repo.store.activatePlaylist(it.id) }
                    repo.resetMemory()
                }
                val hs = repo.store.playlists.isNotEmpty() || repo.store.hasSource
                repo.store.homeHiddenRails.toSet() to hs
            }
            // Publication immédiate : l'écran affiche tout de suite un état de
            // chargement clair (ou l'invite d'ajout si aucune IPTV n'est configurée).
            _state.value = HomeUiState(
                loading = hasSource,
                hasSource = hasSource,
                statusMessage = if (hasSource) "Chargement des chaînes…" else "",
                hidden = hidden
            )
            if (!hasSource) return@launch

            var syncError = ""
            // Les chaînes et le catalogue appartiennent à l'IPTV active : si le
            // cache est vide, on synchronise uniquement les chaînes (sans bloquer
            // sur l'EPG) pour que l'accueil s'affiche vite même sur 7 000+ chaînes.
            val tCache = System.currentTimeMillis()
            val cachedChannels = withContext(Dispatchers.IO) { repo.homeChannels() }
            TimingLog.log(
                "accueil: chaînes accueil=${cachedChannels.size} en ${System.currentTimeMillis() - tCache} ms · " +
                    repo.channelsDiagnostics()
            )
            if (cachedChannels.isEmpty()) {
                val res = withContext(Dispatchers.IO) {
                    runCatching {
                        repo.refresh(includeEpg = false) { msg ->
                            _state.update { it.copy(statusMessage = msg) }
                        }
                    }
                }
                res.exceptionOrNull()?.let { err ->
                    syncError = err.message ?: "Impossible de joindre le portail IPTV."
                } ?: res.getOrNull()?.exceptionOrNull()?.let { err ->
                    syncError = err.message ?: "Impossible de joindre le portail IPTV."
                }
                if (syncError.isNotBlank()) {
                    TimingLog.log("accueil: erreur sync · $syncError")
                }
            }
            val tDirect = System.currentTimeMillis()

            // 1. Direct : chaînes et reprises, sans lire le catalogue.
            val liveInput = withContext(Dispatchers.IO) {
                HomeInputs(
                    channels = repo.homeChannels(),
                    recent = repo.store.vodRecent,
                    recentChannels = repo.recentChannels(),
                    plots = HashMap(repo.store.vodPlots),
                    imageBase = repo.imageBase().orEmpty()
                )
            }
            val liveRails = withContext(Dispatchers.Default) {
                runCatching { HomeRailBuilder.liveRails(liveInput) }.getOrElse { err ->
                    TimingLog.log("accueil: erreur rangées direct · ${err.message}")
                    emptyList()
                }
            }
            liveCache = liveRails
            _state.value = HomeUiState(
                loading = true,
                extendedReady = false,
                hasSource = true,
                statusMessage = "Chargement du catalogue films & séries…",
                errorMessage = if (liveRails.isEmpty()) syncError else "",
                hidden = hidden,
                rails = liveRails
            )
            TimingLog.log(
                "accueil: direct en ${System.currentTimeMillis() - tDirect} ms · " +
                    "${liveInput.channels.size} chaînes · ${liveRails.size} rangées"
            )

            // Chargement échelonné : les rangées VOD n'arrivent qu'après un
            // court délai, pour que le direct s'affiche tout de suite.
            delay(200)

            // 2. Catalogue : mémoire quand il est déjà chargé, sinon aperçu rapide.
            val tCatalog = System.currentTimeMillis()
            val catalog = withContext(Dispatchers.IO) {
                runCatching { readCatalog() }.getOrElse { err ->
                    if (syncError.isBlank()) {
                        syncError = err.message ?: "Erreur lors du chargement du catalogue."
                    }
                    Catalog(emptyList(), emptyList(), fromMemory = false)
                }
            }
            TimingLog.log(
                "accueil: catalogue en ${System.currentTimeMillis() - tCatalog} ms · " +
                    "${catalog.movies.size} films · ${catalog.series.size} séries · " +
                    if (catalog.fromMemory) "depuis la mémoire" else "aperçu / disque"
            )

            val tIndex = System.currentTimeMillis()
            val prepared = withContext(Dispatchers.Default) { buildPrepared(liveInput, catalog) }
            preparedCache = prepared
            _preparedFlow.value = prepared
            // On ne lance un appel de catégorie que si l'utilisateur a choisi
            // un genre précis ou si un cache existe déjà : sur Stalker (78k films),
            // ne jamais télécharger tout le catalogue au démarrage.
            if (selectedRandomMovieGenre.value.key != "all") {
                loadRandomMovieCategory(selectedRandomMovieGenre.value)
            }
            if (selectedRandomSeriesGenre.value.key != "all") {
                loadRandomSeriesCategory(selectedRandomSeriesGenre.value)
            }
            TimingLog.log(
                "accueil: index en ${System.currentTimeMillis() - tIndex} ms · " +
                    "${prepared.films.size} films · ${prepared.series.size} séries"
            )

            val tCore = System.currentTimeMillis()
            randomTick = System.currentTimeMillis() / ROTATION_SLOT_MS
            lastRotationSlot = randomTick
            val seed = currentSeed()
            val core = withContext(Dispatchers.Default) {
                HomeRailBuilder.core(prepared, seed)
            }
            val ordered = orderRails(liveRails + core.rails)
            _state.value = HomeUiState(
                loading = false,
                extendedReady = prepared.films.isNotEmpty() || prepared.series.isNotEmpty(),
                hasSource = true,
                statusMessage = "",
                errorMessage = if (ordered.isEmpty()) syncError else "",
                featured = core.featured,
                rails = ordered,
                hidden = hidden
            )
            TimingLog.log(
                "accueil: rangées en ${System.currentTimeMillis() - tCore} ms · ${core.rails.size} rangées"
            )
            refreshRotatingMovies()
            refreshRotatingSeries()
            TimingLog.log(
                "accueil: sport · " +
                    (liveRails.firstOrNull { it.id == "sport" }?.cards?.joinToString(" | ") { it.title }
                        ?: "aucune chaîne")
            )
            TimingLog.log(
                "accueil: direct chaînes · " +
                    (liveRails.firstOrNull { it.id == "live" }?.cards
                        ?.joinToString(" | ") { "${it.title} [${it.subtitle}]" } ?: "aucune")
            )

            // 2b. Classement de popularité (TMDB) et description du bandeau :
            //     publiés dès qu'ils arrivent, sans bloquer l'écran.
            if (prepared.films.isNotEmpty() || prepared.series.isNotEmpty()) {
                launch { updatePopularity(prepared, hidden) }
                launch { loadFeaturedPlot(liveInput, prepared) }
            }

            // 3. Genres : derniers, sur le même index (aucune lecture disque).
            val tGenres = System.currentTimeMillis()
            val genres = withContext(Dispatchers.Default) {
                HomeRailBuilder.genres(prepared, currentSeed())
            }
            if (genres.isNotEmpty()) {
                _state.value = _state.value.copy(
                    rails = orderRails((_state.value.rails + genres).distinctBy { it.id })
                )
            }
            TimingLog.log(
                "accueil: genres en ${System.currentTimeMillis() - tGenres} ms · ${genres.size} rangées"
            )
            TimingLog.log("accueil: total en ${System.currentTimeMillis() - tAll} ms")

            // Si le catalogue en cache est déjà vide, on complète par catégorie
            // (borné). Si des films/séries sont déjà en cache sur disque, on évite
            // de saturer le portail Stalker pendant que l'utilisateur lance un flux.
            if (prepared.films.isEmpty() || prepared.series.isEmpty()) {
                launch { fillFromPortal(prepared, liveInput, hidden) }
            }
        }
    }

    /** Remplit l'accueil depuis le portail quand le cache ne suffit pas. */
    private suspend fun fillFromPortal(
        prepared: HomeRailBuilder.Prepared,
        liveInput: HomeInputs,
        hidden: Set<String>
    ) {
        if (PlayerActivity.playbackActive) {
            TimingLog.log("accueil: remplissage portail différé (lecture en cours)")
            return
        }
        // Chargement ciblé : une catégorie du portail par genre, pour remplir
        // les rangées de genre sans télécharger tout le portail (borné pour Mi Box S).
        val movies = withContext(Dispatchers.IO) {
            val collected = LinkedHashMap<String, VodItem>()
            runCatching {
                val categories = repo.vodCategories(VodItem.KIND_MOVIE)
                val used = mutableSetOf<String>()
                for (genre in HomeRailBuilder.GENRES) {
                    val match = categories.firstOrNull { cat ->
                        !used.contains(cat.id) &&
                            genre.words.any { word ->
                                HomeRailBuilder.fold(cat.name)
                                    .contains(HomeRailBuilder.fold(word))
                            }
                    } ?: continue
                    used.add(match.id)
                    val items = runCatching {
                        repo.loadVodCategory(VodItem.KIND_MOVIE, match.id, match.name)
                    }.getOrDefault(emptyList())
                    items.take(40).forEach { collected[it.id] = it }
                    if (collected.size >= 240) break
                }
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
        if (movies.isEmpty() && series.isEmpty()) return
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
        // Les pools aléatoires sont vidés pour se recalculer sur le nouveau
        // catalogue (catégories existantes dans l'application).
        _randomMoviePool.value = emptyList()
        _randomSeriesPool.value = emptyList()
        _preparedFlow.value = newPrepared
        // On recharge le pool seulement si un genre précis est sélectionné,
        // afin d'éviter un téléchargement complet de 78k films au démarrage.
        if (selectedRandomMovieGenre.value.key != "all") {
            loadRandomMovieCategory(selectedRandomMovieGenre.value)
        }
        if (selectedRandomSeriesGenre.value.key != "all") {
            loadRandomSeriesCategory(selectedRandomSeriesGenre.value)
        }
        refreshRotatingMovies()
        refreshRotatingSeries()
        val seed = currentSeed()
        // On n'utilise le cache que s'il est assez fourni : un cache transitoire
        // (un seul film) ne doit pas écraser le rail lors du rechargement.
        val cachedTopFilms = if (topFilmsCache.size >= 5) topFilmsCache else emptyList()
        val cachedTopSeries = if (topSeriesCache.size >= 5) topSeriesCache else emptyList()
        val core = withContext(Dispatchers.Default) {
            HomeRailBuilder.core(newPrepared, seed, cachedTopFilms, cachedTopSeries)
        }
        val genres = withContext(Dispatchers.Default) {
            HomeRailBuilder.genres(newPrepared, seed)
        }
        _state.value = _state.value.copy(
            loading = false,
            extendedReady = newPrepared.films.isNotEmpty() || newPrepared.series.isNotEmpty(),
            featured = core.featured ?: _state.value.featured,
            rails = orderRails(liveCache + core.rails + genres).distinctBy { it.id }
        )
        // Rejouer le classement TMDB sur le catalogue fraîchement chargé.
        viewModelScope.launch { updatePopularity(newPrepared, hidden) }
    }

    /**
     * Classement « du moment » : les titres les plus populaires de TMDB (films
     * et séries), complétés par le classement IMDb, rapprochés du catalogue de
     * l'abonnement. On garde l'ordre du site, donc les films récents passent
     * avant les anciens. Sans réseau, le classement local récent reste affiché.
     */
    private suspend fun updatePopularity(prepared: Prepared, hidden: Set<String>) {
        if (PlayerActivity.playbackActive) {
            TimingLog.log("accueil: classement du moment différé (lecture en cours)")
            return
        }
        val t0 = System.currentTimeMillis()
        val currentYear = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)
        // 1. Sources « du moment » via le worker (clé TMDB côté serveur) :
        //    tendances de la semaine, puis sorties récentes populaires.
        val trendingMovies = withContext(Dispatchers.IO) {
            runCatching { repo.tmdbTrending(VodItem.KIND_MOVIE) }.getOrDefault(emptyList())
        }
        val discoverMovies = withContext(Dispatchers.IO) {
            runCatching { repo.tmdbDiscover(VodItem.KIND_MOVIE) }.getOrDefault(emptyList())
        }
        val trendingSeries = withContext(Dispatchers.IO) {
            runCatching { repo.tmdbTrending(VodItem.KIND_SERIES) }.getOrDefault(emptyList())
        }
        val discoverSeries = withContext(Dispatchers.IO) {
            runCatching { repo.tmdbDiscover(VodItem.KIND_SERIES) }.getOrDefault(emptyList())
        }
        fun merge(vararg lists: List<Charts.ChartEntry>): List<Charts.ChartEntry> {
            val seen = HashSet<String>()
            val out = ArrayList<Charts.ChartEntry>()
            for (list in lists) for (entry in list) {
                val key = com.novatv.player.util.normalizeName(entry.title)
                    .ifBlank { com.novatv.player.util.normalizeName(entry.originalTitle) }
                if (key.isNotBlank() && seen.add(key)) out.add(entry)
            }
            return out
        }
        var movieEntries = merge(trendingMovies, discoverMovies)
        var seriesEntries = merge(trendingSeries, discoverSeries)
        // 2. Si TMDB ne répond pas : classement IMDb, puis AlloCiné.
        if (movieEntries.isEmpty()) {
            val imdb = withContext(Dispatchers.IO) {
                runCatching { repo.imdbMoviemeterCached(VodItem.KIND_MOVIE) }.getOrDefault(emptyList())
            }.map { Charts.ChartEntry(it) }
            val allocine = if (imdb.isEmpty()) withContext(Dispatchers.IO) {
                runCatching { repo.topChart(VodItem.KIND_MOVIE) }.getOrDefault(emptyList())
            }.map { Charts.ChartEntry(it) } else emptyList()
            movieEntries = merge(imdb, allocine)
        }
        if (seriesEntries.isEmpty()) {
            val imdb = withContext(Dispatchers.IO) {
                runCatching { repo.imdbMoviemeterCached(VodItem.KIND_SERIES) }.getOrDefault(emptyList())
            }.map { Charts.ChartEntry(it) }
            seriesEntries = merge(imdb)
        }
        val allFilms = prepared.allFilms.ifEmpty { prepared.films }
        val frenchFilms = allFilms.filter { FrenchFilter.isFrench(it) }.ifEmpty { allFilms }
        val (films, series) = withContext(Dispatchers.Default) {
            HomeRailBuilder.topMoment(
                frenchFilms, movieEntries, HomeRailBuilder.RAIL_CARDS, currentYear,
                currentYearOnly = true
            ) to
                HomeRailBuilder.topMoment(prepared.series, seriesEntries, HomeRailBuilder.RAIL_CARDS, currentYear)
        }
        TimingLog.log(
            "accueil: top du moment en ${System.currentTimeMillis() - t0} ms · " +
                "films=${films.size}/${movieEntries.size} entrées · " +
                "séries=${series.size}/${seriesEntries.size} entrées · " +
                films.take(3).joinToString(" | ") { it.name }
        )
        if (films.isEmpty() && series.isEmpty()) return
        if (films.size >= topFilmsCache.size) topFilmsCache = films
        if (series.size >= topSeriesCache.size) topSeriesCache = series
        val cards = prepared.cards
        var rails = _state.value.rails
        if (films.isNotEmpty()) rails = publishTopRail(
            rails, "top_movies", "🔥 Top films du moment", films, cards,
            "Sorties de l'année $currentYear · classement de popularité"
        )
        if (series.isNotEmpty()) rails = publishTopRail(
            rails, "top_series", "🔥 Top séries du moment", series, cards,
            "Classement de popularité du moment"
        )
        _state.value = _state.value.copy(rails = rails, hidden = hidden)
    }

    /** Remplace la rangée « top » ou l'ajoute si elle n'existait pas encore. */
    private fun publishTopRail(
        rails: List<HomeRail>,
        id: String,
        title: String,
        items: List<VodItem>,
        cards: HomeRailBuilder.HomeCards,
        subtitle: String = "Classement de popularité du moment"
    ): List<HomeRail> {
        val ranked = cards.cards(items).mapIndexed { index, card -> card.copy(rank = index + 1) }
        val existing = rails.firstOrNull { it.id == id }
        if (existing != null) {
            return rails.map { rail ->
                if (rail.id == id) rail.copy(title = title, subtitle = subtitle, cards = ranked) else rail
            }
        }
        val added = HomeRail(id = id, title = title, subtitle = subtitle, cards = ranked)
        return orderRails(rails + added)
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
            "live", "recent_channels", "primetime", "recent_movies", "recent_series", "sport", "resume",
            "top_movies", "random_movies"
        ) + HomeRailBuilder.GENRES.map { it.id } + listOf("top_series", "random_series")
        val index = order.withIndex().associate { it.value to it.index }
        return rails.sortedBy { index[it.id] ?: Int.MAX_VALUE }
    }

    /** Met à jour le rail « Chaînes récentes » sans relire le catalogue (retour d'une lecture). */
    fun refreshRecentChannels() {
        viewModelScope.launch {
            val channels = withContext(Dispatchers.IO) { repo.recentChannels() }
            val base = withContext(Dispatchers.IO) { repo.imageBase().orEmpty() }
            val cards = withContext(Dispatchers.Default) {
                channels.map { ch ->
                    RailCard(
                        title = ch.name,
                        subtitle = ch.group,
                        imageUrl = ImageUrls.absolute(ch.logo, base).takeIf { u -> u.isNotBlank() },
                        badge = "DIRECT",
                        channel = ch
                    )
                }
            }
            applyRecentChannels(cards)
        }
    }

    private fun applyRecentChannels(cards: List<RailCard>) {
        _state.update { s ->
            val exists = s.rails.any { it.id == "recent_channels" }
            val rails = when {
                exists -> s.rails.map {
                    if (it.id == "recent_channels") it.copy(cards = cards) else it
                }
                cards.isNotEmpty() -> orderRails(
                    s.rails + HomeRail(
                        id = "recent_channels",
                        title = "🕒 Chaînes récentes",
                        subtitle = "Vos dernières chaînes regardées · ✕ pour en retirer une",
                        cards = cards
                    )
                )
                else -> s.rails
            }
            s.copy(rails = rails)
        }
    }

    /** Retire une chaîne du rail « Chaînes récentes » et de l'historique. */
    fun removeRecentChannel(id: String) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                repo.store.recents = repo.store.recents.filterNot { it == id }
            }
            _state.update { s ->
                s.copy(rails = s.rails.map { rail ->
                    if (rail.id == "recent_channels") {
                        rail.copy(cards = rail.cards.filterNot { it.channel?.id == id })
                    } else rail
                })
            }
        }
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

    /** Préfère les titres français quand il y en a, sinon garde tout. */
    private fun frenchPrefer(items: List<VodItem>): List<VodItem> {
        val fr = items.filter { FrenchFilter.isFrench(it) }
        return if (fr.isNotEmpty()) fr else items
    }

    /** Filtre par le mot-clé du genre ; repli sur tout si rien ne correspond. */
    private fun keywordFilter(items: List<VodItem>, genre: GenreSection): List<VodItem> {
        if (genre.searchKeyword.isBlank()) return items
        val m = items.filter { matchesKeyword(it, genre.searchKeyword, genre.altKeyword) }
        return if (m.isNotEmpty()) m else items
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

    /**
     * Tirage de [limit] films réparti sur toutes les catégories de [items] :
     * chaque catégorie est mélangée, puis on tire un film par catégorie à tour
     * de rôle (et on recommence) pour que toutes les catégories soient
     * représentées, même celles qui n'ont que quelques films. L'ordre final
     * est mélangé à son tour, et l'ordre des catégories aussi : aucune n'est
     * toujours servie en premier.
     */
    private fun mixByCategory(
        items: List<VodItem>,
        seed: Long,
        limit: Int = 20
    ): List<VodItem> {
        if (items.isEmpty() || limit <= 0) return emptyList()
        val deduped = dedupByTitle(items)
        if (deduped.size <= limit) return deduped.shuffled(kotlin.random.Random(seed))
        val random = kotlin.random.Random(seed)
        val groups = LinkedHashMap<String, MutableList<VodItem>>()
        for (item in deduped) {
            val key = HomeRailBuilder.fold(item.category.orEmpty()).trim()
            groups.getOrPut(key) { ArrayList() }.add(item)
        }
        val buckets = groups.values.toMutableList()
        buckets.forEach { it.shuffle(random) }
        buckets.shuffle(random)
        val picked = ArrayList<VodItem>(limit)
        var round = 0
        while (picked.size < limit) {
            var added = false
            for (bucket in buckets) {
                if (picked.size >= limit) break
                if (round < bucket.size) {
                    picked.add(bucket[round])
                    added = true
                }
            }
            if (!added) break
            round++
        }
        picked.shuffle(random)
        return picked
    }

    fun selectRandomMovieGenre(genre: GenreSection) {
        TimingLog.log("accueil: onglet films · ${genre.key} (${genre.displayName})")
        _randomMoviePool.value = emptyList()
        selectedRandomMovieGenre.value = genre
        refreshRotatingMovies()
        loadRandomMovieCategory(genre)
    }

    private fun loadRandomMovieCategory(genre: GenreSection) {
        viewModelScope.launch {
            val pool = fetchRandomCategory(VodItem.KIND_MOVIE, genre)
            if (selectedRandomMovieGenre.value.key == genre.key) {
                _randomMoviePool.value = pool
                refreshRotatingMovies()
            }
        }
    }

    private suspend fun fetchRandomCategory(kind: String, genre: GenreSection): List<VodItem> {
        // 1. Si une catégorie Stalker correspond au genre, on charge au plus 2
        //    catégories (évite de saturer un portail de 78k+ films sur Mi Box S).
        val categories = if (genre.searchKeyword.isBlank()) emptyList()
        else withContext(Dispatchers.IO) {
            runCatching { repo.vodCategories(kind) }.getOrDefault(emptyList())
        }
        val matches = categories.filter { cat ->
            val n = HomeRailBuilder.fold(cat.name)
            n.contains(HomeRailBuilder.fold(genre.searchKeyword)) ||
                (genre.altKeyword.isNotBlank() &&
                    n.contains(HomeRailBuilder.fold(genre.altKeyword)))
        }.take(2)
        if (matches.isNotEmpty()) {
            val combined = LinkedHashMap<String, VodItem>()
            for (cat in matches) {
                val items = withContext(Dispatchers.IO) {
                    runCatching { repo.loadVodCategory(kind, cat.id, cat.name) }
                        .getOrDefault(emptyList())
                }
                items.take(80).forEach { item -> combined[item.id] = item }
            }
            if (combined.isNotEmpty()) {
                return frenchPrefer(combined.values.toList())
            }
        }
        // 2. Repli sûr : cache local d'abord, sinon aperçu rapide (80 titres).
        //    On ne lance JAMAIS loadVod() complet depuis l'accueil (78k films Stalker).
        val cached = withContext(Dispatchers.IO) { repo.cachedVod(kind) }
        val pool = if (cached.isNotEmpty()) cached
        else withContext(Dispatchers.IO) {
            runCatching { repo.vodPreview(kind, 80) }.getOrDefault(emptyList())
        }
        return frenchPrefer(keywordFilter(pool, genre))
    }

    fun triggerRandomMoviesRefresh() {
        refreshRotatingMovies()
    }

    fun selectRandomSeriesGenre(genre: GenreSection) {
        TimingLog.log("accueil: onglet séries · ${genre.key} (${genre.displayName})")
        _randomSeriesPool.value = emptyList()
        selectedRandomSeriesGenre.value = genre
        refreshRotatingSeries()
        loadRandomSeriesCategory(genre)
    }

    private fun loadRandomSeriesCategory(genre: GenreSection) {
        viewModelScope.launch {
            val pool = fetchRandomCategory(VodItem.KIND_SERIES, genre)
            if (selectedRandomSeriesGenre.value.key == genre.key) {
                _randomSeriesPool.value = pool
                refreshRotatingSeries()
            }
        }
    }

    fun triggerRandomSeriesRefresh() {
        refreshRotatingSeries()
    }

    /**
     * « Mélanger » : nouveau tirage immédiat des rangées aléatoires et des
     * rangées de genre. Les candidats de genre sont déjà préparés : le tirage
     * se fait tout de suite sur le fil de l'écran, dans la même image que le
     * clic. Les autres rangées (direct, top, nouveautés) ne sont pas touchées.
     */
    fun mix() {
        val prepared = preparedCache ?: return
        val t0 = System.currentTimeMillis()
        randomTrigger = System.nanoTime()
        refreshRotatingMovies()
        refreshRotatingSeries()
        val seed = currentSeed()
        val current = _state.value
        val previousGenres = current.rails
            .filter { it.id.startsWith("genre_") }
            .associate { rail ->
                rail.id to rail.cards.take(2).map { card -> card.vodItem?.id ?: card.title }
            }
        var genres = HomeRailBuilder.genres(prepared, seed)
        var attempt = 0
        while (attempt < 12 && genres.any { rail ->
                val old = previousGenres[rail.id]
                old != null && old == rail.cards.take(2).map { card ->
                    card.vodItem?.id ?: card.title
                }
            }
        ) {
            attempt++
            genres = HomeRailBuilder.genres(prepared, seed + attempt * 0x5DEECE66DL)
        }
        val others = current.rails.filter { !it.id.startsWith("genre_") }
        _state.value = current.copy(rails = orderRails(others + genres))
        TimingLog.log(
            "accueil: rangées de genre mélangées · essai=$attempt · genres=${genres.size} · " +
                "${System.currentTimeMillis() - t0} ms · " +
                genres.joinToString(" · ") { rail ->
                    rail.id + "=" + rail.cards.take(2).joinToString(" | ") { card -> card.title }
                }
        )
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
        var fromMemory = moviesInMemory && seriesInMemory
        if (movies.isEmpty()) {
            movies = runCatching { repo.vodPreview(VodItem.KIND_MOVIE, 40) }.getOrDefault(emptyList())
            fromMemory = false
        }
        if (series.isEmpty()) {
            series = runCatching { repo.vodPreview(VodItem.KIND_SERIES, 40) }.getOrDefault(emptyList())
            fromMemory = false
        }
        return Catalog(movies, series, fromMemory = fromMemory)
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
            ),
            allFilms = catalog.movies
        )
    }
}
