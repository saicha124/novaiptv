package com.novatv.player.data

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.novatv.player.model.Channel
import com.novatv.player.model.Program
import com.novatv.player.model.VodCategory
import com.novatv.player.model.VodDetails
import com.novatv.player.model.VodEpisode
import com.novatv.player.model.VodItem
import com.novatv.player.model.VodSeason
import com.novatv.player.util.ImageUrls
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * Client minimal pour les portails Stalker / Ministra (authentification par adresse MAC).
 * Le portail est interrogé via `server/load.php` et les flux sont reconstruits avec
 * `play/live.php`, ce qui fonctionne sur la majorité des middlewares MAG.
 */
object Stalker {

    data class Session(
        val loadUrl: String,
        val root: String,
        val mac: String,
        val token: String
    )

    /**
     * Lien de lecture renvoyé par `create_link` : l'URL du fichier et les en-têtes
     * que le portail impose pour ce stockage (`http://…|User-Agent=…`). Sans ces
     * en-têtes, le CDN d'épisodes répond 401 alors que le film passe.
     */
    data class StreamLink(val url: String, val headers: Map<String, String>)

    /**
     * Bilan d'une pagination : `total` titres annoncés, `pages` attendues (0 quand le
     * portail ne les annonce pas) et `pagesRead` réellement lues. Une couverture
     * incomplète ne doit jamais être enregistrée comme une catégorie entière.
     */

    /** User-Agent MAG envoyé au portail, et repris par le lecteur média. */
    const val UA =
        "Mozilla/5.0 (QtEmbedded; U; Linux; C) AppleWebKit/533.3 (KHTML, like Gecko) " +
            "MAG200 stbapp ver: 2 rev: 250 Safari/533.3"
    /** En-tête `X-User-Agent`, également envoyé avec les flux média. */
    const val XUA = "Model: MAG250; Link: WiFi"

    /**
     * Pages de `get_ordered_list` téléchargées en parallèle. OkHttp n'en laisse
     * que 5 partir à la fois sur le même hôte, donc la rafale réelle reste de 5.
     */
    private const val PAGE_WORKERS = 10
    private const val PAGE_ATTEMPTS = 5
    private const val MAX_PAGES = 8000
    /** Pages lues pour l'aperçu de l'accueil (au lieu de la seule première page). */
    private const val MAX_PREVIEW_PAGES = 8

    /** Requêtes parallèles pour interroger `total_items` de chaque catégorie VOD. */
    private const val COUNT_WORKERS = 6

    fun rootOf(portal: String): String {
        var value = portal.trim()
        if (value.isEmpty()) return ""
        if (!value.startsWith("http")) value = "http://$value"
        val scheme = value.substringBefore("://")
        val host = value.substringAfter("://").substringBefore('/')
        return "$scheme://$host"
    }

    /**
     * Points d'entrée possibles du middleware : les anciens portails exposent
     * `portal.php`, les plus récents `server/load.php`. Si l'utilisateur saisit
     * `https://` et que le port 443 est fermé ou muet (cas fréquent sur les
     * portails Stalker), on essaie automatiquement le repli `http://`.
     */
    private fun loadCandidates(portal: String): List<String> {
        var value = portal.trim()
        if (value.isEmpty()) return emptyList()
        if (!value.startsWith("http")) value = "http://$value"
        value = value.substringBefore('?').trimEnd('/')
        val bases = mutableListOf(value)
        if (value.startsWith("https://", ignoreCase = true)) {
            bases.add("http://" + value.substringAfter("://"))
        }
        val out = LinkedHashSet<String>()
        for (base in bases) {
            if (base.endsWith("load.php") || base.endsWith("portal.php")) {
                out.add(base)
                continue
            }
            if (base.endsWith("/c")) {
                out.add("$base/portal.php")
                out.add("$base/server/load.php")
            } else if (base.contains("/stalker_portal")) {
                out.add("$base/c/portal.php")
                out.add("$base/c/server/load.php")
            } else {
                out.add("$base/c/portal.php")
                out.add("$base/c/server/load.php")
                out.add("$base/portal.php")
                out.add("$base/server/load.php")
            }
        }
        return out.toList()
    }

    fun connect(http: OkHttpClient, portal: String, mac: String, preferredLoadUrl: String? = null): Session {
        val base = loadCandidates(portal)
        // L'adresse précédente n'est plus privilégiée : on sonde d'abord les
        // adresses canoniques du portail, puis l'ancienne en dernier recours.
        val candidates = if (preferredLoadUrl.isNullOrBlank()) base
        else (base + listOf(preferredLoadUrl).filter { it !in base })
        if (candidates.isEmpty()) error("Adresse du portail manquante")
        val root = rootOf(portal)
        var reachable = false
        for (load in candidates) {
            val handshake = runCatching {
                js(
                    http,
                    "$load?type=stb&action=handshake&token=&prehash=false&JsHttpRequest=1-xml",
                    null,
                    mac
                )
            }.getOrNull()
            if (handshake == null) continue
            reachable = true
            val token = handshake.str("token")
            if (token.isBlank()) continue
            val session = Session(load, root, mac, token)
            runCatching {
                js(
                    http,
                    "$load?type=stb&action=get_profile&hd=1&stb_type=MAG250" +
                        "&client_type=STB&image_version=218&video_out=hdmi&auth_second_step=0" +
                        "&not_valid_token=0&JsHttpRequest=1-xml",
                    session,
                    mac
                )
            }
            return session
        }
        error(
            if (reachable) {
                "Handshake refusé : vérifiez l'adresse du portail et l'adresse MAC"
            } else {
                "Portail injoignable : vérifiez l'adresse du portail"
            }
        )
    }

