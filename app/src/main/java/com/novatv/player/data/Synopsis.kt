package com.novatv.player.data

import com.google.gson.JsonParser
import com.novatv.player.util.normalizeName
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Description de secours quand le portail IPTV n'envoie aucun résumé.
 *
 * Beaucoup de portails remplissent la fiche d'un film sans le champ
 * description (ou y écrivent « N/A ») : la fiche et le bandeau restaient alors
 * muets. Le résumé est lu sans clé ni compte, dans cet ordre :
 *
 * 1. IMDb (recherche publique puis page « plotsummary ») : le catalogue le
 *    plus large, y compris les films récents et les séries ;
 * 2. Wikipédia en français, pour les films absents d'IMDb ou quand IMDb ne
 *    répond pas (défi anti-robot, réseau coupé).
 *
 * Rien n'est inventé : sans correspondance de titre crédible, la fonction
 * rend une chaîne vide.
 */
object Synopsis {

    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

    private const val API = "https://fr.wikipedia.org/w/api.php"

    /** Recherche publique d'IMDb : titre, année, identifiant `tt…`, sans clé. */
    private const val SUGGEST = "https://v2.sg.media-imdb.com/suggestion/x/"
    private const val TITLE_PAGE = "https://www.imdb.com/title/"

    /** Résumé dans la page « plotsummary » d'IMDb (JSON intégré). */
    private val IMDB_PLOT = Regex(
        "\"plotText\"\\s*:\\s*\\{\\s*\"plainText\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\""
    )
    /** Repli : la description du bloc JSON-LD de la page du film. */
    private val IMDB_DESCRIPTION = Regex(
        "\"description\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\""
    )
    /** Défi anti-robot d'IMDb (Amazon WAF) : la page ne contient aucun film. */
    private val IMDB_CHALLENGE = Regex("awsWafCookieDomainList|gokuProps")
    private val ESCAPED = Regex("\\\\u([0-9a-fA-F]{4})|\\\\(.)")
    private val HTML_TAG = Regex("<[^>]*>")

    /** Résultats déjà obtenus, y compris les échecs (valeur vide). */
    private val memory = ConcurrentHashMap<String, String>()

    /**
     * Le client du catalogue attend jusqu'à trois minutes un portail lent : trop
     * long pour une simple recherche de résumé, qui doit rendre la main vite
     * quand IMDb est bloqué et passer à Wikipédia. Pool et DNS sont partagés.
     */
    @Volatile
    private var quickClient: OkHttpClient? = null

    @Volatile
    private var quickOwner: OkHttpClient? = null

