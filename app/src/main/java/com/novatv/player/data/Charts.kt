package com.novatv.player.data

import com.novatv.player.model.VodItem
import com.novatv.player.util.normalizeName
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * « Top 100 du moment » lu chez AlloCiné, le site français de référence :
 * « À l'affiche » pour les films du moment et « Top séries » pour les séries.
 * Les deux pages sont publiques et paginées par quinze titres.
 *
 * Note honnête : IMDb (popularité / moviemeter / tvmeter) a été envisagé comme
 * source principale, mais aucune source IMDb publique et fiable n'existe sans
 * clé ni coût : les données « Meters » d'IMDb sont vendues via AWS Data
 * Exchange (contrats annuels à six chiffres) et le site bloque toute requête
 * automatisée (WAF, HTTP 202). Le seul contournement connu (lecteur Jina,
 * r.jina.ai) est un proxy tiers sans SLA, limité à 20 requêtes/min/IP et au
 * parsing fragile d'une page Markdown : il a été écarté pour ne pas rendre le
 * rail dépendant d'un service tiers instable. AlloCiné (site français de
 * référence, gratuit, pages publiques) est donc la source retenue.
 *
 * Le portail IPTV ne publie pas ce classement : on récupère l'ordre du site,
 * puis on ne garde que les titres réellement présents dans l'abonnement.
 *
 * Pour maximiser les correspondances avec le catalogue (qui peut utiliser le
 * titre original plutôt que le titre français, ou ranger l'article en fin de
 * titre, ou conserver un sous-titre que le site découpe), on récupère aussi
 * le titre original de chaque fiche et on calcule plusieurs variantes de clé.
 */
typealias ChartEntry = com.novatv.player.data.Charts.ChartEntry
typealias TrendingEntry = com.novatv.player.data.Charts.ChartEntry
typealias TrendingMovie = com.novatv.player.data.Charts.ChartEntry
typealias TrendingItem = com.novatv.player.data.Charts.ChartEntry

object Charts {

    /** Entrée de classement TMDB enrichie (titre, titre original, année, popularité, votes). */
    data class ChartEntry(
        val title: String,
        val originalTitle: String = "",
        val year: Int = 0,
        val popularity: Double = 0.0,
        val voteAverage: Double = 0.0,
        val voteCount: Int = 0,
        val tmdbId: Int = 0
    )

    /** Nombre de titres du classement. */
    const val LIMIT = 100

    /** Durée de validité du classement avant de le redemander au site. */
    const val TTL_MS = 6 * 60 * 60 * 1000L

    /** Sept pages de quinze titres : de quoi remplir un top 100. */
    private const val PAGES = 7

    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

    /**
     * Sources de classement par type, dans l'ordre de priorité : d'abord les
     * titres récents (à l'affiche / top de la semaine), puis les meilleurs de
     * tous les temps pour élargir la couverture et maximiser les correspondances
     * avec le catalogue de l'abonnement.
     */
    private fun sourceUrls(kind: String): List<String> = when (kind) {
        VodItem.KIND_SERIES -> listOf(
            "https://www.allocine.fr/series/top/",
            "https://www.allocine.fr/series/meilleures/"
        )
        else -> listOf(
            "https://www.allocine.fr/film/aucinema/top/",
            "https://www.allocine.fr/film/meilleurs/"
        )
    }

    private fun url(base: String, page: Int): String =
        if (page <= 1) base else "$base?page=$page"

    /** Titre + lien de la fiche, dans la liste paginée. */
    private val LINKED_TITLE =
        Regex("<h2 class=\\\"meta-title\\\">\\s*<a class=\\\"meta-title-link\\\" href=\\\"([^\\\"]*)\\\"[^>]*>\\s*([^<]+?)\\s*</a>")

    /** Titre original affiché sur la fiche de détail. */
    private val ORIGINAL_TITLE =
        Regex("Titre original\\s*</span>\\s*<span class=\\\"dark-grey\\\">([^<]+)</span>")

    /** Entités HTML des titres (apostrophe, esperluette, espace insécable…). */
    private val ENTITY = Regex("&(?:#(\\d+)|amp|quot|apos|lt|gt|nbsp|#x27);")

    private val PARENS = Regex("\\([^)]*\\)")
    private val TAGS = Regex(
        "(?i)\\b(vf|vff|vfq|vostfr|vosta|french|fran[cç]ais|multi|4k|uhd|fhd|hd|sd|hevc|h265)\\b"
    )
    private val YEARS = Regex("\\b(19|20)\\d{2}\\b")
    private val SEPARATORS = Regex("\\s+[-–—]\\s+.*$")
    private val COLON_SPLIT = Regex("\\s*[:：]\\s*")

