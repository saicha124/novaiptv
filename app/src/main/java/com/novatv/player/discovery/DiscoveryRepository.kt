package com.novatv.player.discovery

import com.novatv.player.data.Charts
import com.novatv.player.model.VodItem
import com.novatv.player.util.normalizeName
import com.google.gson.reflect.TypeToken

/**
 * Service centralisé de découverte. Sources par priorité : TMDB (principal),
 * puis Trakt, puis TVmaze (séries). Résultats mis en cache ; en cas d'échec
 * réseau on réutilise le cache même expiré (repli hors connexion).
 */
class DiscoveryRepository(
    private val tmdbKey: String,
    private val traktKey: String,
    private val cache: DiscoveryCache,
    private val poolProvider: () -> List<VodItem>
) {

    companion object {
        const val TTL_RANKINGS_MS = 8 * 60 * 60 * 1000L
        private const val KEY_MOVIES = "discovery_movies_v7"
        private const val KEY_SERIES = "discovery_series"
        private val MAP_TYPE = object : TypeToken<Map<String, List<DiscoveryMedia>>>() {}.type
    }

    private val tmdb = TmdbClient(tmdbKey)
    private val trakt = TraktClient(traktKey)
    private val tvmaze = TVmazeClient()

    fun fetchMovies(force: Boolean = false): Map<String, List<DiscoveryMedia>> {
        if (!force) {
            val cached = cache.read<Map<String, List<DiscoveryMedia>>>(KEY_MOVIES, TTL_RANKINGS_MS, MAP_TYPE)
            if (cached != null) return cached
        }
        var data = emptyMap<String, List<DiscoveryMedia>>()
        // TMDB principal
        if (tmdb.hasKey()) {
            val base = tmdb.fetchAll(TmdbClient.MOVIE_ENDPOINTS, VodItem.KIND_MOVIE).toMutableMap()
            val currentYear = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)
            val released = tmdb.fetchReleasedThisYear(VodItem.KIND_MOVIE, currentYear)
            if (released.isNotEmpty()) base["Films sortis cette année"] = released
            val popularNow = tmdb.fetchPopularNow(VodItem.KIND_MOVIE)
            if (popularNow.isNotEmpty()) base["Films les plus populaires actuellement"] = popularNow
            val strong = tmdb.fetchStrongPopularityThisYear(VodItem.KIND_MOVIE, currentYear)
            if (strong.isNotEmpty()) base["Forte popularité cette année"] = strong
            data = base
        }
        // Trakt complémentaire
        if (data.isEmpty() || data.values.all { it.isEmpty() }) {
            val t = trakt.fetchMovies()
            if (t.isNotEmpty() && t.values.any { it.isNotEmpty() }) data = t
        }
        if (data.isNotEmpty() && data.values.any { it.isNotEmpty() }) {
            cache.write(KEY_MOVIES, data)
            return data
        }
        // repli hors connexion
        return cache.readStale<Map<String, List<DiscoveryMedia>>>(KEY_MOVIES, MAP_TYPE).orEmpty()
    }

    fun fetchSeries(force: Boolean = false): Map<String, List<DiscoveryMedia>> {
        if (!force) {
            val cached = cache.read<Map<String, List<DiscoveryMedia>>>(KEY_SERIES, TTL_RANKINGS_MS, MAP_TYPE)
            if (cached != null) return cached
        }
        var data = emptyMap<String, List<DiscoveryMedia>>()
        if (tmdb.hasKey()) data = tmdb.fetchAll(TmdbClient.TV_ENDPOINTS, VodItem.KIND_SERIES)
        if (data.isEmpty() || data.values.all { it.isEmpty() }) {
            val t = trakt.fetchSeries()
            if (t.isNotEmpty() && t.values.any { it.isNotEmpty() }) data = t
        }
        if (data.isEmpty() || data.values.all { it.isEmpty() }) {
            val t = tvmaze.fetchSeries()
            if (t.isNotEmpty() && t.values.any { it.isNotEmpty() }) data = t
        }
        if (data.isNotEmpty() && data.values.any { it.isNotEmpty() }) {
            cache.write(KEY_SERIES, data)
            return data
        }
        return cache.readStale<Map<String, List<DiscoveryMedia>>>(KEY_SERIES, MAP_TYPE).orEmpty()
    }

    fun refresh() {
        cache.clear()
        fetchMovies(true)
        fetchSeries(true)
    }

    private fun match(media: DiscoveryMedia, pool: List<VodItem>): VodItem? {
        val candidates = LinkedHashSet<String>()
        candidates.addAll(Charts.keys(media.title))
        if (media.originalTitle.isNotBlank() && media.originalTitle != media.title) {
            candidates.addAll(Charts.keys(media.originalTitle))
        }
        val byKey = HashMap<String, VodItem>()
        for (item in pool) {
            if (item.kind != media.kind) continue
            for (k in Charts.keys(item.name)) byKey.putIfAbsent(k, item)
        }
        for (k in candidates) {
            val item = byKey[k] ?: continue
            val itemYear = item.year?.filter { it.isDigit() }?.take(4)?.toIntOrNull() ?: 0
            val mediaYear = media.year.toIntOrNull() ?: 0
            if (mediaYear != 0 && itemYear != 0 && kotlin.math.abs(mediaYear - itemYear) > 1) continue
            return item
        }

        val tKey = Charts.matchKey(media.title).ifBlank { normalizeName(media.title) }
        if (tKey.length < 4) return null
        var best: VodItem? = null
        var bestDist = Int.MAX_VALUE
        for (item in pool) {
            if (item.kind != media.kind) continue
            val iKey = Charts.matchKey(item.name).ifBlank { normalizeName(item.name.orEmpty()) }
            if (iKey.length < 4 || tKey.firstOrNull() != iKey.firstOrNull()) continue
            if (kotlin.math.abs(tKey.length - iKey.length) > 4) continue
            val dist = levenshtein(tKey, iKey)
            val threshold = when {
                tKey.length >= 15 -> 3
                tKey.length >= 10 -> 2
                else -> 1
            }
            if (dist > threshold) continue
            // contrainte d'année : si les deux années sont connues, elles
            // doivent être proches (remakes / homonymes rejetés).
            val itemYear = item.year?.filter { it.isDigit() }?.take(4)?.toIntOrNull() ?: 0
            val mediaYear = media.year.toIntOrNull() ?: 0
            if (mediaYear != 0 && itemYear != 0 && kotlin.math.abs(mediaYear - itemYear) > 1) continue
            if (dist < bestDist) {
                bestDist = dist
                best = item
            }
        }
        if (best != null && media.year.isNotBlank()) {
            val bestItem = best
            val bestYear = bestItem.year.orEmpty()
            if (bestYear.isNotBlank() && bestYear != media.year) {
                var alt: VodItem? = null
                var altDist = Int.MAX_VALUE
                for (item in pool) {
                    if (item.kind != media.kind || item.id == bestItem.id) continue
                    val iKey = Charts.matchKey(item.name).ifBlank { normalizeName(item.name.orEmpty()) }
                    if (iKey.length < 4 || tKey.firstOrNull() != iKey.firstOrNull()) continue
                    val dist = levenshtein(tKey, iKey)
                    val threshold = when {
                        tKey.length >= 15 -> 3
                        tKey.length >= 10 -> 2
                        else -> 1
                    }
                    if (dist <= threshold && dist <= altDist && item.year.orEmpty() == media.year) {
                        altDist = dist
                        alt = item
                    }
                }
                if (alt != null) best = alt
            }
        }
        return best
    }

    private fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        val prev = IntArray(b.length + 1) { it }
        val curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = minOf(prev[j] + 1, curr[j - 1] + 1, prev[j - 1] + cost)
            }
            for (j in 0..b.length) prev[j] = curr[j]
        }
        return prev[b.length]
    }

    fun entriesFor(mediaList: List<DiscoveryMedia>, pool: List<VodItem>): List<DiscoveryEntry> =
        mediaList.map { DiscoveryEntry(it, match(it, pool)) }

    fun loadAll(force: Boolean = false): DiscoveryData {
        val pool = poolProvider()
        val moviesRaw = fetchMovies(force)
        val seriesRaw = fetchSeries(force)
        val movies = LinkedHashMap<String, List<DiscoveryEntry>>()
        for ((cat, list) in moviesRaw) movies[cat] = entriesFor(list, pool)
        val series = LinkedHashMap<String, List<DiscoveryEntry>>()
        for ((cat, list) in seriesRaw) series[cat] = entriesFor(list, pool)
        return DiscoveryData(movies, series)
    }

    data class DiscoveryData(
        val movies: Map<String, List<DiscoveryEntry>>,
        val series: Map<String, List<DiscoveryEntry>>
    )
}
