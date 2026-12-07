package com.novatv.player.data

import com.novatv.player.model.VodItem
import com.novatv.player.util.normalizeName
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * « Top 100 du moment » lu chez AlloCiné, le site français de référence :
 * « À l'affiche » pour les films du moment et « Top séries » pour les séries.
 * Les deux pages sont publiques et paginées par quinze titres.
 *
 * Le portail IPTV ne publie pas ce classement : on récupère l'ordre du site,
 * puis on ne garde que les titres réellement présents dans l'abonnement.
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

    private fun url(kind: String, page: Int): String = when (kind) {
        VodItem.KIND_SERIES -> "https://www.allocine.fr/series/top/?page=$page"
        else -> "https://www.allocine.fr/film/aucinema/?page=$page"
    }

    /** Titre d'une fiche de la liste, porté par le lien du même nom. */
    private val TITLE =
        Regex("<h2 class=\"meta-title\">\\s*<a class=\"meta-title-link\"[^>]*>\\s*([^<]+?)\\s*</a>")

    /** Entités HTML des titres (apostrophe, esperluette, espace insécable…). */
    private val ENTITY = Regex("&(?:#(\\d+)|amp|quot|apos|lt|gt|nbsp|#x27);")

    private val PARENS = Regex("\\([^)]*\\)")
    private val TAGS = Regex(
        "(?i)\\b(vf|vff|vfq|vostfr|vosta|french|fran[cç]ais|multi|4k|uhd|fhd|hd|sd|hevc|h265)\\b"
    )
    private val YEARS = Regex("\\b(19|20)\\d{2}\\b")
    private val SEPARATORS = Regex("\\s+[-–—]\\s+.*$")

    /** Titres du classement, dans l'ordre du site (1er = tête de classement). */
    fun fetch(client: OkHttpClient, kind: String): List<String> {
        val titles = LinkedHashSet<String>()
        for (page in 1..PAGES) {
            if (titles.size >= LIMIT) break
            val html = runCatching { get(client, url(kind, page)) }.getOrNull() ?: break
            val found = TITLE.findAll(html)
                .map { decode(it.groupValues[1]) }
                .filter { it.isNotBlank() }
                .toList()
            // Page vide ou refusée : le classement s'arrête là.
            if (found.isEmpty()) break
            titles.addAll(found)
        }
        return titles.take(LIMIT)
    }

    /**
     * Clé de comparaison d'un titre : sans année, sans qualité, sans suffixe
     * après deux-points ni tiret, sans accent ni ponctuation. Elle sert à
     * rapprocher un titre du site d'un titre du portail.
     */
    fun matchKey(name: String?): String {
        var text = name.orEmpty()
        text = PARENS.replace(text, " ")
        text = TAGS.replace(text, " ")
        text = YEARS.replace(text, " ")
        text = text.substringBefore(':')
        text = SEPARATORS.replace(text, " ")
        return normalizeName(text)
    }

    /**
     * Titres du catalogue dans l'ordre du classement. Les titres du site absents
     * de l'abonnement sont simplement ignorés ; la liste peut donc être courte.
     */
    fun ranked(pool: List<VodItem>, chart: List<String>, limit: Int = LIMIT): List<VodItem> {
        if (chart.isEmpty() || pool.isEmpty()) return emptyList()
        val byKey = HashMap<String, MutableList<VodItem>>()
        for (item in pool) {
            val key = matchKey(item.name)
            if (key.length < 3) continue
            byKey.getOrPut(key) { ArrayList() }.add(item)
        }
        val out = ArrayList<VodItem>(limit)
        val seen = HashSet<String>()
        for (title in chart) {
            val hits = byKey[matchKey(title)] ?: continue
            for (item in hits) {
                if (!seen.add(item.id)) continue
                out.add(item)
                if (out.size >= limit) return out
            }
        }
        return out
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