    /** Articles à retirer en tête ou après une virgule, en français et en anglais. */
    private val ARTICLE_WORDS = setOf(
        "le", "la", "les", "l", "un", "une", "du", "de", "des", "au", "aux",
        "the", "a", "an"
    )

    /** Titres du classement, dans l'ordre du site (1er = tête de classement).
     *  Contient le titre français affiché ET, quand il diffère, le titre
     *  original récupéré sur la fiche de détail. */
    fun fetch(client: OkHttpClient, kind: String): List<String> {
        val entries = LinkedHashMap<String, String>() // titre VF -> href de la fiche
        for (base in sourceUrls(kind)) {
            if (entries.size >= LIMIT) break
            for (page in 1..PAGES) {
                if (entries.size >= LIMIT) break
                val html = runCatching { get(client, url(base, page)) }.getOrNull() ?: break
                val found = LINKED_TITLE.findAll(html)
                    .map { it.groupValues[2].trim() to it.groupValues[1].trim() }
                    .filter { (title, _) -> title.isNotBlank() }
                    .toList()
                if (found.isEmpty()) break
                for ((title, href) in found) {
                    if (entries.size >= LIMIT) break
                    val decoded = decode(title)
                    if (!entries.containsKey(decoded)) entries[decoded] = href
                }
            }
        }
        if (entries.isEmpty()) return emptyList()

        // Récupération des titres originaux en parallèle (fiche de détail).
        val originals = fetchOriginals(client, entries)

        val out = LinkedHashSet<String>()
        for (title in entries.keys) {
            out.add(title)
            val orig = originals[title]
            if (!orig.isNullOrBlank() && !orig.equals(title, ignoreCase = true)) {
                out.add(orig)
            }
        }
        return out.toList()
    }