    /** Résout l'URL réelle d'une chaîne live via `create_link`. */
    fun liveLink(http: OkHttpClient, session: Session, cmd: String, id: String): StreamLink? {
        val value = cmd.trim().ifBlank { "ffmpeg http://localhost/ch/${id}_" }
        return createLink(http, session, "itv", value)
    }

    /** Résout l'URL réelle d'un film via `create_link` (champ `cmd` du catalogue). */
    fun vodLink(http: OkHttpClient, session: Session, cmd: String): StreamLink? {
        val value = cmd.trim()
        if (value.isEmpty()) return null
        return createLink(http, session, "vod", value)
    }

    /**
     * Retrouve la commande `cmd` d'un film à partir de son identifiant, quand
     * le catalogue ne l'a pas transmise au lecteur. Certains portails renvoient
     * l'objet du film via `get_ordered_list` filtré par `movie_id`.
     */
    fun vodCmd(http: OkHttpClient, session: Session, id: String): String {
        if (id.isBlank()) return ""
        return runCatching {
            val json = js(
                http,
                "${session.loadUrl}?type=vod&action=get_ordered_list&genre=&movie_id=$id" +
                    "&p=1&JsHttpRequest=1-xml",
                session,
                session.mac
            )
            val obj = json?.arr("data")?.objects()?.firstOrNull { candidate ->
                candidate.str("id") == id
            } ?: json?.arr("data")?.objects()?.firstOrNull()
            obj?.str("cmd").orEmpty().trim()
        }.getOrDefault("")
    }

    /**
     * URL d'un épisode : le `cmd` de la saison (base64 côté portail) plus le numéro
     * d'épisode dans `series` donnent chaque fichier. `series` doit rester vide
     * pour un film, sinon le middleware renvoie un lien invalide.
     */
    fun episodeLink(
        http: OkHttpClient,
        session: Session,
        cmd: String,
        number: Int
    ): StreamLink? {
        val value = cmd.trim()
        if (value.isEmpty() || number <= 0) return null
        return createLink(http, session, "vod", value, series = number.toString())
    }

    private fun createLink(
        http: OkHttpClient,
        session: Session,
        type: String,
        cmd: String,
        series: String = ""
    ): StreamLink? {
        val encoded = runCatching { URLEncoder.encode(cmd, "UTF-8") }.getOrNull() ?: return null
        val json = js(
            http,
            "${session.loadUrl}?type=$type&action=create_link&cmd=$encoded" +
                "&series=$series&forced_storage=0&disable_ad=0&download=0&JsHttpRequest=1-xml",
            session,
            session.mac
        ) ?: return null
        val link = json.str("cmd").removePrefix("ffmpeg ").trim()
        // Le portail peut renvoyer un cmd du type `http://…|User-Agent=…` : l'URL
        // seule ne suffit pas, le stockage contrôle parfois l'agent annoncé. On
        // sépare donc les deux et on transmet les en-têtes du portail au lecteur.
        val url = link.substringBefore('|').trim()
        if (!url.startsWith("http")) return null
        // Le portail renvoie parfois une adresse réservée (localhost / 127.0.0.1)
        // quand la session est expirée ou le stockage indisponible : ce n'est pas
        // un vrai flux, on le traite comme un échec pour déclencher un
        // renouvellement de session plutôt que de jouer sur 127.0.0.1:1.
        val host = runCatching { java.net.URL(url).host }.getOrNull().orEmpty()
            .lowercase(java.util.Locale.ROOT)
        if (host == "localhost" || host == "127.0.0.1" || host == "::1" ||
            host == "0.0.0.0" || host.endsWith(".localhost")
        ) return null
        return StreamLink(url, pipeHeaders(link.substringAfter('|', "")))
    }