    private fun quick(client: OkHttpClient): OkHttpClient {
        val cached = quickClient
        if (cached != null && quickOwner === client) return cached
        val built = client.newBuilder()
            .callTimeout(12, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(12, java.util.concurrent.TimeUnit.SECONDS)
            .build()
        quickOwner = client
        quickClient = built
        return built
    }

    /** Code d'origine du portail : [TN], |FR|, (DZ). */
    private val ORIGIN = Regex("(?i)[\\[(|]([a-z]{2,3})[\\])|]")
    /** Étiquettes de langue et de qualité ajoutées au titre. */
    private val TAGS = Regex(
        "(?i)\\b(vf|vff|vfq|vostfr|vosta|french|fran[cç]ais|multi|4k|uhd|fhd|hd|sd|hdr|" +
            "hevc|h265|x265|bluray|web-?dl|dvdrip)\\b"
    )
    private val YEARS = Regex("\\b(19|20)\\d{2}\\b")
    private val PARENS = Regex("\\([^)]*\\)")
    private val SYNONYM_SECTION =
        Regex("(?im)^=+\\s*(synopsis|intrigue|résumé|resume|histoire)\\s*=+$")
    private val ANY_HEADING = Regex("(?m)^=+\\s*[^=\\n]+\\s*=+$")

    fun key(name: String, year: Int): String = "$name|$year"

    /** Résumé déjà connu sur l'appareil (chaîne vide quand il n'y en a pas). */
    fun cached(name: String, year: Int): String = memory[key(name, year)].orEmpty()

    /** Titre débarrassé du code d'origine, de l'année et des étiquettes. */
    fun cleanTitle(name: String): String {
        var text = ORIGIN.replace(name, " ")
        text = PARENS.replace(text, " ")
        text = TAGS.replace(text, " ")
        text = YEARS.replace(text, " ")
        text = text.replace(Regex("[|\\[\\]{}_*]"), " ")
        text = text.replace(Regex("\\s+"), " ").trim()
        return text.trim('-', ':', '·', '.', ',', ' ')
    }

    /**
     * Résumé du film ou de la série [name] (année [year] quand elle est
     * connue). Bloquant : à appeler depuis un dispatcher IO.
     */
    fun fetch(client: OkHttpClient, name: String, year: Int): String {
        val key = key(name, year)
        memory[key]?.let { return it }
        val title = cleanTitle(name)
        if (title.length < 2) {
            memory[key] = ""
            return ""
        }
        // IMDb d'abord ; Wikipédia prend le relais quand IMDb ne donne rien.
        val net = quick(client)
        var plot = runCatching { imdbPlot(net, title, year) }.getOrNull().orEmpty()
        if (plot.isBlank()) {
            val page = runCatching { pageFor(net, title, year) }.getOrNull()
            plot = page?.let { runCatching { plotOf(net, it) }.getOrNull() }.orEmpty()
        }
        if (memory.size > 400) memory.clear()
        memory[key] = plot
        return plot
    }

    /**
     * Résumé lu sur IMDb : recherche du titre exact, puis page « plotsummary ».
     * Une chaîne vide signifie « IMDb n'a rien donné », et Wikipédia est alors
     * interrogé par [fetch].
     */
    private fun imdbPlot(client: OkHttpClient, title: String, year: Int): String {
        val id = imdbId(client, title, year) ?: return ""
        val html = get(client, "$TITLE_PAGE$id/plotsummary/")
        // Défi anti-robot : aucun résumé à lire sur cette réponse.
        if (html.length < 2000 || IMDB_CHALLENGE.containsMatchIn(html)) return ""
        return plotFromImdb(html).ifEmpty {
            runCatching { plotFromImdb(get(client, "$TITLE_PAGE$id/")) }.getOrDefault("")
        }
    }

    /** Identifiant IMDb du film le plus proche du titre, ou null. */
    private fun imdbId(client: OkHttpClient, title: String, year: Int): String? {
        val query = if (year > 0) "$title $year" else title
        val url = SUGGEST + java.net.URLEncoder.encode(query, "UTF-8")
        val json = JsonParser.parseString(get(client, url)).asJsonObject
        val results = json.getAsJsonArray("d") ?: return null
        val target = normalizeName(title)
        var best: String? = null
        var bestScore = 0
        for (element in results) {
            if (!element.isJsonObject) continue
            val entry = element.asJsonObject
            val id = runCatching { entry.get("id").asString }.getOrNull().orEmpty()
            val label = runCatching { entry.get("l").asString }.getOrNull().orEmpty()
            if (!id.startsWith("tt") || label.isBlank()) continue
            val base = normalizeName(label)
            var score = when {
                base == target -> 100
                target.length >= 4 && (base.startsWith(target) || target.startsWith(base)) -> 60
                else -> 0
            }
            // Une personne ou une société ne porte pas le résumé du film.
            val isTitle = runCatching { entry.get("q").asString }.getOrNull()
                ?.lowercase(Locale.ROOT)
                ?.let { it.contains("feature") || it.contains("tv") || it.contains("video") }
                ?: false
            if (!isTitle) score = 0
            val found = runCatching { entry.get("y").asInt }.getOrNull() ?: 0
            if (year > 0 && found == year) score += 5
            if (score > bestScore) {
                bestScore = score
                best = id
            }
        }
        return if (bestScore >= 60) best else null
    }

    /** Texte de la page IMDb : résumé intégré, sinon description JSON-LD. */
    private fun plotFromImdb(html: String): String {
        val match = IMDB_PLOT.find(html) ?: IMDB_DESCRIPTION.find(html) ?: return ""
        if (match.groupValues.size < 2) return ""
        val text = unescape(match.groupValues[1]).trim()
        if (text.length < 40) return ""
        return shorten(text, 700)
    }

    /** Décode les séquences d'un texte JSON et retire les balises HTML. */
    private fun unescape(raw: String): String {
        val decoded = ESCAPED.replace(raw) { found ->
            val hex = found.groupValues[1]
            if (hex.length == 4) {
                runCatching { hex.toInt(16).toChar().toString() }.getOrDefault(" ")
            } else {
                when (found.groupValues[2]) {
                    "n", "r", "t" -> " "
                    else -> found.groupValues[2]
                }
            }
        }
        return HTML_TAG.replace(decoded, " ").replace(Regex("\\s+"), " ").trim()
    }

    /** Page Wikipédia la plus proche du titre, ou null. */
    private fun pageFor(client: OkHttpClient, title: String, year: Int): String? {
        val query = if (year > 0) "$title film $year" else "$title film"
        val url = "$API?action=query&format=json&list=search&srlimit=8" +
            "&srsearch=" + java.net.URLEncoder.encode(query, "UTF-8")
        val json = JsonParser.parseString(get(client, url)).asJsonObject
        val results = json.getAsJsonObject("query")
            ?.getAsJsonArray("search")
            ?.mapNotNull { element ->
                runCatching { element.asJsonObject.get("title").asString }.getOrNull()
            }
            .orEmpty()
        return bestMatch(results, title, year)
    }

    /** Page qui parle bien du même film : titre proche et article de film. */
    private fun bestMatch(results: List<String>, title: String, year: Int): String? {
        val target = normalizeName(title)
        var best: String? = null
        var bestScore = 0
        for (candidate in results) {
            val base = normalizeName(candidate.substringBefore("(").trim())
            if (base.isEmpty()) continue
            var score = when {
                base == target -> 100
                target.length >= 4 && (base.startsWith(target) || target.startsWith(base)) -> 60
                else -> 0
            }
            if (candidate.contains("film", true) || candidate.contains("série", true)) score += 10
            if (year > 0 && candidate.contains(year.toString())) score += 5
            if (score > bestScore) {
                bestScore = score
                best = candidate
            }
        }
        return if (bestScore >= 10) best else null
    }

    /** Texte de la page, puis sa partie « Synopsis » ou son introduction. */
    private fun plotOf(client: OkHttpClient, page: String): String {
        val url = "$API?action=query&format=json&prop=extracts&explaintext=1&redirects=1" +
            "&titles=" + java.net.URLEncoder.encode(page, "UTF-8")
        val json = JsonParser.parseString(get(client, url)).asJsonObject
        val pages = json.getAsJsonObject("query")?.getAsJsonObject("pages") ?: return ""
        val extract = pages.entrySet()
            .firstOrNull()
            ?.value
            ?.takeIf { it.isJsonObject }
            ?.asJsonObject
            ?.get("extract")
            ?.let { runCatching { it.asString }.getOrNull() }
            .orEmpty()
        if (extract.isBlank()) return ""
        // Un article qui ne parle pas de film ne donne pas de résumé de film.
        if (!Regex("(?i)\\bfilm\\b|\\bsérie\\b|\\btéléfilm\\b").containsMatchIn(extract)) return ""
        return synopsisOf(extract)
    }

    /** Section « Synopsis » si elle existe, sinon le premier paragraphe. */
    private fun synopsisOf(extract: String): String {
        val text = extract.replace("\r", "").trim()
        val section = SYNONYM_SECTION.find(text)
        val body = if (section != null) {
            val after = text.substring(section.range.last + 1)
            val next = ANY_HEADING.find(after)
            if (next != null) after.substring(0, next.range.first) else after
        } else {
            val first = ANY_HEADING.find(text)
            if (first != null) text.substring(0, first.range.first) else text
        }
        val cleaned = body.trim()
        if (cleaned.length < 40) return ""
        return shorten(cleaned, 700)
    }

    /** Texte sur une seule ligne, coupé sur une fin de phrase quand c'est possible. */
    private fun shorten(text: String, max: Int): String {
        val flat = text.replace(Regex("[ \\t]+"), " ")
            .replace(Regex("\\n+"), " ")
            .trim()
        if (flat.length <= max) return flat
        val cut = flat.substring(0, max)
        val stop = cut.indexOfLast { it == '.' || it == '!' || it == '?' }
        val end = if (stop > max / 2) cut.substring(0, stop + 1) else cut
        return end.trim() + "…"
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
}