    /** Récupère le titre original de chaque fiche, en parallèle borné. */
    private fun fetchOriginals(
        client: OkHttpClient,
        entries: Map<String, String>
    ): Map<String, String?> {
        val result = ConcurrentHashMap<String, String?>()
        val executor = Executors.newFixedThreadPool(6)
        val futures = entries.map { (title, href) ->
            executor.submit {
                result[title] = runCatching {
                    if (href.isBlank()) return@runCatching null
                    val html = get(client, "https://www.allocine.fr$href")
                    ORIGINAL_TITLE.find(html)?.groupValues?.get(1)?.let { decode(it.trim()) }
                }.getOrNull()
            }
        }
        val deadline = System.currentTimeMillis() + 90_000L
        for (f in futures) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) {
                f.cancel(true)
                continue
            }
            runCatching { f.get(remaining, TimeUnit.MILLISECONDS) }
        }
        executor.shutdownNow()
        return result
    }

    /** Retire un article initial ou final (« , Le », « L'… »). */
    private fun stripArticle(text: String): String {
        var t = text.trim()
        // article contracté en tête : « L'Affaire », « L’Affaire »
        t = t.replace(Regex("^(?i)l['’]\\s*"), "")
        // article après une virgule en fin de titre : « Matrix, The »
        val suffix = Regex(",\\s*(" + ARTICLE_WORDS.joinToString("|") + ")\\s*$", RegexOption.IGNORE_CASE)
        t = suffix.replace(t, "")
        // article en tête : « Le Matrix », « The Matrix »
        val prefix = Regex("^(" + ARTICLE_WORDS.joinToString("|") + ")\\s+", RegexOption.IGNORE_CASE)
        t = prefix.replace(t, "")
        return t.trim()
    }

    /** Mots courants retirés pour une clé « allégée » (variant supplémentaire). */
    private val STOP_WORDS = setOf(
        "le", "la", "les", "l", "un", "une", "du", "de", "des", "au", "aux", "et",
        "ou", "a", "d", "the", "an", "of", "and", "or", "to", "in", "on", "at",
        "for", "with", "by", "from", "part", "episode", "season", "vol", "volume",
        "chapter", "movie", "film", "series", "vs", "versus"
    )

    /** Harmonise les connecteurs (& / and / vs / versus) pour une même clé. */
    private fun normalizeConnectives(text: String): String =
        text.replace("&", " and ")
            .replace(Regex("(?i)\\bversus\\b"), " vs ")

    /** Retire les mots courants d'un titre pour une clé « allégée ». */
    private fun stripStopWords(text: String): String =
        text.split(Regex("\\s+"))
            .filter { token ->
                token.isNotBlank() &&
                    normalizeName(token) !in STOP_WORDS &&
                    token.lowercase().trim(',', '.', ':', '-', '–', '—', '(', ')') !in STOP_WORDS
            }
            .joinToString(" ")

    /** Conversion chiffre romain -> arabe (null si ce n'est pas un romain valide). */
    private fun romanToInt(s: String): Int? {
        val map = mapOf('I' to 1, 'V' to 5, 'X' to 10, 'L' to 50, 'C' to 100, 'D' to 500, 'M' to 1000)
        var total = 0
        var prev = 0
        for (ch in s.uppercase().reversed()) {
            val v = map[ch] ?: return null
            if (v < prev) total -= v else total += v
            prev = v
        }
        if (total <= 0 || intToRoman(total) != s.uppercase()) return null
        return total
    }

    /** Conversion arabe -> chiffre romain (1..50). */
    private fun intToRoman(n: Int): String {
        val vals = listOf(
            1000 to "M", 900 to "CM", 500 to "D", 400 to "CD", 100 to "C",
            90 to "XC", 50 to "L", 40 to "XL", 10 to "X", 9 to "IX", 5 to "V",
            4 to "IV", 1 to "I"
        )
        var x = n
        val sb = StringBuilder()
        for ((v, r) in vals) while (x >= v) {
            sb.append(r)
            x -= v
        }
        return sb.toString()
    }

    /** Variantes d'un texte avec chiffres romains <-> arabes. */
    private fun romanVariants(text: String): List<String> {
        val out = mutableListOf<String>()
        val toArabic = Regex("\\b[IVXLCDM]+\\b", RegexOption.IGNORE_CASE)
            .replace(text) { m ->
                romanToInt(m.value)?.toString() ?: m.value
            }
        if (toArabic != text) out.add(toArabic)
        val toRoman = Regex("\\b(\\d{1,2})\\b").replace(text) { m ->
            val n = m.groupValues[1].toIntOrNull()
            if (n != null && n in 1..50) intToRoman(n) else m.groupValues[1]
        }
        if (toRoman != text) out.add(toRoman)
        return out
    }

    /**
     * Clé de comparaison d'un titre : sans année, sans qualité, sans suffixe
     * après deux-points ni tiret, sans accent ni ponctuation, et sans article
     * initial/final. Elle sert à rapprocher un titre du site d'un titre du
     * portail.
     */
    fun matchKey(name: String?): String {
        var text = normalizeConnectives(name.orEmpty())
        text = PARENS.replace(text, " ")
        text = TAGS.replace(text, " ")
        // On retire les années, mais on les garde si le titre se réduit à rien
        // (titre composé uniquement d'une année, ex. « 1917 »).
        val withoutYears = YEARS.replace(text, " ")
        if (normalizeName(withoutYears).length >= 3) text = withoutYears
        // on garde la partie avant le séparateur principal (sous-titre retiré)
        text = text.substringBefore(':').substringBefore('–').substringBefore('—')
        // tiret simple : on ne coupe que si suivi d'un espace (évite « beau-père »)
        text = text.replace(Regex("\\s+-\\s+.*$"), " ")
        text = stripArticle(text)
        return normalizeName(text)
    }

    /**
     * Ensemble de clés candidates pour un titre, pour multiplier les chances
     * de correspondance (article, sous-titre conservé, titre complet…).
     * Des variantes supplémentaires sont générées pour les catalogues dont les
     * noms de VOD sont en anglais uniquement (connecteurs harmonisés, mots
     * courants retirés, chiffres romains <-> arabes, premiers mots…).
     */
    fun keys(name: String?): Set<String> {
        val result = LinkedHashSet<String>()
        val base = name.orEmpty()
        val cleaned = TAGS.replace(PARENS.replace(base, " "), " ")
        val connected = normalizeConnectives(cleaned)
        val noYears = YEARS.replace(connected, " ")

        val textVariants = LinkedHashSet<String>()
        textVariants.add(connected)
        textVariants.add(noYears)
        textVariants.addAll(romanVariants(connected))
        textVariants.addAll(romanVariants(noYears))

        for (text in textVariants) {
            val ny = YEARS.replace(text, " ")
            val usable = if (normalizeName(ny).length >= 3) ny else text
            // 1. clé principale (sans sous-titre, sans article)
            result.add(matchKey(usable))
            // 2. titre complet nettoyé (avec sous-titre), sans article
            result.add(normalizeName(stripArticle(usable)))
            // 3. titre complet nettoyé (avec article conservé)
            result.add(normalizeName(usable))
            // 4. chaque partie séparée par « : » ou « - »
            for (part in COLON_SPLIT.split(usable)) {
                val p = stripArticle(part.trim())
                if (p.isNotBlank()) result.add(normalizeName(p))
            }
            for (part in usable.split(Regex("\\s+-\\s+"))) {
                val p = stripArticle(part.trim())
                if (p.isNotBlank()) result.add(normalizeName(p))
            }
            // 5. clé allégée (mots courants retirés)
            val stripped = stripStopWords(usable)
            if (stripped.isNotBlank()) {
                result.add(normalizeName(stripped))
                result.add(normalizeName(stripArticle(stripped)))
            }
            // 6. premiers mots significatifs (aide aux titres longs tronqués)
            val words = usable.trim().split(Regex("\\s+"))
            if (words.size >= 2) {
                result.add(normalizeName(words.take(3).joinToString(" ")))
                result.add(normalizeName(stripStopWords(words.take(4).joinToString(" "))))
            }
        }
        result.remove("")
        return result.filter { it.length >= 3 }.toSet()
    }

    /** Distance de Levenshtein, pour le repli approximatif. */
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

    /**
     * Titres du catalogue dans l'ordre du classement. Les titres du site absents
     * de l'abonnement sont simplement ignorés ; la liste peut donc être courte.
     *
     * Correspondance renforcée : clé exacte (plusieurs variantes), puis repli
     * approximatif par distance d'édition pour les titres proches.
     */
    fun ranked(pool: List<VodItem>, entries: List<ChartEntry>, limit: Int = LIMIT): List<VodItem> {
        if (entries.isEmpty() || pool.isEmpty()) return emptyList()

        val byKey = HashMap<String, MutableList<VodItem>>()
        for (item in pool) {
            for (key in keys(item.name)) {
                byKey.getOrPut(key) { ArrayList() }.add(item)
            }
        }

        val out = ArrayList<VodItem>(limit)
        val usedIds = HashSet<String>()
        val usedTitles = HashSet<String>()

        for (entry in entries) {
            if (out.size >= limit) break
            val candidates = LinkedHashSet<VodItem>()
            val entryKeys = LinkedHashSet<String>()
            entryKeys.addAll(keys(entry.title))
            if (entry.originalTitle.isNotBlank()) entryKeys.addAll(keys(entry.originalTitle))
            for (key in entryKeys) byKey[key]?.let { candidates.addAll(it) }

            val currentYear = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)
            var best: VodItem? = null
            var bestScore = Double.NEGATIVE_INFINITY
            for (item in candidates) {
                if (item.id in usedIds) continue
                val tKey = matchKey(item.name)
                if (tKey in usedTitles) continue
                val itemYear = item.year?.filter { it.isDigit() }?.take(4)?.toIntOrNull() ?: 0
                if (entry.year > 0 && itemYear > 0 && kotlin.math.abs(entry.year - itemYear) > 1) continue
                if (entry.year == 0 && itemYear > 0 && itemYear < currentYear - 2) continue
                val rating = item.rating?.replace(',', '.')?.toDoubleOrNull() ?: 0.0
                val score = rating + (if (entry.year > 0 && itemYear == entry.year) 1.0 else 0.0)
                if (best == null || score > bestScore) {
                    bestScore = score
                    best = item
                }
            }

            if (best == null) {
                val tKey = matchKey(entry.title).ifBlank { normalizeName(stripStopWords(entry.title)) }
                if (tKey.length >= 4) {
                    var bestDist = Int.MAX_VALUE
                    var bestItem: VodItem? = null
                    for (item in pool) {
                        if (item.id in usedIds) continue
                        val iKey = matchKey(item.name).ifBlank { normalizeName(stripStopWords(item.name.orEmpty())) }
                        if (iKey.length < 4) continue
                        if (tKey.firstOrNull() != iKey.firstOrNull()) continue
                        if (kotlin.math.abs(tKey.length - iKey.length) > 4) continue
                        val itemYear = item.year?.filter { it.isDigit() }?.take(4)?.toIntOrNull() ?: 0
                        if (entry.year > 0 && itemYear > 0 && kotlin.math.abs(entry.year - itemYear) > 1) continue
                        if (entry.year == 0 && itemYear > 0 && itemYear < currentYear - 2) continue
                        val dist = levenshtein(tKey, iKey)
                        val threshold = when {
                            tKey.length >= 15 -> 2
                            tKey.length >= 10 -> 1
                            else -> 1
                        }
                        if (dist <= threshold && dist < bestDist) {
                            bestDist = dist
                            bestItem = item
                        }
                    }
                    best = bestItem
                }
            }

            if (best != null) {
                usedIds.add(best.id)
                usedTitles.add(matchKey(best.name))
                out.add(best)
                if (out.size >= limit) return out
            }
        }

        return out.take(limit)
    }

    private fun get(client: OkHttpClient, url: String): String {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept-Language", "fr-FR,fr;q=0.9")
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) error("HTTP ${response.code}")
            return response.body?.string() ?: error("Réponse vide")
        }
    }

    private fun decode(raw: String): String = ENTITY.replace(raw) { match ->
        when {
            match.groupValues[1].isNotEmpty() ->
                match.groupValues[1].toIntOrNull()?.toChar()?.toString() ?: match.value
            match.value == "&amp;" -> "&"
            match.value == "&quot;" -> "\""
            match.value == "&apos;" || match.value == "&#x27;" -> "'"
            match.value == "&lt;" -> "<"
            match.value == "&gt;" -> ">"
            else -> " "
        }
    }
}
