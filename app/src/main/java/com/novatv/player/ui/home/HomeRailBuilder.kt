package com.novatv.player.ui.home

import com.novatv.player.model.Channel
import com.novatv.player.model.VodItem
import com.novatv.player.util.ImageUrls
import java.util.Calendar
import java.util.Locale
import java.util.Random

/** Données lues une seule fois par l'accueil (instantané hors fil principal). */
class HomeInputs(
    val channels: List<Channel> = emptyList(),
    val recent: List<VodItem> = emptyList(),
    val films: List<VodItem> = emptyList(),
    val series: List<VodItem> = emptyList(),
    val plots: Map<String, String> = emptyMap(),
    val imageBase: String = ""
)

class HomeCore(val featured: HomeFeatured?, val rails: List<HomeRail>)

/**
 * Construction des rangées de l'accueil, sans Android.
 *
 * Le calcul qui prenait le plus de temps était la préparation des noms : chaque
 * rangée relisait le catalogue et normalisait le titre de chaque film (quatre
 * expressions régulières par titre). Le catalogue est donc indexé une fois, puis
 * toutes les rangées réutilisent cet index.
 */
object HomeRailBuilder {

    private const val RAIL_CARDS = 20
    private const val GENRE_MIN_CARDS = 2

    val GENRES = listOf(
        "Action", "Comédie", "Thriller", "Animation",
        "Science", "Drame", "Horreur", "Romance"
    )

    /** Catalogue dédupliqué, prêt pour toutes les rangées. */
    class Prepared internal constructor(
        val films: List<VodItem>,
        val series: List<VodItem>,
        val cards: HomeCards
    )

    /** Accès aux vignettes : description et adresse d'affiche calculées à la demande. */
    class HomeCards(private val plots: Map<String, String>, private val base: String) {
        fun subtitle(item: VodItem): String =
            plots[item.id]?.takeIf { it.isNotBlank() }
                ?: item.year?.takeIf { it.isNotBlank() }
                ?: item.category?.takeIf { it.isNotBlank() }
                ?: "Description non disponible"

        fun poster(item: VodItem): String? =
            ImageUrls.absolute(item.poster.orEmpty(), base).takeIf { it.isNotBlank() }

        fun card(item: VodItem): RailCard = RailCard(
            title = item.name,
            subtitle = subtitle(item),
            imageUrl = poster(item),
            vodItem = item
        )

        fun cards(items: List<VodItem>): List<RailCard> = items.map { card(it) }
    }

    /** Indexe et déduplique le catalogue. Un seul passage sur les titres. */
    fun prepare(input: HomeInputs): Prepared {
        val plots = input.plots
        val cards = HomeCards(plots, input.imageBase)
        return Prepared(
            films = dedup(input.films),
            series = dedup(input.series),
            cards = cards
        )
    }

    /** Rangées du direct : disponibles sans lire le catalogue. */
    fun liveRails(input: HomeInputs): List<HomeRail> {
        val out = ArrayList<HomeRail>(3)
        val base = input.imageBase
        val channels = input.channels
        val french = channels.filter { ch ->
            val n = "${ch.group} ${ch.name}".lowercase(Locale.ROOT)
            n.contains("fr:") || n.contains("fr|") || n.contains("france") ||
                n.contains("tnt") || n.contains("[fr]")
        }.filter { ch ->
            val n = "${ch.group} ${ch.name}".lowercase(Locale.ROOT)
            !n.contains("4k") && !n.contains("uhd") && !n.contains("hevc") &&
                !n.contains("afrique")
        }.distinctBy { normalizeChannel(it.name) }.take(25)
        if (french.isNotEmpty()) {
            out.add(
                HomeRail(
                    "📺 En ce moment à la TV",
                    french.map {
                        RailCard(
                            it.name,
                            subtitle = it.group,
                            imageUrl = ImageUrls.absolute(it.logo, base).takeIf { u -> u.isNotBlank() },
                            channel = it
                        )
                    }
                )
            )
        }
        val sport = channels.filter { ch ->
            val n = "${ch.group} ${ch.name}".lowercase(Locale.ROOT)
            n.contains("sport") || n.contains("bein") || n.contains("foot") ||
                n.contains("rmc") || n.contains("eurosport") || n.contains("dazn")
        }.filter { ch ->
            val n = "${ch.group} ${ch.name}".lowercase(Locale.ROOT)
            !n.contains("4k") && !n.contains("uhd") && !n.contains("hevc")
        }.distinctBy { normalizeChannel(it.name) }.take(20)
        if (sport.isNotEmpty()) {
            out.add(
                HomeRail(
                    "⚽ Chaînes Sport en direct",
                    sport.map {
                        RailCard(
                            it.name,
                            subtitle = it.group,
                            imageUrl = ImageUrls.absolute(it.logo, base).takeIf { u -> u.isNotBlank() },
                            channel = it
                        )
                    }
                )
            )
        }
        if (input.recent.isNotEmpty()) {
            val cards = HomeCards(input.plots, base)
            out.add(HomeRail("🕒 Chaînes récentes", cards.cards(input.recent.take(15))))
        }
        return out
    }