    /** En-têtes du portail après le `|` d'un lien (`User-Agent=…&Cookie=…`). */
    private fun pipeHeaders(rest: String): Map<String, String> {
        if (rest.isBlank()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        rest.split('|', '&').forEach { part ->
            val name = part.substringBefore('=', "").trim()
            val value = part.substringAfter('=', "").trim()
            if (name.isEmpty() || value.isEmpty()) return@forEach
            when (name.lowercase(Locale.ROOT)) {
                "user-agent" -> out["User-Agent"] = value
                "cookie" -> out["Cookie"] = value
                "referer", "referrer" -> out["Referer"] = value
                "authorization" -> out["Authorization"] = value
                "x-user-agent" -> out["X-User-Agent"] = value
            }
        }
        return out
    }

    fun genres(http: OkHttpClient, session: Session, type: String): Map<String, String> {
        val json = js(
            http,
            "${session.loadUrl}?type=stb&action=get_genres&type=$type&JsHttpRequest=1-xml",
            session,
            session.mac
        ) ?: return emptyMap()
        val out = LinkedHashMap<String, String>()
        json.keySet().forEach { key ->
            val value = json.get(key) ?: return@forEach
            when {
                value.isJsonPrimitive -> out[key] = value.asString
                value.isJsonObject -> out[key] = value.asJsonObject.str("title")
                value.isJsonArray -> value.asJsonArray.objects().forEach { obj ->
                    val id = obj.str("id").ifBlank { key }
                    out[id] = obj.str("title").ifBlank { obj.str("name") }
                }
            }
        }
        return out
    }

    fun channels(
        http: OkHttpClient,
        session: Session,
        onProgress: ((Int, Int) -> Unit)? = null
    ): List<Channel> {
        val genres = runCatching { genres(http, session, "itv") }.getOrDefault(emptyMap())
        val raw = ArrayList<JsonObject>()

        val all = js(
            http,
            "${session.loadUrl}?type=stb&action=get_all_channels&JsHttpRequest=1-xml",
            session,
            session.mac
        )
        all?.arr("data")?.objects()?.let { raw.addAll(it) }

        if (raw.isEmpty()) {
            raw.addAll(fetchOrderedPages(http, session, "itv", onProgress = onProgress))
        }
        if (raw.isEmpty()) error("Aucune chaîne sur ce portail Stalker")

        val output = LinkedHashMap<String, Channel>()
        var number = 1
        raw.forEach { obj ->
            val id = obj.str("id")
            if (id.isEmpty()) return@forEach
            val name = obj.str("name").ifBlank { "Chaîne $id" }
            val cmd = obj.str("cmd")
            val genreId = obj.str("tv_genre_id")
            val logo = obj.firstString("logo", "tv_icon", "icon")
            output[id] = Channel(
                id = "stk:$id",
                name = name,
                url = streamUrl(session, id, cmd),
                logo = absolute(session, logo),
                group = genres[genreId] ?: "Non classé",
                tvgId = id,
                number = number++,
                catchupDays = if (obj.flag("tv_archive") || obj.flag("enable_tv_archive")) {
                    obj.num("tv_archive_duration").toInt().coerceAtLeast(1)
                } else 0,
                xtreamId = id,
                xtreamExt = "m3u8",
                cmd = cmd
            )
        }
        return output.values.toList()
    }

    /**
     * Récupère l'intégralité d'un catalogue paginé. Le middleware annonce `total_items`
     * et `max_page_items` : on en déduit le nombre exact de pages au lieu de s'arrêter
     * à un plafond arbitraire, puis on les demande par paquets de [PAGE_WORKERS] pour
     * qu'un portail de plusieurs milliers de chaînes reste rapide à rafraîchir.
     */
    private fun fetchOrderedPages(
        http: OkHttpClient,
        session: Session,
        type: String,
        genreId: String = "*",
        onProgress: ((Int, Int) -> Unit)? = null,
        sortby: String? = null,
        onFirstPage: ((List<JsonObject>) -> Unit)? = null,
        onCoverage: ((Boolean) -> Unit)? = null,
        onTotal: ((Int) -> Unit)? = null
    ): List<JsonObject> {
        // Le tri est décidé une fois pour tout le catalogue : si le portail le
        // refuse, toutes les pages sont redemandées dans le même ordre. Mélanger
        // les deux ordres ferait sauter des films d'une page à l'autre.
        var order = sortby
        var probe = orderedPage(http, session, type, genreId, 1, order)
        if (probe?.arr("data") == null && order != null) {
            order = null
            probe = orderedPage(http, session, type, genreId, 1, null)
        }
        val first = probe?.takeIf { it.arr("data") != null }
        if (first == null) {
            onCoverage?.invoke(false)
            return emptyList()
        }
        val perPage = first.num("max_page_items").toInt().let { if (it in 1..500) it else 14 }
        val total = first.num("total_items").toInt()
        onTotal?.invoke(total)
        val knownPages = if (total > 0) (total + perPage - 1) / perPage else 0
        val last = if (knownPages > 0) knownPages.coerceIn(1, MAX_PAGES) else MAX_PAGES
        val collected = ArrayList<JsonObject>(if (total in 1..400_000) total else 2048)
        // Pages effectivement reçues (pour ne jamais ajouter deux fois la même
        // page lors des reprises et pour savoir exactement ce qui manque).
        val received = LinkedHashSet<Int>()
        received.add(1)
        collected.addAll(first.arr("data")?.objects().orEmpty())
        // Première page livrée tout de suite : la grille s'affiche avec ses
        // premières affiches sans attendre la fin des centaines de pages.
        onFirstPage?.invoke(collected.toList())
        onProgress?.invoke(collected.size, total)

        val failed = ArrayList<Int>()
        val executor = Executors.newFixedThreadPool(PAGE_WORKERS) { runnable ->
            Thread(runnable, "stalker-pages").apply { isDaemon = true }
        }
        try {
            var next = 2
            while (next <= last) {
                val end = minOf(last, next + PAGE_WORKERS - 1)
                val futures = (next..end).map { page ->
                    page to executor.submit(
                        Callable { orderedPage(http, session, type, genreId, page, order) }
                    )
                }
                var reachedEnd = false
                for ((page, future) in futures) {
                    val json = runCatching { future.get() }.getOrNull()
                    if (json?.arr("data") == null) {
                        failed.add(page)
                        continue
                    }
                    if (!received.add(page)) continue
                    val objects = json.arr("data")?.objects().orEmpty()
                    if (objects.isEmpty()) {
                        // Portail sans `total_items` : la première page vide termine la liste.
                        if (knownPages == 0) reachedEnd = true
                        continue
                    }
                    collected.addAll(objects)
                }
                onProgress?.invoke(collected.size, total)
                if (reachedEnd) break
                next = end + 1
            }
            // Seconde chance, une page à la fois, pour les pages perdues en parallèle.
            failed.toList().forEach { page ->
                if (page in received) return@forEach
                val json = orderedPage(http, session, type, genreId, page, order)
                    ?: return@forEach
                if (json.arr("data") == null) return@forEach
                if (!received.add(page)) return@forEach
                collected.addAll(json.arr("data")?.objects().orEmpty())
            }
            onProgress?.invoke(collected.size, total)

            // Reprises supplémentaires : on redemande uniquement les pages qui
            // manquent encore, jusqu'à ce que tout `total_items` soit atteint
            // ou qu'aucun progrès ne soit fait. Évite les catégories tronquées
            // silencieusement quand le portail perd des pages.
            var round = 0
            while (knownPages > 0 && received.size < knownPages && round < 3) {
                round++
                val missing = (2..last).filter { it !in received }
                if (missing.isEmpty()) break
                var progress = false
                missing.forEach { page ->
                    if (page in received) return@forEach
                    val json = orderedPage(http, session, type, genreId, page, order)
                    if (json?.arr("data") == null) return@forEach
                    if (!received.add(page)) return@forEach
                    val objects = json.arr("data")?.objects().orEmpty()
                    if (objects.isNotEmpty()) collected.addAll(objects)
                    progress = true
                }
                onProgress?.invoke(collected.size, total)
                if (!progress) break
            }
        } finally {
            executor.shutdownNow()
        }
        // Une pagination interrompue (page perdue) ne doit pas être enregistrée
        // comme complète : le cache n'est rempli que si toutes les pages ont été lues.
        onCoverage?.invoke(knownPages <= 0 || received.size >= knownPages)
        return collected
    }

    /** Une page de `get_ordered_list`, avec quelques tentatives (le portail renvoie parfois un 503). */
    private fun orderedPage(
        http: OkHttpClient,
        session: Session,
        type: String,
        genreId: String = "*",
        page: Int = 1,
        sortby: String? = null
    ): JsonObject? {
        var attempt = 0
        while (attempt < PAGE_ATTEMPTS) {
            val json = orderedPageOnce(http, session, type, genreId, page, sortby)
            if (json?.arr("data") != null) return json
            if (attempt < PAGE_ATTEMPTS - 1) {
                runCatching { Thread.sleep(300L * (attempt + 1) + (1..250).random().toLong()) }
            }
            attempt++
        }
        return null
    }

    /** Un seul appel à `get_ordered_list`, sans nouvelle tentative. */
    private fun orderedPageOnce(
        http: OkHttpClient,
        session: Session,
        type: String,
        genreId: String,
        page: Int,
        sortby: String?
    ): JsonObject? {
        var url = "${session.loadUrl}?type=$type&action=get_ordered_list&genre=$genreId&p=$page" +
            "&JsHttpRequest=1-xml"
        if (sortby != null) url += "&sortby=$sortby"
        return js(http, url, session, session.mac)
    }

    private fun vodType(kind: String): String =
        if (kind == VodItem.KIND_SERIES) "series" else "vod"

    /**
     * Catégories VOD du portail. Les middlewares récents les exposent via
     * `get_categories` (tableau `{id, title}`), les plus anciens via `get_genres`.
     */
    fun vodCategories(http: OkHttpClient, session: Session, kind: String): List<VodCategory> {
        val type = vodType(kind)
        val out = LinkedHashMap<String, VodCategory>()
        val categories = jsArray(
            http,
            "${session.loadUrl}?type=$type&action=get_categories&JsHttpRequest=1-xml",
            session,
            session.mac
        )
        categories?.objects()?.forEach { obj ->
            val id = obj.firstString("id", "alias").ifBlank { obj.str("title") }
            if (id.isEmpty()) return@forEach
            out[id] = VodCategory(id, obj.firstString("title", "alias").ifBlank { "Catégorie $id" })
        }
        if (out.isEmpty()) {
            genres(http, session, type).forEach { (id, title) ->
                if (id.isNotBlank()) out[id] = VodCategory(id, title.ifBlank { "Catégorie $id" })
            }
        }
        return out.values.sortedBy { it.name.lowercase(Locale.ROOT) }
    }

    /** Nombre d'éléments annoncé par le portail pour chaque catégorie (`total_items`). */
    fun vodCategoryCounts(
        http: OkHttpClient,
        session: Session,
        kind: String,
        ids: List<String>,
        onProgress: ((Int, Int) -> Unit)? = null
    ): Map<String, Int> {
        val out = LinkedHashMap<String, Int>()
        if (ids.isEmpty()) return out
        val type = vodType(kind)
        val executor = Executors.newFixedThreadPool(COUNT_WORKERS) { runnable ->
            Thread(runnable, "stalker-counts").apply { isDaemon = true }
        }
        try {
            val futures = ids.map { id ->
                id to executor.submit(Callable {
                    orderedPage(http, session, type, id, 1, "added")
                        ?.num("total_items")?.toInt() ?: 0
                })
            }
            var done = 0
            futures.forEach { (id, future) ->
                out[id] = runCatching { future.get() }.getOrDefault(0)
                done++
                onProgress?.invoke(done, ids.size)
            }
        } finally {
            executor.shutdownNow()
        }
        return out
    }

    /**
     * Tout le contenu d'une catégorie, paginé sur `total_items` : le middleware sert
     * 14 éléments par page (311 pages pour 4 341 films), téléchargées en parallèle.
     */
    fun vodCategory(
        http: OkHttpClient,
        session: Session,
        kind: String,
        genreId: String,
        categoryName: String = "",
        onProgress: ((Int, Int) -> Unit)? = null,
        onFirstPage: ((List<VodItem>) -> Unit)? = null,
        onCoverage: ((Boolean) -> Unit)? = null,
        onTotal: ((Int) -> Unit)? = null
    ): List<VodItem> {
        val names = if (genreId == "*") {
            vodCategories(http, session, kind).associate { it.id to it.name }
        } else {
            emptyMap()
        }
        val fallback = categoryName.ifBlank {
            names[genreId].orEmpty().ifBlank { if (kind == VodItem.KIND_SERIES) "Séries" else "Films" }
        }
        val type = vodType(kind)
        val raw = fetchOrderedPages(
            http,
            session,
            type,
            genreId = genreId,
            onProgress = onProgress,
            sortby = "added",
            onTotal = onTotal,
            onFirstPage = { first ->
                if (onFirstPage != null) {
                    onFirstPage(toVodItems(session, first, kind, names, fallback))
                }
            },
            onCoverage = onCoverage
        )
        return toVodItems(session, raw, kind, names, fallback)
    }

    /**
     * Première page du catalogue, triée par ajout récent : aperçu léger pour
     * l'accueil, sans télécharger les milliers de pages du catalogue complet.
     */
    fun vodPreview(
        http: OkHttpClient,
        session: Session,
        kind: String,
        limit: Int = 20
    ): List<VodItem> {
        val type = vodType(kind)
        val raw = ArrayList<JsonObject>()
        var page = 1
        // L'accueil a besoin de plusieurs pages récentes pour trouver les films
        // de l'année en cours ; une seule page (14 titres) ne suffisait pas.
        while (raw.size < limit && page <= MAX_PREVIEW_PAGES) {
            val json = orderedPage(http, session, type, "*", page, "added") ?: break
            val objects = json.arr("data")?.objects().orEmpty()
            if (objects.isEmpty()) break
            raw.addAll(objects)
            val total = json.num("total_items").toInt()
            val perPage = json.num("max_page_items").toInt()
                .let { if (it in 1..500) it else objects.size }
            if (total > 0 && perPage > 0 && page * perPage >= total) break
            page++
        }
        val fallback = if (kind == VodItem.KIND_SERIES) "Séries" else "Films"
        return toVodItems(session, raw, kind, emptyMap(), fallback).take(limit)
    }

    /** Catalogue complet, catégorie après catégorie (l'app charge plutôt à la demande). */
    fun vod(
        http: OkHttpClient,
        session: Session,
        kind: String,
        onProgress: ((Int, Int) -> Unit)? = null
    ): List<VodItem> {
        val type = vodType(kind)
        val categories = vodCategories(http, session, kind)
        val names = categories.associate { it.id to it.name }
        val fallback = if (kind == VodItem.KIND_SERIES) "Séries" else "Films"
        if (categories.isEmpty()) {
            val raw = fetchOrderedPages(
                http, session, type, genreId = "*", onProgress = onProgress, sortby = "added"
            )
            return toVodItems(session, raw, kind, names, fallback)
        }
        val merged = LinkedHashMap<String, VodItem>()
        var done = 0
        categories.forEach { category ->
            val raw = fetchOrderedPages(
                http, session, type, genreId = category.id, onProgress = null, sortby = "added"
            )
            toVodItems(session, raw, kind, names, category.name).forEach { merged[it.id] = it }
            done++
            onProgress?.invoke(done, categories.size)
        }
        return merged.values.toList()
    }

    private fun toVodItems(
        session: Session,
        raw: List<JsonObject>,
        kind: String,
        names: Map<String, String>,
        fallbackCategory: String
    ): List<VodItem> {
        val output = LinkedHashMap<String, VodItem>()
        raw.forEach { obj ->
            val id = obj.str("id")
            if (id.isEmpty()) return@forEach
            val genreId = obj.str("category_id").ifBlank { obj.str("tv_genre_id") }
            output[id] = VodItem(
                id = id,
                name = obj.str("name").ifBlank { "Vidéo $id" },
                poster = poster(session, obj),
                category = names[genreId].orEmpty().ifBlank { fallbackCategory },
                kind = kind,
                rating = obj.firstString("rating_imdb", "rating"),
                year = obj.firstString("year", "added"),
                ext = obj.firstString("container_extension", "ext").ifBlank { "mp4" },
                cmd = obj.str("cmd")
            )
        }
        return dropSharedPosters(output.values.toList())
    }

    /**
     * Une même adresse pour plusieurs films n'est pas une affiche : le portail
     * renvoie alors sa vignette générique, ce qui donne la même image à tout le
     * catalogue. On retire cette adresse pour ces titres, la fiche du film
     * cherchant ensuite la sienne.
     */
    private fun dropSharedPosters(items: List<VodItem>): List<VodItem> {
        val counts = items.mapNotNull { it.poster?.takeIf { url -> url.isNotBlank() } }
            .groupingBy { it }
            .eachCount()
        val shared = counts.filterValues { it > 1 }.keys
        if (shared.isEmpty()) return items
        return items.map { item ->
            if (item.poster in shared) item.copy(poster = "") else item
        }
    }

    fun vodDetails(
        http: OkHttpClient,
        session: Session,
        id: String,
        kind: String,
        name: String = ""
    ): VodDetails? {
        val series = kind == VodItem.KIND_SERIES
        val type = if (series) "series" else "vod"
        val fiche = if (series) null else vodFiche(http, session, id, name)
        // Pour un film, la fiche officielle (`get_vod_info`) omet parfois la
        // description alors que le catalogue (`get_ordered_list`) la contient.
        // On garde donc aussi l'objet du catalogue comme source de repli.
        val listObj = if (series) null else runCatching {
            val json = js(
                http,
                "${session.loadUrl}?type=vod&action=get_ordered_list&genre=&movie_id=$id" +
                    "&p=1&JsHttpRequest=1-xml",
                session,
                session.mac
            )
            json?.arr("data")?.objects()?.firstOrNull { candidate ->
                candidate.str("id") == id || sameTitle(candidate.str("name"), name)
            }
        }.getOrNull()
        val obj = if (series) {
            runCatching {
                val json = js(
                    http,
                    "${session.loadUrl}?type=$type&action=get_ordered_list&genre=&movie_id=$id" +
                        "&p=1&JsHttpRequest=1-xml",
                    session,
                    session.mac
                )
                json?.arr("data")?.objects()?.firstOrNull()
            }.getOrNull()
        } else {
            fiche?.first
        }
        obj ?: return null

        val extra = fiche?.second ?: obj
        fun pick(vararg keys: String): String =
            extra.firstString(*keys)
                .ifBlank { obj.firstString(*keys) }
                .ifBlank { listObj?.firstString(*keys).orEmpty() }

        val seasons = if (series) {
            runCatching { seriesSeasons(http, session, id) }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        return VodDetails(
            plot = pick("description", "descr", "plot", "overview", "synopsis", "summary").usablePlot(),
            cast = pick("actors", "cast"),
            director = pick("director"),
            genre = pick("genres_str", "genre"),
            released = pick("year", "added", "releasedate"),
            duration = pick("time", "duration"),
            // Même choix que la grille : l'affiche du film d'abord, la capture
            // 16:9 seulement quand le portail n'annonce pas d'affiche.
            backdrop = poster(session, extra).ifBlank { poster(session, obj) }
                .ifBlank { listObj?.let { poster(session, it) }.orEmpty() },
            trailer = "",
            rating = pick("rating_imdb", "rating"),
            seasons = seasons,
            url = "${
                session.root
            }/play/movie.php?mac=${session.mac}&stream=$id&extension=${obj.firstString("container_extension", "ext").ifBlank { "mp4" }}"
        )
    }

    /**
     * Fiche d'un film, liée à son identifiant. Certains portails ignorent
     * `movie_id` et renvoient la première page du catalogue : la fiche affichait
     * alors l'affiche et le résumé d'un autre film. On refuse tout objet dont
     * l'identifiant n'est pas celui demandé, et on essaie la fiche officielle
     * (`get_vod_info`) avant les listes filtrées.
     */
    private fun vodFiche(
        http: OkHttpClient,
        session: Session,
        id: String,
        name: String
    ): Pair<JsonObject, JsonObject>? {
        val fiche = runCatching {
            val json = js(
                http,
                "${session.loadUrl}?type=vod&action=get_vod_info&movie_id=$id&JsHttpRequest=1-xml",
                session,
                session.mac
            ) ?: return@runCatching null
            val movie = json.get("movie_data")?.takeIf { it.isJsonObject }?.asJsonObject
                ?: json
            val info = json.get("info")?.takeIf { it.isJsonObject }?.asJsonObject ?: movie
            val known = movie.str("id").ifBlank { info.str("id") }
            // Sans identifiant ni nom concordant, la fiche n'est pas prouvée bonne.
            val title = movie.firstString("name", "title").ifBlank {
                info.firstString("name", "title")
            }
            if (known != id && !sameTitle(title, name)) return@runCatching null
            movie to info
        }.getOrNull()
        if (fiche != null) return fiche

        val queries = listOf("genre=*&", "")
        queries.forEach { query ->
            runCatching {
                val json = js(
                    http,
                    "${session.loadUrl}?type=vod&action=get_ordered_list&${query}movie_id=$id" +
                        "&p=1&JsHttpRequest=1-xml",
                    session,
                    session.mac
                )
                val exact = json?.arr("data")?.objects()?.firstOrNull {
                    it.str("id") == id || sameTitle(it.str("name"), name)
                } ?: return@runCatching
                return exact to exact
            }
        }
        return null
    }

    /**
     * Deux noms désignent le même titre quand ils se ressemblent une fois les
     * étiquettes de langue, de qualité et les parenthèses retirées. Sert de
     * second contrôle quand le portail ne répète pas l'identifiant demandé.
     */
    private fun sameTitle(a: String, b: String): Boolean {
        fun norm(value: String): String = value.lowercase(Locale.ROOT)
            .replace(Regex("\\|[^|]*\\|"), " ")
            .replace(Regex("\\([^)]*\\)"), " ")
            .replace(Regex("\\[[^]]*]"), " ")
            .replace(Regex("[^a-z0-9]"), "")
        val x = norm(a)
        val y = norm(b)
        if (x.isEmpty() || y.isEmpty()) return false
        return x == y || (x.length >= 5 && y.contains(x)) || (y.length >= 5 && x.contains(y))
    }

    /** Un portail écrit « N/A » quand il n'a pas de résumé : ce n'est pas un texte. */
    private fun String.usablePlot(): String {
        val clean = trim()
        return if (clean.equals("n/a", true) || clean.equals("null", true)) "" else clean
    }

    /**
     * Saisons et épisodes d'une série. Le middleware liste d'abord les saisons
     * (`season_id=0`), puis les épisodes saison par saison ; selon les portails la
     * réponse contient des saisons imbriquant `series`, les épisodes directement,
     * ou seulement les saisons à interroger une à une.
     */
    private fun seriesSeasons(
        http: OkHttpClient,
        session: Session,
        seriesId: String
    ): List<VodSeason> {
        val first = seriesPage(http, session, seriesId, "0")
        if (first.isEmpty()) return emptyList()

        val seasons = ArrayList<VodSeason>()
        first.forEachIndexed { index, obj ->
            val number = seasonNumber(obj, index + 1)
            val list = seasonEpisodes(session, obj, number)
            if (list.isNotEmpty()) seasons.add(VodSeason(number, list))
        }
        if (seasons.isNotEmpty()) return seasons.sortedBy { it.number }

        // Certains portails renvoient directement les épisodes, sans objet saison.
        if (first.any { it.str("cmd").isNotBlank() || it.num("series_number") > 0L }) {
            return first
                .groupBy { seasonNumber(it, 1) }
                .map { (number, raw) ->
                    VodSeason(number, raw.mapIndexed { index, obj -> episodeOf(session, obj, number, index) })
                }
                .filter { it.episodes.isNotEmpty() }
                .sortedBy { it.number }
        }
        return emptyList()
    }

    /**
     * Une saison du portail : `series` liste les numéros d'épisodes et `cmd` est la
     * commande base64 commune, complétée du numéro pour obtenir chaque fichier.
     */
    private fun seasonEpisodes(
        session: Session,
        obj: JsonObject,
        season: Int
    ): List<VodEpisode> {
        val raw = obj.arr("series") ?: return emptyList()
        val numbers = raw.filter { it.isJsonPrimitive }
            .mapNotNull { it.asString.toIntOrNull() }
        if (numbers.isNotEmpty()) {
            val cmd = obj.str("cmd")
            val seasonId = obj.str("id").ifBlank { "s$season" }
            return numbers.sorted().map { number ->
                VodEpisode(
                    id = "$seasonId#$number",
                    title = "Épisode $number",
                    season = season,
                    number = number,
                    url = "",
                    cmd = cmd
                )
            }
        }
        return raw.objects().mapIndexed { index, episode ->
            episodeOf(session, episode, season, index)
        }
    }

    private fun episodeOf(
        session: Session,
        obj: JsonObject,
        season: Int,
        index: Int
    ): VodEpisode {
        val id = obj.str("id")
        val number = obj.num("series_number").toInt().takeIf { it > 0 }
            ?: obj.num("episode_number").toInt().takeIf { it > 0 }
            ?: (index + 1)
        val cmd = obj.str("cmd")
        val direct = cmd.removePrefix("ffmpeg ").trim().substringBefore('|').trim()
        // `localhost` est un espace réservé du portail : l'URL réécrite n'est pas
        // autorisée (401 du stockage). Seul create_link délivre un lien valide.
        val placeholder = direct.isEmpty() ||
            Regex("^https?://(localhost|127\\.0\\.0\\.1)(:\\d+)?").containsMatchIn(direct)
        val url = when {
            placeholder -> ""
            direct.startsWith("/") -> session.root + direct
            direct.startsWith("http") -> direct
            else -> ""
        }
        return VodEpisode(
            id = id.ifBlank { "stk-$season-$number" },
            title = obj.firstString("name", "title").ifBlank { "Épisode $number" },
            season = season,
            number = number,
            url = url,
            plot = obj.firstString("description", "descr", "plot"),
            duration = obj.firstString("time", "duration"),
            image = poster(session, obj),
            cmd = if (url.isBlank()) cmd else ""
        )
    }

    private fun seriesPage(
        http: OkHttpClient,
        session: Session,
        seriesId: String,
        seasonId: String
    ): List<JsonObject> {
        val json = js(
            http,
            "${session.loadUrl}?type=series&action=get_ordered_list&movie_id=$seriesId" +
                "&season_id=$seasonId&episode_id=0&p=1&JsHttpRequest=1-xml",
            session,
            session.mac
        ) ?: return emptyList()
        return json.arr("data")?.objects().orEmpty()
    }

    private fun seasonNumber(obj: JsonObject, fallback: Int): Int {
        obj.num("season_number").toInt().takeIf { it > 0 }?.let { return it }
        obj.num("season").toInt().takeIf { it > 0 }?.let { return it }
        val digits = Regex("(\\d+)").find(obj.firstString("name", "title"))
        return digits?.groupValues?.get(1)?.toIntOrNull() ?: fallback
    }



    fun epg(http: OkHttpClient, session: Session, channelId: String, limit: Int = 8): List<Program> {
        val json = js(
            http,
            "${session.loadUrl}?type=itv&action=get_short_epg&ch_id=$channelId&limit=$limit" +
                "&JsHttpRequest=1-xml",
            session,
            session.mac
        ) ?: return emptyList()
        val objects = json.arr("data")?.objects() ?: return emptyList()
        val output = ArrayList<Program>(objects.size)
        objects.forEach { obj ->
            val title = obj.firstString("name", "title")
            if (title.isBlank()) return@forEach
            var start = obj.num("start_timestamp") * 1000L
            var stop = obj.num("stop_timestamp") * 1000L
            if (start <= 0L) {
                start = obj.str("time").toClockToday(obj.num("start_timestamp"))
            }
            if (stop <= 0L) {
                stop = obj.str("time_to").toClockToday(0L)
            }
            if (stop <= start) stop = start + 30 * 60_000L
            output.add(
                Program(
                    start = start,
                    stop = stop,
                    title = title,
                    desc = obj.firstString("descr", "description"),
                    category = ""
                )
            )
        }
        return output.sortedBy { it.start }
    }

    fun streamUrl(session: Session, id: String, cmd: String): String {
        val clean = cmd.removePrefix("ffmpeg ").trim().substringBefore('|').trim()
        if (clean.startsWith("http")) {
            return clean.replace(
                Regex("^https?://(localhost|127\\.0\\.0\\.1|0\\.0\\.0\\.0)(:\\d+)?"),
                session.root
            )
        }
        return "${session.root}/play/live.php?mac=${session.mac}&stream=$id&extension=m3u8"
    }

    /**
     * Affiche d'un titre VOD. Le middleware Stalker réserve `screenshot_uri` à la
     * première capture du film (`getImgUri($screenshots[0])` dans vod.class.php) :
     * c'est une image 16:9 tirée de la vidéo, pas l'affiche. L'affiche 2:3 est
     * dans `cover` (parfois `cover_uri` ou `movie_image`). On la préfère, puis on
     * retombe sur la capture quand le portail n'annonce pas d'affiche.
     */
    private fun poster(session: Session, obj: JsonObject): String {
        val cover = obj.firstString("cover", "cover_uri", "movie_image", "poster", "pic")
        if (isCover(cover)) return absolute(session, cover)
        return absolute(session, obj.firstString("screenshot_uri", "pic"))
    }

    /**
     * Vraie affiche : ni vide, ni vignette par défaut du portail (`default_cover`),
     * ni simple nom de fichier (on ne sait pas alors dans quel dossier la chercher).
     */
    /**
     * Adresse d'une capture 16:9 du portail (dossier `screenshots`, ou nom de
     * fichier numérique). Ce n'est pas l'affiche 2:3 du titre : la grille la
     * remplace par l'affiche de la fiche quand elle existe.
     */
    fun isScreenshot(url: String): Boolean {
        val clean = url.trim()
        if (clean.isEmpty()) return false
        val path = clean.substringBefore('?').lowercase(Locale.ROOT)
        if (path.contains("/screenshots/")) return true
        val name = path.substringAfterLast('/')
        return Regex("^\\d{2,}\\.(jpe?g|png|webp)$").matches(name)
    }

    private fun isCover(value: String): Boolean {
        val clean = value.trim()
        if (clean.isEmpty() || clean == "0" || !clean.contains('/')) return false
        val name = clean.substringAfterLast('/').substringBefore('?').lowercase(Locale.ROOT)
        if (name.startsWith("default") || name == "no_cover.png" || name == "noimage.png") return false
        return true
    }

    private fun absolute(session: Session, value: String): String {
        val clean = value.trim()
        if (clean.isEmpty()) return ""
        // Un simple nom de fichier désigne une capture du portail.
        if (!clean.contains('/')) return "${session.root}/stalker_portal/screenshots/$clean"
        // Chemins relatifs, protocole-relatifs ou hôte sans schéma.
        return ImageUrls.absolute(clean, session.root)
    }

    private fun String.toClockToday(fallback: Long): Long {
        if (isBlank() || !contains(":")) return fallback
        val parts = split(":")
        val hour = parts.getOrNull(0)?.trim()?.toIntOrNull() ?: return fallback
        val minute = parts.getOrNull(1)?.trim()?.toIntOrNull() ?: 0
        val calendar = Calendar.getInstance()
        calendar.set(Calendar.HOUR_OF_DAY, hour)
        calendar.set(Calendar.MINUTE, minute)
        calendar.set(Calendar.SECOND, 0)
        calendar.set(Calendar.MILLISECOND, 0)
        return calendar.timeInMillis
    }

    private fun js(
        http: OkHttpClient,
        url: String,
        session: Session?,
        mac: String
    ): JsonObject? {
        val root = call(http, url, session, mac) ?: return null
        if (!root.isJsonObject) return null
        val obj = root.asJsonObject
        val js = obj.get("js")
        return if (js != null && js.isJsonObject) js.asJsonObject else obj
    }

    /** Réponse dont la racine (ou `js`) est un tableau JSON, comme `get_categories`. */
    private fun jsArray(
        http: OkHttpClient,
        url: String,
        session: Session?,
        mac: String
    ): JsonArray? {
        val root = call(http, url, session, mac) ?: return null
        if (root.isJsonArray) return root.asJsonArray
        if (!root.isJsonObject) return null
        val obj = root.asJsonObject
        val js = obj.get("js")
        if (js != null) {
            if (js.isJsonArray) return js.asJsonArray
            if (js.isJsonObject) {
                val data = js.asJsonObject.get("data")
                if (data != null && data.isJsonArray) return data.asJsonArray
            }
        }
        val data = obj.get("data")
        return if (data != null && data.isJsonArray) data.asJsonArray else null
    }

    private fun call(
        http: OkHttpClient,
        url: String,
        session: Session?,
        mac: String
    ): JsonElement? {
        val builder = Request.Builder().url(url).header("User-Agent", UA).header("X-User-Agent", XUA)
        var cookie = "mac=$mac; stb_lang=fr; timezone=Europe/Paris"
        if (session != null) {
            if (session.root.isNotBlank()) builder.header("Referer", session.root)
            if (session.token.isNotBlank()) {
                builder.header("Authorization", "Bearer ${session.token}")
                cookie += "; token=${session.token}"
            }
        }
        builder.header("Cookie", cookie)
        http.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) return null
            val body = response.body?.string() ?: return null
            val trimmed = body.trim()
            if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) return null
            return runCatching { JsonParser.parseString(trimmed) }.getOrNull()
        }
    }

    @Suppress("unused")
    private fun now(): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())
}
