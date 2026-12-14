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

    const val RAIL_CARDS = 20
    private const val GENRE_MIN_CARDS = 2

    /** Une rangée de genre : identifiant stable, libellé et mots-clés. */
    class Genre(val id: String, val label: String, val words: List<String>)

    val GENRES = listOf(
        Genre(
            "genre_action", "Action",
            listOf("action", "guerre", "aventure", "arts martiaux", "espionnage", "western")
        ),
        Genre("genre_comedy", "Comédie", listOf("comedie", "comique", "humour")),
        Genre(
            "genre_thriller", "Thriller",
            listOf("thriller", "policier", "suspense", "crime", "mystere")
        ),
        Genre("genre_animation", "Animation", listOf("animation", "anime", "dessin anime")),
        Genre(
            "genre_scifi", "Science-fiction",
            listOf("science fiction", "sci fi", "science", "fantastique", "fantasy")
        ),
        Genre("genre_drama", "Drame", listOf("drame", "dramatique")),
        Genre("genre_horror", "Horreur", listOf("horreur", "epouvante")),
        Genre("genre_romance", "Romance", listOf("romance", "romantique"))
    )

    /** Toutes les lignes proposées dans « Personnaliser les lignes ». */
    val RAIL_CHOICES: List<Pair<String, String>> =
        listOf(
            "live" to "📺 En ce moment à la TV",
            "resume" to "🕒 Reprendre la lecture",
            "recent_movies" to "🆕 Nouveautés Films",
            "random_movies" to "🎲 20 Films Aléatoires",
            "top_movies" to "🔥 Top film du moment",
            "recent_series" to "🆕 Nouveautés Séries",
            "random_series" to "🎲 20 Séries Aléatoires",
            "top_series" to "🔥 Top séries du moment",
            "sport" to "⚽ Chaînes Sport en direct"
        ) + GENRES.map { it.id to "🎲 ${it.label} (20 films aléatoires · 15 min)" }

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
            rating = item.rating.orEmpty().trim().replace('.', ','),
            year = yearOf(item).takeIf { it > 0 }?.toString().orEmpty(),
            badge = qualityTag(item.name),
            vodItem = item
        )

        fun cards(items: List<VodItem>): List<RailCard> = items.map { card(it) }
    }

    /** Indexe et déduplique le catalogue. Un seul passage sur les titres. */
    fun prepare(input: HomeInputs): Prepared {
        val cards = HomeCards(input.plots, input.imageBase)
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
        val french = frenchLiveChannels(channels).take(25)
        if (french.isNotEmpty()) {
            out.add(
                HomeRail(
                    id = "live",
                    title = "📺 En ce moment à la TV (Direct)",
                    subtitle = "Chaînes françaises en qualité HD",
                    cards = french.map {
                        RailCard(
                            it.name,
                            subtitle = it.group,
                            imageUrl = ImageUrls.absolute(it.logo, base)
                                .takeIf { u -> u.isNotBlank() },
                            badge = "DIRECT",
                            channel = it
                        )
                    }
                )
            )
            // Rail « Ce soir à la TV (21h) » : s'affiche même sans EPG, grâce
            // au programme éditorial de repli par chaîne.
            out.add(
                HomeRail(
                    id = "primetime",
                    title = "🌙 Ce soir à la TV (21h)",
                    subtitle = "Les programmes de soirée des chaînes françaises",
                    cards = french.map { ch ->
                        val (primeTitle, primeTime) = primeTimeProgram(ch)
                        RailCard(
                            title = primeTitle,
                            subtitle = "${ch.name} · $primeTime",
                            imageUrl = ImageUrls.absolute(ch.logo, base)
                                .takeIf { u -> u.isNotBlank() },
                            badge = "21:00",
                            channel = ch
                        )
                    }
                )
            )
        }
        val sport = sportChannels(channels)
        if (sport.isNotEmpty()) {
            out.add(
                HomeRail(
                    id = "sport",
                    title = "⚽ Chaînes Sport en direct",
                    subtitle = "Sport français et beIN en arabe, en direct",
                    cards = sport.map {
                        RailCard(
                            it.name,
                            subtitle = it.group,
                            imageUrl = ImageUrls.absolute(it.logo, base)
                                .takeIf { u -> u.isNotBlank() },
                            badge = "DIRECT",
                            channel = it
                        )
                    }
                )
            )
        }
        if (input.recent.isNotEmpty()) {
            val cards = HomeCards(input.plots, base)
            out.add(
                HomeRail(
                    id = "resume",
                    title = "🕒 Reprendre la lecture",
                    subtitle = "Vos derniers titres regardés",
                    cards = cards.cards(input.recent.take(15))
                )
            )
        }
        return out
    }

    /**
     * Bandeau et rangées de catalogue, sans les genres (affichage plus tôt).
     *
     * [topFilms] et [topSeries] viennent du classement de popularité (TMDB).
     * Quand ils sont vides, le classement local sur les titres récents prend le
     * relais : la rangée n'affiche pas de vieux films à la place.
     */
    fun core(
        prepared: Prepared,
        seed: Long,
        topFilms: List<VodItem> = emptyList(),
        topSeries: List<VodItem> = emptyList()
    ): HomeCore {
        val films = prepared.films
        val series = prepared.series
        val cards = prepared.cards
        val rails = ArrayList<HomeRail>(7)

        val currentYear = Calendar.getInstance().get(Calendar.YEAR)
        // Bandeau : un film récent, tiré au hasard, avec affiche et description.
        val heroPool = films.filter { film ->
            !film.poster.isNullOrBlank() && yearOf(film).let { it == 0 || it >= currentYear - 1 }
        }.ifEmpty {
            films.filter { !it.poster.isNullOrBlank() }
        }.ifEmpty { films }
        val featuredItem = seededShuffle(heroPool, seed).firstOrNull()
        val featured = featuredItem?.let {
            HomeFeatured(
                title = it.name,
                plot = cards.subtitle(it),
                poster = cards.poster(it),
                backdrop = cards.poster(it),
                rating = it.rating.orEmpty().trim().replace('.', ','),
                year = yearOf(it).takeIf { year -> year > 0 }?.toString().orEmpty(),
                vodItem = it
            )
        }

        val newMovies = recentByYear(films).take(RAIL_CARDS)
        if (newMovies.isNotEmpty()) {
            rails.add(
                HomeRail(
                    id = "recent_movies",
                    title = "🆕 Nouveautés Films",
                    subtitle = "Les derniers films ajoutés",
                    cards = cards.cards(newMovies)
                )
            )
        }
        val topMovieCards = (if (topFilms.size >= GENRE_MIN_CARDS) topFilms
        else topRecent(films, RAIL_CARDS)).take(RAIL_CARDS)
        if (topMovieCards.isNotEmpty()) {
            rails.add(
                HomeRail(
                    id = "top_movies",
                    title = "🔥 Top film du moment",
                    subtitle = "Les films les plus populaires en ce moment",
                    cards = cards.cards(topMovieCards)
                )
            )
        }
        val randomFilms = seededShuffle(films, seed).take(RAIL_CARDS)
        if (randomFilms.isNotEmpty()) {
            rails.add(
                HomeRail(
                    id = "random_movies",
                    title = "🎲 20 Films Aléatoires",
                    subtitle = "Renouvellement automatique toutes les 15 min",
                    cards = cards.cards(randomFilms),
                    actionLabel = "Mélanger 20 films"
                )
            )
        }
        val newSeries = recentByYear(series).take(RAIL_CARDS)
        if (newSeries.isNotEmpty()) {
            rails.add(
                HomeRail(
                    id = "recent_series",
                    title = "🆕 Nouveautés Séries",
                    subtitle = "Les dernières séries ajoutées",
                    cards = cards.cards(newSeries)
                )
            )
        }
        val topSeriesCards = (if (topSeries.size >= GENRE_MIN_CARDS) topSeries
        else topRecent(series, RAIL_CARDS)).take(RAIL_CARDS)
        if (topSeriesCards.isNotEmpty()) {
            rails.add(
                HomeRail(
                    id = "top_series",
                    title = "🔥 Top séries du moment",
                    subtitle = "Les séries les plus populaires en ce moment",
                    cards = cards.cards(topSeriesCards)
                )
            )
        }
        val randomSeries = seededShuffle(series, seed).take(RAIL_CARDS)
        if (randomSeries.isNotEmpty()) {
            rails.add(
                HomeRail(
                    id = "random_series",
                    title = "🎲 20 Séries Aléatoires",
                    subtitle = "Renouvellement automatique toutes les 15 min",
                    cards = cards.cards(randomSeries),
                    actionLabel = "Mélanger 20 séries"
                )
            )
        }
        return HomeCore(featured, rails)
    }

    /** Mots qui désignent une chaîne de sport. */
    private val SPORT_WORDS = listOf(
        "sport", "bein", "rmc", "eurosport", "dazn", "equipe", "foot",
        "ligue 1", "nba", "ufc", "formule 1"
    )

    /** Marques sport françaises, souvent sans mention de pays dans le nom. */
    private val FRENCH_SPORT_BRANDS = listOf(
        "rmc sport", "rmc", "equipe", "canal+ sport", "canal sport", "eurosport",
        "dazn", "multisports", "foot+", "telefoot"
    )

    /** Lettres arabes : une chaîne qui en porte est une chaîne arabe. */
    private val arabicLetters = Regex("[\u0600-\u06FF]")

    private fun isSportChannel(ch: Channel): Boolean {
        val n = fold("${ch.group} ${ch.name}")
        return SPORT_WORDS.any { n.contains(fold(it)) }
    }

    /** Chaîne française : le portail met souvent le pays dans le groupe. */
    private fun isFrenchChannel(ch: Channel): Boolean {
        val n = "${ch.group} ${ch.name}".lowercase(Locale.ROOT)
        return n.contains("fr:") || n.contains("fr|") || n.contains("[fr]") ||
            n.contains(" fr ") || n.endsWith(" fr") || n.contains("france") ||
            n.contains("francais") || n.contains("français") || n.contains("tnt")
    }

    private fun isFrenchSportChannel(ch: Channel): Boolean {
        if (isFrenchChannel(ch)) return true
        val n = fold("${ch.group} ${ch.name}")
        return FRENCH_SPORT_BRANDS.any { n.contains(fold(it)) }
    }

    /** beIN en arabe : beIN Sports plus un marqueur arabe (ou des lettres arabes). */
    private fun isArabicBein(ch: Channel): Boolean {
        val raw = "${ch.group} ${ch.name}"
        val n = raw.lowercase(Locale.ROOT)
        if (!n.contains("bein")) return false
        if (arabicLetters.containsMatchIn(raw)) return true
        return n.contains(" ar ") || n.contains("ar:") || n.contains("ar|") ||
            n.contains("[ar]") || n.endsWith(" ar") || n.contains("arabe") ||
            n.contains("arabic") || n.contains("mena") || n.contains("arab")
    }

    /**
     * Chaînes du rail sport : d'abord les chaînes sport françaises, puis beIN
     * en arabe, puis le reste du sport. Un même nom n'apparaît qu'une fois et
     * les versions 4K, UHD et HEVC sont écartées.
     */
    fun sportChannels(channels: List<Channel>): List<Channel> {
        if (channels.isEmpty()) return channels
        val hd = channels.filter { ch ->
            val n = "${ch.group} ${ch.name}".lowercase(Locale.ROOT)
            !n.contains("4k") && !n.contains("uhd") && !n.contains("hevc")
        }
        // Uniquement les chaînes sport demandées : sport français (Infosport,
        // Canal+ Foot, RMC) et beIN en arabe. Les autres chaînes sport sont
        // écartées.
        val sport = hd.filter { ch ->
            isSportChannel(ch) && (isWantedFrenchSportChannel(ch) || isArabicBein(ch))
        }
        if (sport.isEmpty()) return emptyList()
        val seen = HashSet<String>()
        val out = ArrayList<Channel>(24)
        fun take(list: List<Channel>, max: Int) {
            var added = 0
            for (ch in list) {
                if (out.size >= 24 || added >= max) return
                if (seen.add(normalizeChannel(ch.name))) {
                    out.add(ch)
                    added++
                }
            }
        }
        take(sport.filter { !isArabicBein(it) }, 15)
        take(sport.filter { isArabicBein(it) }, 10)
        return out
    }

    /** Chaîne sport française retenue pour le rail : Infosport, Canal+ Foot, RMC. */
    private fun isWantedFrenchSportChannel(ch: Channel): Boolean {
        val n = fold("${ch.group} ${ch.name}")
        if (n.contains("infosport")) return true
        if (n.contains("canal") && n.contains("foot")) return true
        if (n.contains("rmc")) return true
        // beIN en français (marqueur FR ou chaîne française).
        if (n.contains("bein") && isFrenchChannel(ch)) return true
        return false
    }

    /** Chaînes françaises en direct, avec repli sur les noms connus si aucun
     *  préfixe « FR: » n'est présent. Les versions 4K/UHD/HEVC et Afrique sont
     *  écartées, un même nom n'apparaît qu'une fois. */
    fun frenchLiveChannels(channels: List<Channel>): List<Channel> {
        if (channels.isEmpty()) return channels
        val hasFrPrefix = channels.any { ch ->
            val n = "${ch.group} ${ch.name}".lowercase(Locale.ROOT)
            n.contains("fr:") || n.contains("fr|") || n.contains("france") ||
                n.contains("tnt") || n.contains("[fr]")
        }
        val knownFrNames = listOf(
            "tf1", "france 2", "france 3", "france 5", "canal+", "m6", "arte",
            "c8", "w9", "tmc", "bfm", "cnews", "l'équipe", "gulli"
        )
        val base = if (hasFrPrefix) {
            channels.filter { ch ->
                val n = "${ch.group} ${ch.name}".lowercase(Locale.ROOT)
                n.contains("fr:") || n.contains("fr|") || n.contains("france") ||
                    n.contains("tnt") || n.contains("[fr]")
            }
        } else {
            channels.filter { ch ->
                val n = ch.name.lowercase(Locale.ROOT)
                knownFrNames.any { n.contains(it) }
            }
        }
        return base.filter { ch ->
            val n = "${ch.group} ${ch.name}".lowercase(Locale.ROOT)
            !n.contains("4k") && !n.contains("uhd") && !n.contains("hevc") &&
                !n.contains("afrique") && !n.contains("africa")
        }.distinctBy { normalizeChannel(it.name) }
    }

    /** Programme éditorial de repli pour le rail « Ce soir à la TV (21h) »,
     *  utilisé quand l'EPG du soir est vide en base. */
    fun primeTimeProgram(channel: Channel): Pair<String, String> {
        val n = channel.name.uppercase(Locale.ROOT)
        return when {
            n.contains("TF1") -> "TF1 : Le Grand Film / Soirée Inédite" to "21:10 - 23:15"
            n.contains("FRANCE 2") -> "France 2 : Envoyé Spécial / Magazine" to "21:05 - 22:50"
            n.contains("FRANCE 3") -> "France 3 : Documentaire / Fiction" to "21:05 - 22:40"
            n.contains("FRANCE 5") -> "France 5 : Documentaire / Culture" to "20:50 - 22:30"
            n.contains("M6") -> "M6 : Capital / Grand Cinéma" to "21:10 - 23:00"
            n.contains("ARTE") -> "Arte : Film / Documentaire culturel" to "20:50 - 22:30"
            n.contains("W9") -> "W9 : Film / Divertissement" to "21:05 - 23:00"
            n.contains("TMC") -> "TMC : Film / Série" to "21:15 - 23:00"
            n.contains("C8") -> "C8 : Talk-show / Divertissement" to "21:15 - 23:15"
            n.contains("BFM") -> "BFM TV : Info / Débat" to "21:00 - 22:00"
            n.contains("CNEWS") -> "CNews : L'Heure des Pros / Débat" to "21:00 - 22:30"
            n.contains("EQUIPE") -> "L'Équipe : Soir de Sport" to "21:00 - 23:00"
            n.contains("GULLI") -> "Gulli : Film d'animation / Famille" to "21:00 - 22:30"
            n.contains("CANAL") -> "Canal+ : Film / Série inédite" to "21:00 - 23:00"
            else -> "${channel.name} : Programme de soirée" to "21:00 - 22:30"
        }
    }

    /** Rangées de genre, calculées sur l'index déjà préparé. */
    fun genres(prepared: Prepared, seed: Long): List<HomeRail> {
        val out = ArrayList<HomeRail>(GENRES.size)
        val cards = prepared.cards
        for (genre in GENRES) {
            val picks = prepared.films.filter { film -> matchesGenre(film, genre) }
            if (picks.size < GENRE_MIN_CARDS) continue
            // Sélection qualitative : les 60 meilleurs films du genre, puis
            // déduplication par titre (jusqu'à 40), puis tirage à 20 avec une
            // graine propre au genre.
            val top = picks.sortedWith(
                compareByDescending<VodItem> {
                    val y = yearOf(it)
                    val r = it.rating?.replace(',', '.')?.toDoubleOrNull() ?: 0.0
                    if (y >= Calendar.getInstance().get(Calendar.YEAR) - 1) 1000.0 * y + r else r
                }.thenByDescending { yearOf(it) }
            ).take(60)
            val deduped = dedup(top).take(40)
            if (deduped.size < GENRE_MIN_CARDS) continue
            val shuffled = seededShuffle(
                deduped, seed xor genre.id.hashCode().toLong()
            ).take(RAIL_CARDS)
            out.add(
                HomeRail(
                    id = genre.id,
                    title = "🎲 ${genre.label} (20 films aléatoires · 15 min)",
                    subtitle = "Sélection de 20 films ${genre.label} renouvelée toutes les 15 min",
                    cards = cards.cards(shuffled)
                )
            )
        }
        return out
    }

    /** Classement local de secours : d'abord les titres récents, puis la note. */
    fun topRecent(items: List<VodItem>, limit: Int): List<VodItem> {
        if (items.isEmpty()) return items
        val currentYear = Calendar.getInstance().get(Calendar.YEAR)
        val recent = items.filter { yearOf(it) == 0 || yearOf(it) >= currentYear - 3 }
            .ifEmpty { items }
        val rated = ArrayList<Pair<VodItem, Double>>(recent.size)
        for (item in recent) {
            rated.add(item to (item.rating?.replace(',', '.')?.toDoubleOrNull() ?: 0.0))
        }
        rated.sortWith(
            compareByDescending<Pair<VodItem, Double>> { it.second }
                .thenByDescending { yearOf(it.first) }
        )
        return rated.map { it.first }.distinctBy { keyOf(it.name) }.take(limit)
    }

    private fun matchesGenre(item: VodItem, genre: Genre): Boolean {
        val text = fold("${item.name} ${item.category.orEmpty()}")
        return genre.words.any { text.contains(fold(it)) }
    }

    /** Normalise un texte (accents, casse) pour la comparaison. */
    fun fold(text: String): String =
        java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "")
            .lowercase(Locale.ROOT)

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

    private val yearPattern = Regex("\\d{4}")

    private fun yearOf(item: VodItem): Int =
        yearPattern.find(item.year ?: "")?.value?.toIntOrNull() ?: 0

    /** Étiquette de qualité du titre, affichée sur la vignette (« 4K »…). */
    private val qualityTagPattern = Regex("(?i)\\b(4K|UHD|HDR10\\+|HDR|FHD|HD)\\b")

    private fun qualityTag(name: String): String =
        qualityTagPattern.find(name)?.groupValues?.get(1)?.uppercase(Locale.ROOT).orEmpty()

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
