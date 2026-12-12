package com.novatv.player.data

import android.content.Context
import com.novatv.player.model.VodItem
import com.novatv.player.util.normalizeName
import okhttp3.OkHttpClient
import java.util.Calendar
import java.util.Locale

data class DailySelection(
    val tmdbId: Int,
    val title: String,
    val originalTitle: String,
    val originalLanguage: String,
    val overview: String,
    val source: String,
    val poster: String,
    val backdrop: String,
    val year: Int,
    val rating: Double,
    val voteCount: Int,
    val popularity: Double,
    val iptvItem: VodItem
)

object DailyFrenchMovie {

    private const val PREFS = "daily_french_movie"
    private const val KEY_DATE = "date"
    private const val KEY_TMDB = "tmdb_id"
    private const val KEY_IPTV = "iptv_id"
    private const val KEY_TITLE = "title"
    private const val KEY_PLOT = "plot"
    private const val KEY_SOURCE = "source"
    private const val KEY_POSTER = "poster"
    private const val KEY_BACKDROP = "backdrop"
    private const val KEY_YEAR = "year"
    private const val KEY_RATING = "rating"
    private const val KEY_HISTORY = "history"
    const val ALGO_VERSION = 1

    fun today(): String {
        val c = Calendar.getInstance()
        return String.format(
            Locale.US, "%04d-%02d-%02d",
            c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH)
        )
    }

    fun storedDate(context: Context): String =
        prefs(context).getString(KEY_DATE, "").orEmpty()

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun formatDate(c: Calendar): String =
        String.format(
            Locale.US, "%04d-%02d-%02d",
            c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH)
        )

    suspend fun ensureDaily(
        context: Context,
        repo: Repo,
        client: OkHttpClient,
        pool: List<VodItem>,
        fallbackPool: List<VodItem> = emptyList()
    ): DailySelection? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val p = prefs(context)
        val now = today()
        // Reprise du jour : aucune nouvelle sélection si la date est la même.
        if (p.getString(KEY_DATE, "").orEmpty() == now) {
            val iptvId = p.getString(KEY_IPTV, "").orEmpty()
            val item = pool.firstOrNull { it.id == iptvId }
                ?: fallbackPool.firstOrNull { it.id == iptvId }
            if (item != null) {
                return@withContext DailySelection(
                    tmdbId = p.getInt(KEY_TMDB, 0),
                    title = p.getString(KEY_TITLE, "").orEmpty(),
                    originalTitle = "",
                    originalLanguage = "",
                    overview = p.getString(KEY_PLOT, "").orEmpty(),
                    source = p.getString(KEY_SOURCE, "").orEmpty().ifBlank { "TMDB" },
                    poster = p.getString(KEY_POSTER, "").orEmpty(),
                    backdrop = p.getString(KEY_BACKDROP, "").orEmpty(),
                    year = p.getInt(KEY_YEAR, 0),
                    rating = p.getFloat(KEY_RATING, 0f).toDouble(),
                    voteCount = 0,
                    popularity = 0.0,
                    iptvItem = item
                )
            }
        }
        val sel = select(context, repo, client, pool) ?: return@withContext null
        // Persistance.
        p.edit()
            .putString(KEY_DATE, now)
            .putInt(KEY_TMDB, sel.tmdbId)
            .putString(KEY_IPTV, sel.iptvItem.id)
            .putString(KEY_TITLE, sel.title)
            .putString(KEY_PLOT, sel.overview)
            .putString(KEY_SOURCE, sel.source)
            .putString(KEY_POSTER, sel.poster)
            .putString(KEY_BACKDROP, sel.backdrop)
            .putInt(KEY_YEAR, sel.year)
            .putFloat(KEY_RATING, sel.rating.toFloat())
            .apply()
        appendHistory(context, sel.tmdbId)
        sel
    }

    private suspend fun select(
        context: Context,
        repo: Repo,
        client: OkHttpClient,
        pool: List<VodItem>
    ): DailySelection? {
        val discover = Synopsis.fetchDiscover(client, "movie", 5)
        if (discover.isEmpty()) return null
        val currentYear = Calendar.getInstance().get(Calendar.YEAR)
        // Deux années seulement : l'année en cours et la précédente.
        val cutoffYear = currentYear - 1

        val moviePool = pool.filter { it.kind == VodItem.KIND_MOVIE }
        if (moviePool.isEmpty()) return null

        data class Scored(
            val tmdb: Synopsis.DiscoverMovie,
            val iptv: VodItem,
            val score: Double
        )
        val matched = mutableListOf<Scored>()
        for (d in discover) {
            if (d.voteAverage < 6.0) continue
            if (d.voteCount < 100) continue
            if (d.year < cutoffYear || d.year > currentYear + 1) continue
            if (d.poster.isBlank()) continue
            if (d.overview.isBlank()) continue
            val iptv = match(d, moviePool) ?: continue
            val frenchOriginal = d.originalLanguage == "fr"
            // Validation audio par métadonnées IPTV. Quand le portail ne
            // renseigne aucune étiquette VF ni langue, on retombe sur la règle
            // du projet : un titre en lettres latines est un film français
            // (voir MainActivity.isFrench). Cela évite un bandeau vide sur les
            // portails francophones qui ne marquent pas leurs titres.
            val vf = frenchOriginal || hasFrenchAudioIndicator(iptv) || isFrenchIptv(iptv)
            if (!vf) continue
            matched.add(Scored(d, iptv, 0.0))
        }
        if (matched.isEmpty()) return null

        val maxPop = matched.maxOf { it.tmdb.popularity }.coerceAtLeast(1.0)
        val maxVotes = matched.maxOf { it.tmdb.voteCount }.coerceAtLeast(1)
        val scored = matched.map { s ->
            val popN = (s.tmdb.popularity / maxPop).coerceIn(0.0, 1.0)
            val ratingN = ((s.tmdb.voteAverage - 6.0) / 4.0).coerceIn(0.0, 1.0)
            val months = monthsSince(s.tmdb.releaseDate)
            val recency = (1.0 - (months.toDouble() / 24.0)).coerceIn(0.0, 1.0)
            val voteConf = (s.tmdb.voteCount.toDouble() / maxVotes.toDouble()).coerceIn(0.0, 1.0)
            val score = 0.35 * popN + 0.30 * ratingN + 0.20 * recency + 0.15 * voteConf
            s.copy(score = score)
        }

        val historyIds = readHistory(context)
        val eligible = scored.filter { it.tmdb.tmdbId !in historyIds }
        val finalList = if (eligible.isNotEmpty()) eligible else scored

        val seedStr = "${today()}|${repo.store.activePlaylistId}|$ALGO_VERSION"
        val rnd = java.util.Random(seedStr.hashCode().toLong())

        val total = finalList.sumOf { it.score }.coerceAtLeast(0.01)
        var r = rnd.nextDouble() * total
        var picked = finalList.last()
        var acc = 0.0
        for (s in finalList) {
            acc += s.score
            if (r <= acc) {
                picked = s
                break
            }
        }

        val d = picked.tmdb
        val source = if (d.french && d.overview.isNotBlank()) "TMDB en français"
        else "TMDB en anglais"
        return DailySelection(
            tmdbId = d.tmdbId,
            title = d.title,
            originalTitle = d.originalTitle,
            originalLanguage = d.originalLanguage,
            overview = d.overview,
            source = source,
            poster = d.poster,
            backdrop = d.backdrop,
            year = d.year,
            rating = d.voteAverage,
            voteCount = d.voteCount,
            popularity = d.popularity,
            iptvItem = picked.iptv
        )
    }

    private fun match(d: Synopsis.DiscoverMovie, pool: List<VodItem>): VodItem? {
        // Correspondance exacte, année identique si elle est connue. On préfère
        // un titre français parmi les correspondances exactes.
        val exactCandidates = mutableListOf<VodItem>()
        for (key in Charts.keys(d.title) + Charts.keys(d.originalTitle)) {
            val hits = pool.filter { Charts.keys(it.name.orEmpty()).contains(key) }
            for (hit in hits) {
                if (d.year > 0 && hit.year.orEmpty().isNotBlank() &&
                    hit.year != d.year.toString()
                ) continue
                exactCandidates.add(hit)
            }
        }
        val exactFrench = exactCandidates.firstOrNull { isFrenchIptv(it) || hasFrenchAudioIndicator(it) }
        if (exactFrench != null) return exactFrench
        if (exactCandidates.isNotEmpty()) return exactCandidates.first()
        // Repli approximatif.
        val tKey = Charts.matchKey(d.title).ifBlank { normalizeName(d.title) }
        if (tKey.length < 4) return null
        var best: VodItem? = null
        var bestDist = Int.MAX_VALUE
        for (item in pool) {
            val iKey = Charts.matchKey(item.name.orEmpty()).ifBlank { normalizeName(item.name.orEmpty()) }
            if (iKey.length < 4 || tKey.firstOrNull() != iKey.firstOrNull()) continue
            // Année différente : pas de correspondance.
            if (d.year > 0 && item.year.orEmpty().isNotBlank() &&
                item.year != d.year.toString()
            ) continue
            val dist = levenshtein(tKey, iKey)
            val threshold = when {
                tKey.length >= 15 -> 3
                tKey.length >= 10 -> 2
                else -> 1
            }
            val itemFrench = isFrenchIptv(item) || hasFrenchAudioIndicator(item)
            val bestFrench = best?.let { isFrenchIptv(it) || hasFrenchAudioIndicator(it) } ?: false
            if (dist <= threshold && (dist < bestDist || (dist == bestDist && itemFrench && !bestFrench))) {
                bestDist = dist
                best = item
            }
        }
        val chosenBest = best
        if (chosenBest != null && d.year > 0 && chosenBest.year.orEmpty().isNotBlank() &&
            chosenBest.year != d.year.toString()
        ) {
            var alt: VodItem? = null
            var altDist = Int.MAX_VALUE
            for (item in pool) {
                if (item.id == chosenBest.id) continue
                val iKey = Charts.matchKey(item.name.orEmpty()).ifBlank { normalizeName(item.name.orEmpty()) }
                if (iKey.length < 4 || tKey.firstOrNull() != iKey.firstOrNull()) continue
                val dist = levenshtein(tKey, iKey)
                val threshold = when {
                    tKey.length >= 15 -> 3
                    tKey.length >= 10 -> 2
                    else -> 1
                }
                val itemFrench = isFrenchIptv(item) || hasFrenchAudioIndicator(item)
                if (dist <= threshold && dist <= altDist && item.year.orEmpty() == d.year.toString() &&
                    (dist < altDist || itemFrench)
                ) {
                    altDist = dist
                    alt = item
                }
            }
            if (alt != null) best = alt
        }
        return best
    }

    private val FRENCH_LANGS = setOf("fr", "vf", "vff", "vostfr", "french", "français", "francais")
    private val NON_LATIN = Regex(
        "[\\u0590-\\u05FF\\u0600-\\u06FF\\u0750-\\u077F\\u0400-\\u04FF" +
            "\\u0900-\\u097F\\u0E00-\\u0E7F\\u3040-\\u30FF\\u4E00-\\u9FFF\\uAC00-\\uD7AF]"
    )
    private val ORIGIN_TAG = Regex("(?i)[\\[(|]([a-z]{2})[\\])|]")
    private val FRENCH_ORIGIN_CODES = setOf("fr", "be", "ch", "ca", "lu", "mc")

    /**
     * Un titre du portail est considéré français selon la règle du projet :
     * marque ou langue française, ou titre en lettres latines. Sert de repli
     * quand le portail ne renseigne aucune étiquette audio.
     */
    private fun isFrenchIptv(item: VodItem): Boolean {
        val lang = item.language.orEmpty().trim().lowercase()
        if (lang in FRENCH_LANGS || lang.startsWith("fr")) return true
        if (lang.isNotBlank()) return false
        // Code d'origine étranger : titre exclu, même en lettres latines.
        val origin = ORIGIN_TAG.find(item.name.orEmpty())?.groupValues?.getOrNull(1)?.lowercase()
            ?: ORIGIN_TAG.find(item.category.orEmpty())?.groupValues?.getOrNull(1)?.lowercase()
        if (origin != null && origin !in FRENCH_ORIGIN_CODES) return false
        return !NON_LATIN.containsMatchIn(item.name.orEmpty())
    }

    private fun hasFrenchAudioIndicator(item: VodItem): Boolean {
        val text = "${item.name.orEmpty()} ${item.category.orEmpty()} ${item.language.orEmpty()}".lowercase()
        return text.contains(
            Regex("(?i)(\\bvf\\b|vff|vfq|vostfr|french|français|francais|\\bmulti\\b|\\bfr\\b)")
        )
    }

    private fun monthsSince(date: String): Int {
        if (date.length < 7) return 24
        val y = date.substring(0, 4).toIntOrNull() ?: return 24
        val m = date.substring(5, 7).toIntOrNull() ?: return 24
        val now = Calendar.getInstance()
        return (now.get(Calendar.YEAR) - y) * 12 + (now.get(Calendar.MONTH) + 1 - m)
    }

    private fun readHistory(context: Context): Set<Int> {
        val raw = prefs(context).getString(KEY_HISTORY, "").orEmpty()
        val cal = Calendar.getInstance()
        cal.add(Calendar.DAY_OF_MONTH, -30)
        val cutoff = formatDate(cal)
        val ids = mutableSetOf<Int>()
        for (entry in raw.split(",")) {
            val parts = entry.split(":")
            if (parts.size != 2) continue
            if (parts[0] >= cutoff) parts[1].toIntOrNull()?.let { ids.add(it) }
        }
        return ids
    }

    private fun appendHistory(context: Context, tmdbId: Int) {
        val p = prefs(context)
        val existing = p.getString(KEY_HISTORY, "").orEmpty()
        val entry = "${today()}:$tmdbId"
        val list = existing.split(",")
            .filter { it.isNotBlank() && !it.endsWith(":$tmdbId") } + entry
        val trimmed = list.takeLast(90)
        p.edit().putString(KEY_HISTORY, trimmed.joinToString(",")).apply()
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
}