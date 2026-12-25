package com.novatv.player.ui.home

import com.novatv.player.model.Channel
import com.novatv.player.model.VodItem
import com.novatv.player.data.Charts
import com.novatv.player.util.ImageUrls
import java.util.Calendar
import java.util.Locale
import java.util.Random

/** Données lues une seule fois par l'accueil (instantané hors fil principal). */
class HomeInputs(
    val channels: List<Channel> = emptyList(),
    val recent: List<VodItem> = emptyList(),
    /** Chaînes regardées récemment (rail « Chaînes récentes »). */
    val recentChannels: List<Channel> = emptyList(),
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

    /** Catalogue dédupliqué, prêt pour toutes les rangées. */
    class Prepared internal constructor(
        val films: List<VodItem>,
        val allFilms: List<VodItem> = films,
        val series: List<VodItem>,
        val cards: HomeCards,
        /** Films candidats par genre (déjà triés et dédupliqués), calculés une seule fois. */
        internal val genrePools: Map<String, List<VodItem>> = emptyMap()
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

        /** Cartes d'un classement, numérotées à partir de 1. */
        fun rankedCards(items: List<VodItem>): List<RailCard> =
            items.mapIndexed { index, item -> card(item).copy(rank = index + 1) }
    }

    /** Indexe et déduplique le catalogue. Un seul passage sur les titres. */
    fun prepare(input: HomeInputs, allFilms: List<VodItem> = input.films): Prepared {
        val cards = HomeCards(input.plots, input.imageBase)
        val films = dedup(input.films)
        val series = dedup(input.series)
        return Prepared(
            films = films,
            allFilms = dedup(allFilms),
            series = series,
            cards = cards,
            genrePools = buildGenrePools(films)
        )
    }

    /**
     * Prépare une seule fois les candidats de chaque genre : un pli de texte
     * par film (et non un par film et par genre), puis le tri et la
     * déduplication. « Mélanger » n'a plus qu'à tirer 20 films dans la liste.
     */
    private fun buildGenrePools(films: List<VodItem>): Map<String, List<VodItem>> {
        if (films.isEmpty()) return emptyMap()
        val folded = HashMap<String, String>(films.size * 2)
        for (film in films) folded[film.id] = fold(film.name + " " + film.category.orEmpty())
        val currentYear = Calendar.getInstance().get(Calendar.YEAR)
        val out = HashMap<String, List<VodItem>>(GENRES.size)
        for (genre in GENRES) {
            val words = genre.words.map { fold(it) }
            val picks = films.filter { film ->
                val text = folded[film.id].orEmpty()
                words.any { word -> text.contains(word) }
            }
            if (picks.size < GENRE_MIN_CARDS) continue
            val top = picks.sortedWith(
                compareByDescending<VodItem> {
                    val y = yearOf(it)
                    val r = it.rating?.replace(',', '.')?.toDoubleOrNull() ?: 0.0
                    if (y >= currentYear - 1) 1000.0 * y + r else r
                }.thenByDescending { yearOf(it) }
            ).take(60)
            val deduped = dedup(top).take(40)
            if (deduped.size < GENRE_MIN_CARDS) continue
            out[genre.id] = deduped
        }
        return out
    }

    /** Écarte les lignes séparatrices/bannières présentes dans certains portails Stalker. */
    fun isDisplayableChannel(ch: Channel): Boolean {
        val name = ch.name.trim()
        if (name.isBlank()) return false
        if (name.contains("▬") || name.contains("══") || name.contains("───") || name.contains("•••")) return false
        if (name.contains("•●") || name.contains("●•") || name.contains("★★") || name.contains("--★★")) return false
        if (name.startsWith("===") || name.startsWith("###") || name.startsWith("***") || name.startsWith("---")) return false
        if (name.contains("|") && name.contains("generalistes", ignoreCase = true) && name.trim().endsWith("|BE", ignoreCase = true)) return false
        return true
    }

    /** Rangées du direct : disponibles sans lire le catalogue. */
    fun liveRails(input: HomeInputs): List<HomeRail> {
        val out = ArrayList<HomeRail>(3)
        val base = input.imageBase
        val channels = input.channels.filter { isDisplayableChannel(it) }
        val french = frenchLiveChannels(channels).take(25)
        val liveList = french.ifEmpty { channels.take(25) }
        if (liveList.isNotEmpty()) {
            val isFrenchList = french.isNotEmpty()
            out.add(
                HomeRail(
                    id = "live",
                    title = "📺 En ce moment à la TV (Direct)",
                    subtitle = if (isFrenchList) "Chaînes françaises en qualité HD" else "Chaînes en direct de votre IPTV",
                    cards = liveList.map {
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
            if (isFrenchList) {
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
        }
        if (input.recentChannels.isNotEmpty()) {
            out.add(
                HomeRail(
                    id = "recent_channels",
                    title = "🕒 Chaînes récentes",
                    subtitle = "Vos dernières chaînes regardées · ✕ pour en retirer une",
                    cards = input.recentChannels.take(20).map { ch ->
                        RailCard(
                            title = ch.name,
                            subtitle = ch.group,
                            imageUrl = ImageUrls.absolute(ch.logo, base)
                                .takeIf { u -> u.isNotBlank() },
                            badge = "DIRECT",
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
        val topMovieCards = (if (topFilms.isNotEmpty()) topFilms
        else topMoment(films, emptyList(), RAIL_CARDS, currentYear, currentYearOnly = true)).take(RAIL_CARDS)
        if (topMovieCards.isNotEmpty()) {
            rails.add(
                HomeRail(
                    id = "top_movies",
                    title = "🔥 Top films du moment",
                    subtitle = if (topFilms.isNotEmpty()) "Classement de popularité du moment"
                    else "Sorties de l'année $currentYear · les plus populaires",
                    cards = cards.rankedCards(topMovieCards)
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
        val topSeriesCards = (if (topSeries.isNotEmpty()) topSeries
        else topMoment(series, emptyList(), RAIL_CARDS, currentYear)).take(RAIL_CARDS)
        if (topSeriesCards.isNotEmpty()) {
            rails.add(
                HomeRail(
                    id = "top_series",
                    title = "🔥 Top séries du moment",
                    subtitle = if (topSeries.isNotEmpty()) "Classement de popularité du moment"
                    else "Les séries les plus populaires du moment",
                    cards = cards.rankedCards(topSeriesCards)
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

    /** Noms de chaînes étrangères ou religieuses non françaises : jamais au direct. */
    private val nonFrenchWords = listOf(
        "islam", "muslim", "quran", "coran", "sunna", "sunnah", "hadith",
        "makkah", "mecca", "madina", "medina", "arabe", "arabic", "arab",
        "israel", "hebrew", "torah", "talmud", "bible", "gospel", "church",
        "eglise", "christian", "jesus", "hindu", "buddhis", "sikh", "orthodox",
        "united kingdom", "united states", "america", "american", "canada", "canadian",
        "u.k", "u.s", "nicktoons", "nickelodeon",
        "polsat", "polonia", "polish", "polska", "pologne", "poland", "tvp", "tvn",
        "espagne", "spain", "espana", "italia", "italie", "italian", "allemagne",
        "germany", "deutsch", "portugal", "portuguese", "belgique", "belgium",
        "suisse", "switzerland", "maroc", "morocco", "algerie", "algeria", "tunisie",
        "tunisia", "turquie", "turkey", "russie", "russia", "roumanie", "romania",
        "grece", "greece", "serbie", "serbia", "croatie", "croatia", "bulgarie",
        "bulgaria", "hongrie", "hungary", "pays-bas", "netherlands", "holland",
        "suede", "sweden", "norvege", "norway", "danemark", "denmark", "finlande",
        "finland", "irlande", "ireland", "islande", "iceland", "ukraine", "tchequie",
        "czech", "slovaquie", "slovakia", "slovenie", "slovenia", "bosnie", "bosnia",
        "macedoine", "macedonia"
    )

    /** Codes pays étrangers, comparés aux jetons du nom de groupe (« PL », « AR »…). */
    private val foreignCodes = setOf(
        "ar", "en", "de", "es", "it", "pt", "tr", "dz", "tn", "ma", "nl",
        "ru", "pl", "ro", "gr", "be", "ch", "uk", "us", "se", "no",
        "dk", "fi", "cz", "hu", "bg", "hr", "rs", "si", "sk", "ua", "isl",
        "lb", "eg", "sa", "ae", "qa", "kw", "iq", "ir", "pk", "in", "id",
        "my", "th", "vn", "ph", "cn", "jp", "kr", "br", "mx", "cl", "co",
        "pe", "za", "ng", "ke", "au", "nz", "ca", "uk", "usa", "canada", "gb",
        "tvp", "tvn", "polsat"
    )
    private val groupTokens = Regex("[a-z]+")

    private fun hasForeignGroup(group: String): Boolean {
        // Les points sont retirés pour reconnaître « U.K » et « U.S.A ».
        val g = group.lowercase(Locale.ROOT)
        val cleaned = g.replace(".", "")
        val tokens = groupTokens.findAll(cleaned).map { it.value }.toSet()
        if (tokens.any { it in foreignCodes }) return true
        return nonFrenchWords.any { word -> word.length > 3 && g.contains(word) }
    }

    private fun isNonFrenchName(ch: Channel): Boolean {
        val raw = "${ch.group} ${ch.name}".lowercase(Locale.ROOT)
        return nonFrenchWords.any { raw.contains(it) }
    }

    private fun isInfosport(ch: Channel): Boolean {
        val compact = fold("${ch.group} ${ch.name}")
            .replace(" ", "").replace("+", "").replace("-", "").replace("_", "")
        return compact.contains("infosport")
    }

    private fun isSportChannel(ch: Channel): Boolean {
        val n = fold("${ch.group} ${ch.name}")
        return SPORT_WORDS.any { n.contains(fold(it)) }
    }

    /** Chaîne française : le portail met souvent le pays dans le groupe. */
    fun isFrenchChannel(ch: Channel): Boolean {
        val raw = "${ch.group} ${ch.name}"
        // Une chaîne portant des lettres arabes n'est pas française.
        if (arabicLetters.containsMatchIn(raw)) return false
        if (isNonFrenchName(ch)) return false
        val g = ch.group.lowercase(Locale.ROOT)
        val n = ch.name.lowercase(Locale.ROOT)
        // Marqueurs étrangers dans le groupe (« PL », « AR », « Pologne »…) :
        // la chaîne n'est pas française.
        if (hasForeignGroup(g)) return false
        if (g.contains("france") || g.contains("tnt") || g.contains("french") ||
            g.contains("français") || g.contains("francais") || g.contains("français")) return true
        // Jeton « fr » isolé dans le groupe.
        if (Regex("\\bfr\\b").containsMatchIn(g)) return true
        if (g.contains("fr:") || g.contains("fr|") || g.contains("fr ") ||
            g.contains("[fr]") || g.endsWith(" fr")) return true
        // Repli sur les noms connus, uniquement si le groupe n'indique pas un
        // autre pays (déjà exclu plus haut). Le nom doit être un mot entier :
        // « KTO » ne doit pas reconnaître « NICKTOONS ».
        return matchesKnownFrench(n)
    }

    private fun matchesWhole(text: String, word: String): Boolean {
        var from = 0
        while (true) {
            val i = text.indexOf(word, from)
            if (i < 0) return false
            val before = if (i == 0) ' ' else text[i - 1]
            val end = i + word.length
            val after = if (end >= text.length) ' ' else text[end]
            if (!before.isLetterOrDigit() && !after.isLetterOrDigit()) return true
            from = i + 1
        }
    }

    private fun matchesKnownFrench(name: String): Boolean = knownFrenchNames.any {
        matchesWhole(name, it.lowercase(Locale.ROOT))
    }

    /** Noms de chaînes françaises connues. */
    private val knownFrenchNames = listOf(
        "tf1", "france 2", "france 3", "france 4", "france 5", "canal+", "m6", "arte",
        "c8", "w9", "tmc", "bfm", "cnews", "l'équipe", "gulli", "tf1 series",
        "paris premiere", "teva", "téva", "nrj 12", "cherie 25", "chérie 25", "lci",
        "france info", "franceinfo", "france 24", "tv5", "culturebox", "tfx", "6ter",
        "cstar", "rmc story", "rmc découverte", "rmc decouverte", "infosport",
        "comédie+", "comedie+", "planète+", "planete+", "ushuaïa", "ushuaia", "kto",
        "numero 23", "numéro 23", "france ô", "france o"
    )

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
            if (!isDisplayableChannel(ch)) return@filter false
            val n = "${ch.group} ${ch.name}".lowercase(Locale.ROOT)
            !n.contains("4k") && !n.contains("uhd")
        }
        // Uniquement les chaînes sport demandées : sport français (Infosport,
        // Canal+ Foot, RMC) et beIN en arabe. Les autres chaînes sport sont
        // écartées. Une version HEVC est gardée en dernier recours (pour ne pas
        // perdre Infosport si le portail n'a que cette version).
        val placeholders = setOf("rmc sports", "rmc sport", "bein sports", "bein sport", "rmc", "bein")
        val sport = hd.filter { ch ->
            val key = normalizeChannel(ch.name)
            key.isNotBlank() && key !in placeholders &&
                (isSportChannel(ch) || isInfosport(ch)) &&
                (isWantedFrenchSportChannel(ch) || isArabicBein(ch))
        }.sortedBy { ch ->
            val n = fold("${ch.group} ${ch.name}")
            val compact = n.replace(" ", "").replace("+", "").replace("-", "").replace("_", "")
            val rank = when {
                isInfosport(ch) -> 0
                n.contains("canal") && n.contains("foot") -> 1
                compact.contains("rmcsport") -> 2
                n.contains("bein") && !isArabicBein(ch) -> 3
                else -> 4
            }
            if ("${ch.group} ${ch.name}".lowercase(Locale.ROOT).contains("hevc")) rank + 10 else rank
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
        take(sport.filter { !isArabicBein(it) }, 20)
        take(sport.filter { isArabicBein(it) }, 10)
        return out
    }

    /** Chaîne sport française retenue pour le rail : Infosport, Canal+ Foot, RMC. */
    private fun isWantedFrenchSportChannel(ch: Channel): Boolean {
        val n = fold("${ch.group} ${ch.name}")
        val compact = n.replace(" ", "").replace("+", "").replace("-", "").replace("_", "")
        if (isInfosport(ch)) return true
        if (n.contains("canal") && n.contains("foot")) return true
        if (compact.contains("rmcsport")) return true
        // beIN en français (marqueur FR ou chaîne française, ou « fr » dans le nom).
        if (n.contains("bein") && (isFrenchChannel(ch) || n.contains(" fr") || n.contains("france"))) return true
        // beIN 1/2/3 en français : nom portant un numéro et un marqueur français.
        if (n.contains("bein") && (n.contains(" 1") || n.contains(" 2") || n.contains(" 3")) &&
            (n.contains("fr") || isFrenchChannel(ch))) return true
        return false
    }

    /** Chaînes françaises en direct, avec repli sur les noms connus si aucun
     *  préfixe « FR: » n'est présent. Les versions 4K/UHD/HEVC et Afrique sont
     *  écartées, un même nom n'apparaît qu'une fois. */
    fun frenchLiveChannels(channels: List<Channel>): List<Channel> {
        if (channels.isEmpty()) return channels
        val base = channels.filter { ch -> isFrenchChannel(ch) }
        // Repli si aucune chaîne n'est détectée comme française : on garde les
        // noms français connus, sans groupe étranger.
        val filtered = if (base.isEmpty()) {
            channels.filter { ch ->
                val n = ch.name.lowercase(Locale.ROOT)
                val g = ch.group.lowercase(Locale.ROOT)
                if (arabicLetters.containsMatchIn("${ch.group} ${ch.name}")) return@filter false
                if (isNonFrenchName(ch)) return@filter false
                !hasForeignGroup(g) && matchesKnownFrench(n)
            }
        } else base
        return filtered.filter { ch ->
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

    /** Rangées de genre : simple tirage dans les candidats déjà préparés. */
    fun genres(prepared: Prepared, seed: Long): List<HomeRail> {
        val out = ArrayList<HomeRail>(GENRES.size)
        val cards = prepared.cards
        for (genre in GENRES) {
            val deduped = prepared.genrePools[genre.id] ?: continue
            val shuffled = seededShuffle(
                deduped, seed xor genre.id.hashCode().toLong()
            ).take(RAIL_CARDS)
            out.add(
                HomeRail(
                    id = genre.id,
                    title = "🎲 ${genre.label} (20 films aléatoires · 15 min)",
                    subtitle = "Sélection de 20 films ${genre.label} renouvelée toutes les 15 min",
                    cards = cards.cards(shuffled),
                    actionLabel = "Mélanger 20 films"
                )
            )
        }
        return out
    }

    /**
     * « Top du moment » : classe le catalogue selon les entrées de popularité
     * (TMDB en premier, IMDb/AlloCiné en repli), en gardant l'ordre des
     * entrées. On privilégie les films récents (année en cours ou précédente)
     * puis on élargit à tout le catalogue, puis aux mieux notés locaux : la
     * rangée n'est jamais vide tant que le catalogue contient des films.
     */
    fun topMoment(
        items: List<VodItem>,
        entries: List<Charts.ChartEntry>,
        limit: Int = RAIL_CARDS,
        currentYear: Int = Calendar.getInstance().get(Calendar.YEAR),
        currentYearOnly: Boolean = false
    ): List<VodItem> {
        if (items.isEmpty() || limit <= 0) return emptyList()
        val all = dedup(items)
        // « Top films » : uniquement les films sortis cette année. Si le
        // catalogue n'en contient aucun, on garde tout le catalogue.
        val thisYear = if (currentYearOnly) all.filter { yearOf(it) == currentYear } else emptyList()
        val pool = if (thisYear.isNotEmpty()) thisYear else all
        val yearEntries = if (thisYear.isNotEmpty() && entries.isNotEmpty())
            entries.filter { it.year == 0 || it.year == currentYear } else entries
        val picked = ArrayList<VodItem>(limit)
        val used = HashSet<String>()

        fun add(candidates: List<VodItem>) {
            for (item in candidates) {
                if (picked.size >= limit) return
                val key = keyOf(item.name)
                if (key.isBlank() || !used.add(key)) continue
                picked.add(item)
            }
        }

        if (entries.isNotEmpty()) {
            if (thisYear.isNotEmpty()) {
                // Classement du moment, limité aux sorties de l'année en cours.
                add(Charts.ranked(pool, yearEntries, limit))
            } else {
                // 1. Classement du moment sur les titres récents.
                val recent = pool.filter { item ->
                    val y = yearOf(item)
                    y == 0 || y >= currentYear - 1
                }
                add(Charts.ranked(recent, entries, limit))
                // 2. Puis sur tout le catalogue si le classement est court.
                if (picked.size < limit) add(Charts.ranked(pool, entries, limit))
            }
        }
        // 3. Complément local : titres récents les mieux notés.
        if (picked.size < limit) {
            val remaining = pool.filter { keyOf(it.name) !in used }
            add(topRecent(remaining, limit - picked.size))
        }
        return picked.take(limit)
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

    /** Normalise un texte (accents, casse) pour la comparaison. */
    fun fold(text: String): String =
        java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFD)
            .replace(diacritics, "")
            .lowercase(Locale.ROOT)

    private val diacritics = Regex("\\p{M}+")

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
        s = s.replace(
            Regex("4k|uhd|fhd|hdr10\\+|hdr|hd|sd|hevc|h265|x265|1080p|720p|multi|vf|vostfr"),
            " "
        )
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
