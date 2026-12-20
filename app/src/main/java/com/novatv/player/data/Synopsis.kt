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

    /** Adresse du worker qui lit TMDB avec la clé côté serveur. */
    private const val WORKER_BASE =
        "https://novatv-telechargement-zo7mrp.freebuff.site"

    /** Métadonnées récupérées depuis TMDB via le worker. */
    data class Remote(
        val plot: String = "",
        val source: String = "",
        val french: Boolean = false,
        val poster: String = "",
        val backdrop: String = "",
        val genres: List<String> = emptyList(),
        val duration: String = "",
        val rating: String = "",
        val cast: List<String> = emptyList(),
        val director: String = "",
        val year: Int = 0
    ) {
        val hasPlot: Boolean get() = plot.isNotBlank()
    }

    /** Film candidat renvoyé par le worker /discover (TMDB). */
    data class DiscoverMovie(
        val tmdbId: Int = 0,
        val title: String = "",
        val originalTitle: String = "",
        val originalLanguage: String = "",
        val overview: String = "",
        val releaseDate: String = "",
        val poster: String = "",
        val backdrop: String = "",
        val popularity: Double = 0.0,
        val voteAverage: Double = 0.0,
        val voteCount: Int = 0,
        val genreIds: List<Int> = emptyList(),
        val french: Boolean = true
    ) {
        val year: Int get() = releaseDate.take(4).toIntOrNull() ?: 0
    }

    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

    private const val API = "https://fr.wikipedia.org/w/api.php"

    /** Recherche publique d'IMDb : titre, année, identifiant `tt…`, sans clé. */
    private const val SUGGEST = "https://v2.sg.media-imdb.com/suggestion/x/"
    private const val TITLE_PAGE = "https://www.imdb.com/title/"
    /** Site IMDb en français : certains résumés y sont traduits. */
    private const val FRENCH_TITLE_PAGE = "https://www.imdb.com/fr/title/"

    /** Lettres accentuées du français et mots outils les plus courants. */
    private val FRENCH_CHARS = Regex("[àâçéèêëîïôûùüÿœæ]", RegexOption.IGNORE_CASE)
    private val FRENCH_WORDS = Regex(
        "(?i)\\b(le|la|les|un|une|des|du|de|et|en|dans|pour|avec|qui|que|son|sa|ses|est|" +
            "sur|par|au|aux|ce|cette|il|elle|ils|elles|plus|mais|après|entre|dont|alors|"
            + "lorsque|jusqu|tout|tous|toute|sans|vers|chez|comme)\\b"
    )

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

    /** D'où vient le texte affiché. */
    enum class Source { NONE, IMDB, WIKIPEDIA }

    /**
     * Résumé trouvé, avec son origine : l'écran peut ainsi dire d'où vient le
     * texte, et prévenir quand il est resté en anglais.
     */
    data class Text(
        val text: String = "",
        val source: Source = Source.NONE,
        val french: Boolean = false
    ) {
        /** Étiquette courte de l'origine, vide quand il n'y a pas de texte. */
        val label: String
            get() = when {
                text.isBlank() || source == Source.NONE -> ""
                source == Source.IMDB -> if (french) "IMDb en français" else "IMDb en anglais"
                else -> "Wikipédia en français"
            }
    }

    /** Résultats déjà obtenus, y compris les échecs (valeur vide). */
    private val memory = ConcurrentHashMap<String, Text>()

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

    /**
     * Lit TMDB via le worker (clé côté serveur). Renvoie null si le worker ne
     * répond pas ou n'a pas de clé : l'app retombe alors sur IMDb et
     * Wikipédia, sans rien casser.
     */
    fun fetchRemote(
        client: OkHttpClient,
        name: String,
        year: Int,
        isSeries: Boolean
    ): Remote? {
        val title = cleanTitle(name)
        if (title.length < 2) return null
        val net = quick(client)
        val type = if (isSeries) "tv" else "movie"
        val url = buildString {
            append(WORKER_BASE)
            append("/synopsis?title=")
            append(java.net.URLEncoder.encode(title, "UTF-8"))
            if (year > 0) append("&year=").append(year)
            append("&type=").append(type)
        }
        val body = runCatching { get(net, url) }.getOrNull() ?: return null
        return runCatching {
            val o = org.json.JSONObject(body)
            val plot = o.optString("plot", "").trim()
            if (plot.isBlank()) return null
            Remote(
                plot = plot,
                source = o.optString("source", "TMDB").trim().ifBlank { "TMDB" },
                french = o.optBoolean("french", true),
                poster = o.optString("poster", "").trim(),
                backdrop = o.optString("backdrop", "").trim(),
                genres = o.optJSONArray("genres")?.let { arr ->
                    (0 until arr.length()).mapNotNull { arr.optString(it).trim().takeIf { it.isNotBlank() } }
                } ?: emptyList(),
                duration = o.optString("duration", "").trim(),
                rating = o.optString("rating", "").trim(),
                cast = o.optJSONArray("cast")?.let { arr ->
                    (0 until arr.length()).mapNotNull { arr.optString(it).trim().takeIf { it.isNotBlank() } }
                } ?: emptyList(),
                director = o.optString("director", "").trim(),
                year = o.optInt("year", year)
            )
        }.getOrNull()
    }

    /**
     * Classement TMDB (top films ou top séries du moment), via le worker.
     * Renvoie la liste des titres dans l'ordre du classement, ou vide si le
     * worker ne répond pas ou n'a pas de clé.
     */
    fun fetchTrending(client: OkHttpClient, kind: String): List<Charts.ChartEntry> {
        val type = if (kind == com.novatv.player.model.VodItem.KIND_SERIES) "tv" else "movie"
        val url = "$WORKER_BASE/trending?type=$type"
        val body = runCatching { get(quick(client), url) }.getOrNull() ?: return emptyList()
        return runCatching {
            val o = org.json.JSONObject(body)
            val arr = o.optJSONArray("results") ?: return emptyList()
            val out = ArrayList<Charts.ChartEntry>()
            val seen = HashSet<String>()
            for (i in 0 until arr.length()) {
                val it = arr.getJSONObject(i)
                val t = it.optString("title", "").trim()
                if (t.isBlank()) continue
                val orig = it.optString("original_title", "").trim()
                val year = it.optInt("year", 0)
                val popularity = it.optDouble("popularity", 0.0)
                val voteAverage = it.optDouble("vote_average", 0.0)
                val voteCount = it.optInt("vote_count", 0)
                val tmdbId = it.optInt("tmdbId", it.optInt("id", 0))
                val key = t.lowercase()
                if (key in seen) continue
                seen.add(key)
                out.add(
                    Charts.ChartEntry(
                        title = t,
                        originalTitle = orig,
                        year = year,
                        popularity = popularity,
                        voteAverage = voteAverage,
                        voteCount = voteCount,
                        tmdbId = tmdbId
                    )
                )
            }
            out
        }.getOrDefault(emptyList())
    }

    /**
     * Films ou séries récents et populaires (worker /discover, TMDB), triés
     * par popularité : sorties des 24 derniers mois, note et votes minimum.
     */
    fun fetchDiscover(
        client: OkHttpClient,
        kind: String,
        pages: Int = 3,
        year: Int = 0
    ): List<Charts.ChartEntry> {
        val type = if (kind == com.novatv.player.model.VodItem.KIND_SERIES) "tv" else "movie"
        val yearParam = if (type == "movie" && year > 0) "&year=$year" else ""
        val url = "$WORKER_BASE/discover?type=$type&pages=$pages$yearParam"
        val body = runCatching { get(quick(client), url) }.getOrNull() ?: return emptyList()
        return runCatching {
            val o = org.json.JSONObject(body)
            val arr = o.optJSONArray("results") ?: return emptyList()
            val out = ArrayList<Charts.ChartEntry>()
            val seen = HashSet<String>()
            for (i in 0 until arr.length()) {
                val it = arr.getJSONObject(i)
                val t = it.optString("title", "").trim()
                if (t.isBlank()) continue
                val orig = it.optString("originalTitle", "").trim()
                val key = t.lowercase()
                if (!seen.add(key)) continue
                val year = it.optString("releaseDate", "").take(4).toIntOrNull() ?: 0
                out.add(
                    Charts.ChartEntry(
                        title = t,
                        originalTitle = orig,
                        year = year,
                        popularity = it.optDouble("popularity", 0.0),
                        voteAverage = it.optDouble("voteAverage", 0.0),
                        voteCount = it.optInt("voteCount", 0),
                        tmdbId = it.optInt("tmdbId", 0)
                    )
                )
            }
            out
        }.getOrDefault(emptyList())
    }

    /**
     * Classement IMDb (films / séries les plus populaires du moment), lu via le
     * lecteur Jina (IMDb bloque les requêtes directes). Renvoie la liste des
     * titres dans l'ordre du classement, ou vide si la page ne répond pas.
     */
    fun fetchMoviemeter(client: OkHttpClient, kind: String): List<String> {
        val chartPath = if (kind == com.novatv.player.model.VodItem.KIND_SERIES) "tvmeter" else "moviemeter"
        val url = "https://r.jina.ai/https://www.imdb.com/fr/chart/$chartPath/"
        val body = runCatching { get(quick(client), url) }.getOrNull() ?: return emptyList()
        return runCatching {
            val out = LinkedHashSet<String>()
            for (m in Regex("#### \\[(\\s*[^\\]]+?)\\s*\\]").findAll(body)) {
                val t = m.groupValues[1].trim()
                if (t.isNotBlank()) out.add(t)
                if (out.size >= 100) break
            }
            out.toList()
        }.getOrDefault(emptyList())
    }

    fun key(name: String, year: Int): String = "$name|$year"

    /** Résumé déjà connu sur l'appareil (chaîne vide quand il n'y en a pas). */
    fun cached(name: String, year: Int): String = memory[key(name, year)]?.text.orEmpty()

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
    fun fetch(client: OkHttpClient, name: String, year: Int): String =
        resolve(client, name, year).text

    /**
     * Résumé et son origine. Le texte français passe avant tout : le résumé
     * d'IMDb est souvent en anglais, donc Wikipédia en français le remplace
     * quand il en existe un. Un texte anglais n'est gardé que faute de mieux,
     * et il est alors annoncé comme tel.
     */
    fun resolve(client: OkHttpClient, name: String, year: Int): Text {
        val cacheKey = key(name, year)
        memory[cacheKey]?.let { return it }
        val title = cleanTitle(name)
        var result = Text()
        if (title.length >= 2) {
            val net = quick(client)
            val imdb = runCatching { imdbPlot(net, title, year) }.getOrNull().orEmpty()
            // Wikipédia n'est interrogé que s'il peut apporter mieux : un
            // texte français à la place d'un texte absent ou anglais.
            val skipWiki = imdb.isNotBlank() && looksFrench(imdb)
            val wiki = if (skipWiki) ""
            else runCatching { wikiPlot(net, title, year) }.getOrNull().orEmpty()
            result = when {
                skipWiki -> Text(imdb, Source.IMDB, french = true)
                wiki.isNotBlank() -> Text(wiki, Source.WIKIPEDIA, french = true)
                imdb.isNotBlank() -> Text(imdb, Source.IMDB, french = false)
                else -> Text()
            }
            // Dernier essai : la version française du site IMDb, qui publie
            // parfois un résumé traduit là où la page anglaise n'en a pas.
            if (result.source == Source.IMDB && !result.french) {
                val frenchPage = runCatching {
                    imdbPlot(net, title, year, frenchSite = true)
                }.getOrNull().orEmpty()
                if (frenchPage.isNotBlank() && looksFrench(frenchPage)) {
                    result = Text(frenchPage, Source.IMDB, french = true)
                }
            }
        }
        if (memory.size > 400) memory.clear()
        memory[cacheKey] = result
        return result
    }

    /** Résumé français de Wikipédia, ou une chaîne vide. */
    private fun wikiPlot(client: OkHttpClient, title: String, year: Int): String {
        val page = runCatching { pageFor(client, title, year) }.getOrNull() ?: return ""
        return runCatching { plotOf(client, page) }.getOrNull().orEmpty()
    }

    /**
     * Résumé lu sur IMDb : recherche du titre exact, puis page « plotsummary ».
     * Une chaîne vide signifie « IMDb n'a rien donné », et Wikipédia est alors
     * interrogé par [fetch].
     */
    private fun imdbPlot(
        client: OkHttpClient,
        title: String,
        year: Int,
        frenchSite: Boolean = false
    ): String {
        val id = imdbId(client, title, year) ?: return ""
        val root = if (frenchSite) FRENCH_TITLE_PAGE else TITLE_PAGE
        val html = get(client, "$root$id/plotsummary/")
        // Défi anti-robot : aucun résumé à lire sur cette réponse.
        if (html.length < 2000 || IMDB_CHALLENGE.containsMatchIn(html)) return ""
        return plotFromImdb(html).ifEmpty {
            runCatching { plotFromImdb(get(client, "$root$id/")) }.getOrDefault("")
        }
    }

    /**
     * Vrai quand le texte est écrit en français : mots outils français ou
     * lettres accentuées. Sert seulement à choisir la meilleure source, jamais
     * à rejeter un résumé.
     */
    fun looksFrench(text: String): Boolean {
        if (text.isBlank()) return false
        if (FRENCH_CHARS.findAll(text).take(3).count() >= 3) return true
        val words = FRENCH_WORDS.findAll(text.lowercase(Locale.ROOT))
            .map { it.value }
            .toHashSet()
        return words.size >= 3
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
