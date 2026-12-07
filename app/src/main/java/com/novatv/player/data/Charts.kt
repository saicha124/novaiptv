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
 * Le portail IPTV ne publie pas ce classement : on récupère l'ordre du site,
 * puis on ne garde que les titres réellement présents dans l'abonnement.
 *
 * Pour maximiser les correspondances avec le catalogue (qui peut utiliser le
 * titre original plutôt que le titre français, ou ranger l'article en fin de
 * titre, ou conserver un sous-titre que le site découpe), on récupère aussi
 * le titre original de chaque fiche et on calcule plusieurs variantes de clé.
 */
object Charts {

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

    /**
     * Clé de comparaison d'un titre : sans année, sans qualité, sans suffixe
     * après deux-points ni tiret, sans accent ni ponctuation, et sans article
     * initial/final. Elle sert à rapprocher un titre du site d'un titre du
     * portail.
     */
    fun matchKey(name: String?): String {
        var text = name.orEmpty()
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
     */
    fun keys(name: String?): Set<String> {
        val result = LinkedHashSet<String>()
        val base = name.orEmpty()
        val cleaned = TAGS.replace(PARENS.replace(base, " "), " ")
        val noYears = YEARS.replace(cleaned, " ")
        // 1. clé principale (sans sous-titre, sans article)
        result.add(matchKey(base))
        // 2. titre complet nettoyé (avec sous-titre), sans article
        result.add(normalizeName(stripArticle(noYears)))
        // 3. titre complet nettoyé (avec article conservé)
        result.add(normalizeName(noYears))
        // 4. chaque partie séparée par « : » ou « - »
        for (part in COLON_SPLIT.split(noYears)) {
            val p = stripArticle(part.trim())
            if (p.isNotBlank()) result.add(normalizeName(p))
        }
        for (part in noYears.split(Regex("\\s+-\\s+"))) {
            val p = stripArticle(part.trim())
            if (p.isNotBlank()) result.add(normalizeName(p))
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
    fun ranked(pool: List<VodItem>, chart: List<String>, limit: Int = LIMIT): List<VodItem> {
        if (chart.isEmpty() || pool.isEmpty()) return emptyList()

        // Index des items par toutes leurs clés candidates.
        val byKey = HashMap<String, MutableList<VodItem>>()
        for (item in pool) {
            for (key in keys(item.name)) {
                byKey.getOrPut(key) { ArrayList() }.add(item)
            }
        }

        val out = ArrayList<VodItem>(limit)
        val seen = HashSet<String>()

        // Passe 1 : correspondance exacte sur l'une des variantes.
        for (title in chart) {
            val hits = ArrayList<VodItem>()
            for (key in keys(title)) {
                byKey[key]?.let { hits.addAll(it) }
            }
            for (item in hits) {
                if (!seen.add(item.id)) continue
                out.add(item)
                if (out.size >= limit) return out
            }
        }

        // Passe 2 : repli approximatif pour les titres du classement non trouvés.
        // On ne tente que s'il reste de la place et des items non utilisés.
        if (out.size < limit) {
            val usedIds = seen.toMutableSet()
            // On tente le fuzzy pour chaque titre restant, dans l'ordre du classement.
            for (title in chart) {
                if (out.size >= limit) break
                // sauter si déjà matché exactement (heuristique : titre dont une variante existe)
                if (keys(title).any { byKey.containsKey(it) }) {
                    // déjà tenté en passe 1 ; on ne refait pas le fuzzy pour éviter les doublons
                    continue
                }
                val tKey = matchKey(title)
                if (tKey.length < 3) continue
                // chercher l'item le plus proche non utilisé
                var best: VodItem? = null
                var bestDist = Int.MAX_VALUE
                for (item in pool) {
                    if (item.id in usedIds) continue
                    val iKey = matchKey(item.name)
                    if (iKey.length < 3) continue
                    val dist = levenshtein(tKey, iKey)
                    // Repli conservateur : une seule correction pour les titres
                    // courts, deux pour les longs, et seulement si la première
                    // lettre coïncide (évite les faux positifs).
                    val threshold = if (tKey.length >= 12) 2 else 1
                    if (dist <= threshold && dist < bestDist &&
                        tKey.firstOrNull() == iKey.firstOrNull() && tKey.length >= 6) {
                        bestDist = dist
                        best = item
                    }
                }
                if (best != null) {
                    usedIds.add(best.id)
                    out.add(best)
                }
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