    /** Bandeau et rangées de catalogue, sans les genres (affichage plus tôt). */
    fun core(prepared: Prepared, seed: Long): HomeCore {
        val films = prepared.films
        val series = prepared.series
        val cards = prepared.cards
        val rails = ArrayList<HomeRail>(6)

        val newMovies = recentByYear(films).take(30)
        val byRating = sortedByRating(films)
        val top15 = byRating.take(15)
        val featuredItem = top15.firstOrNull { !it.poster.isNullOrBlank() }
            ?: newMovies.firstOrNull { !it.poster.isNullOrBlank() }
            ?: top15.firstOrNull()
            ?: newMovies.firstOrNull()
            ?: films.firstOrNull()
        val featured = featuredItem?.let {
            HomeFeatured(
                it.name,
                cards.subtitle(it),
                cards.poster(it),
                it
            )
        }

        if (newMovies.isNotEmpty()) {
            rails.add(HomeRail("🆕 Nouveautés Films", cards.cards(newMovies.take(RAIL_CARDS))))
        }
        val newSeries = recentByYear(series).take(30)
        if (newSeries.isNotEmpty()) {
            rails.add(HomeRail("🆕 Nouveautés Séries", cards.cards(newSeries.take(RAIL_CARDS))))
        }
        val topFilms = byRating.take(RAIL_CARDS)
        if (topFilms.isNotEmpty()) {
            rails.add(HomeRail("🔥 Top film du moment", cards.cards(topFilms)))
        }
        val topSeries = sortedByRating(series).take(RAIL_CARDS)
        if (topSeries.isNotEmpty()) {
            rails.add(HomeRail("🔥 Top séries du moment", cards.cards(topSeries)))
        }
        val randomFilms = seededShuffle(films, seed).take(RAIL_CARDS)
        if (randomFilms.isNotEmpty()) {
            rails.add(HomeRail("🎲 20 films au hasard", cards.cards(randomFilms)))
        }
        return HomeCore(featured, rails)
    }

    /** Rangées de genre, calculées sur l'index déjà préparé. */
    fun genres(prepared: Prepared, seed: Long): List<HomeRail> {
        val out = ArrayList<HomeRail>(GENRES.size)
        val cards = prepared.cards
        for (genre in GENRES) {
            // contains(..., ignoreCase) ne crée aucune chaîne : pas de minuscules à
            // précalculer pour 20 000 titres.
            val picks = prepared.films.filter { film ->
                film.category?.contains(genre, ignoreCase = true) == true ||
                    film.name.contains(genre, ignoreCase = true)
            }
            if (picks.size < GENRE_MIN_CARDS) continue
            val shuffled = seededShuffle(picks, seed xor genre.lowercase(Locale.ROOT).hashCode().toLong())
                .take(RAIL_CARDS)
            out.add(HomeRail(genre, cards.cards(shuffled)))
        }
        return out
    }

    /** Films d'un genre (pour un test ou un diagnostic). */
    fun genrePool(prepared: Prepared, genre: String): List<VodItem> = prepared.films.filter { film ->
        film.category?.contains(genre, ignoreCase = true) == true ||
            film.name.contains(genre, ignoreCase = true)
    }

    private val yearMark = Regex("\\[fr\\]|\\(19\\d{2}\\)|\\(20\\d{2}\\)")
    private val qualityMark =
        Regex("4k|uhd|fhd|1080p|720p|hd|sd|hevc|h265|hdr|atmos|bluray|truefrench|multi|vf|vostfr")
    private val noise = Regex("[^a-z0-9 ]")
    private val spaces = Regex("\\s+")

    /** Clé de déduplication d'un titre (expressions compilées une seule fois). */
    fun keyOf(name: String): String {
        var s = name.lowercase(Locale.ROOT)
        s = yearMark.replace(s, " ")
        s = qualityMark.replace(s, " ")
        s = noise.replace(s, " ")
        return spaces.replace(s, " ").trim()
    }

    /** Garde le meilleur exemplaire de chaque titre (qualité, puis ordre du portail). */
    private fun dedup(items: List<VodItem>): List<VodItem> {
        val groups = LinkedHashMap<String, VodItem>()
        for (item in items) {
            val key = keyOf(item.name)
            val current = groups[key]
            if (current == null || qualityScore(item.name) > qualityScore(current.name)) {
                groups[key] = item
            }
        }
        return groups.values.toList()
    }

    /**
     * Tri par année décroissante, l'année courante d'abord. L'année est lue une
     * seule fois par titre : la relire à chaque comparaison coûtait une
     * expression régulière par comparaison.
     */
    private fun recentByYear(items: List<VodItem>): List<VodItem> {
        if (items.isEmpty()) return items
        val currentYear = Calendar.getInstance().get(Calendar.YEAR)
        val years = HashMap<String, Int>(items.size * 2)
        for (item in items) years[item.id] = yearOf(item)
        return items.sortedWith(
            compareByDescending<VodItem> { years[it.id] == currentYear }
                .thenByDescending { years[it.id] ?: 0 }
        )
    }

    /** Tri par note décroissante, note convertie une seule fois par titre. */
    private fun sortedByRating(items: List<VodItem>): List<VodItem> {
        if (items.isEmpty()) return items
        val rated = ArrayList<Pair<VodItem, Double>>(items.size)
        for (item in items) {
            rated.add(item to (item.rating?.replace(',', '.')?.toDoubleOrNull() ?: 0.0))
        }
        rated.sortByDescending { it.second }
        return rated.map { it.first }
    }

    private val yearPattern = Regex("\\d{4}")

    private fun yearOf(item: VodItem): Int = yearPattern.find(item.year ?: "")?.value?.toIntOrNull() ?: 0

    private fun normalizeChannel(name: String): String {
        var s = name.lowercase(Locale.ROOT)
        s = s.replace(Regex("\\[fr\\]|fr:|fr\\||tnt"), " ")
        s = s.replace(Regex("4k|uhd|fhd|hd|hevc"), " ")
        s = s.replace(Regex("[^a-z0-9 ]"), " ")
        return s.replace(Regex("\\s+"), " ").trim()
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

    private fun seededShuffle(items: List<VodItem>, seed: Long): List<VodItem> =
        items.shuffled(Random(seed))
}
