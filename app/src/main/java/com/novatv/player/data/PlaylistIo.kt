package com.novatv.player.data

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonParser

/**
 * Sauvegarde et restauration des playlists.
 *
 * - JSON : tout est conservé (type, URL, guide, hôte/identifiants Xtream,
 *   portail et MAC Stalker, favoris, catégories masquées). À garder à l'abri :
 *   les identifiants y figurent en clair.
 * - TXT : une ligne par serveur, au format des listes TiviMateK, réimportable
 *   tel quel :
 *     `http://portail:8080/c/ mac=00:1A:79:08:61:E4`
 *     `http://hote:8000/get.php?username=u&password=p&type=m3u_plus user=u pass=p`
 *     `http://exemple/liste.m3u`
 *   L'ancien format `Nom | xtream | hote | utilisateur | motdepasse` reste lu.
 */
object PlaylistIo {

    const val FORMAT = "novatv-playlists"
    const val VERSION = 1

    /** Contenu du fichier JSON. */
    data class Backup(
        val format: String = FORMAT,
        val version: Int = VERSION,
        val app: String = "NovaTV",
        val exportedAt: Long = 0L,
        val playlists: List<PlaylistConfig> = emptyList(),
        val favorites: List<String> = emptyList(),
        val groupPrefs: Map<String, GroupPref> = emptyMap()
    )

    /** Résultat d'un import, pour le message affiché. */
    data class Imported(
        val added: Int,
        val skipped: Int,
        val firstId: String?,
        val addedIds: List<String> = emptyList()
    )

    private val gson: Gson = GsonBuilder().setPrettyPrinting().create()

    fun json(store: Store): String = gson.toJson(
        Backup(
            exportedAt = System.currentTimeMillis(),
            playlists = store.playlists,
            favorites = store.favorites.toList(),
            groupPrefs = store.groupPrefs
        )
    )

    fun importJson(store: Store, text: String): Imported {
        val root = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
            ?: error("Fichier JSON illisible")
        val backup = runCatching { gson.fromJson(root, Backup::class.java) }.getOrNull()
            ?: error("Fichier JSON illisible")
        if (backup.format.isNotBlank() && backup.format != FORMAT) {
            error("Ce fichier n'est pas une sauvegarde NovaTV")
        }
        var added = 0
        var skipped = 0
        var firstId: String? = null
        val addedIds = mutableListOf<String>()
        backup.playlists.forEach { playlist ->
            if (!valid(playlist)) {
                skipped++
                return@forEach
            }
            val created = store.addPlaylist(playlist)
            if (created == null) skipped++ else {
                added++
                if (firstId == null) firstId = created.id
                addedIds += created.id
            }
        }
        if (backup.favorites.isNotEmpty()) {
            store.favorites = (store.favorites + backup.favorites).toMutableSet()
        }
        if (backup.groupPrefs.isNotEmpty()) {
            val merged = store.groupPrefs
            backup.groupPrefs.forEach { (group, pref) -> merged[group] = pref }
            store.groupPrefs = merged
        }
        return Imported(added, skipped, firstId, addedIds)
    }

    /**
     * Une ligne par IPTV, sans nom : l'adresse du serveur puis ses accès, comme
     * dans les listes TiviMateK. Le nom est déduit de l'hôte à l'import.
     */
    fun txt(store: Store): String = buildString {
        store.playlists.forEach { playlist ->
            val line = when (playlist.mode) {
                Store.MODE_STALKER -> {
                    val portal = playlist.stalkerUrl.trim()
                    if (portal.isBlank()) return@forEach
                    val mac = playlist.mac.trim().ifBlank { store.suggestedMac }
                    "$portal mac=$mac"
                }
                Store.MODE_XTREAM -> {
                    val host = playlist.host.trim().trimEnd('/')
                    if (host.isBlank() || playlist.user.isBlank()) return@forEach
                    "$host/get.php?username=${playlist.user}&password=${playlist.pass}&type=m3u_plus " +
                        "user=${playlist.user} pass=${playlist.pass}"
                }
                else -> {
                    val url = playlist.url.trim()
                    if (url.isBlank()) return@forEach
                    url
                }
            }
            append(line)
            if (playlist.epgUrl.isNotBlank()) append(" epg=${playlist.epgUrl.trim()}")
            append('\n')
        }
    }

    fun importTxt(store: Store, text: String): Imported {
        var added = 0
        var skipped = 0
        var firstId: String? = null
        val addedIds = mutableListOf<String>()
        text.lineSequence().forEach { raw ->
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) return@forEach
            val playlist = parseLine(line) ?: run {
                skipped++
                return@forEach
            }
            val created = store.addPlaylist(playlist)
            if (created == null) skipped++ else {
                added++
                if (firstId == null) firstId = created.id
                addedIds += created.id
            }
        }
        return Imported(added, skipped, firstId, addedIds)
    }

    /** Une ligne TXT → playlist ; null si la ligne n'est pas exploitable. */
    private fun parseLine(line: String): PlaylistConfig? {
        if (line.contains('|')) return parseLegacy(line)
        val tokens = line.split(Regex("\\s+")).filter { it.isNotBlank() }
        val url = tokens.firstOrNull { it.startsWith("http", true) } ?: return null
        val fields = HashMap<String, String>()
        tokens.forEach { token ->
            val cut = token.indexOf('=')
            if (cut > 0) fields[token.substring(0, cut).lowercase()] = token.substring(cut + 1)
        }
        val mac = fields["mac"].orEmpty().trim()
        val user = fields["user"].orEmpty().trim()
        val pass = fields["pass"].orEmpty()
        val epg = fields["epg"].orEmpty().trim()
        return when {
            // `url mac=…` : portail Stalker.
            mac.isNotBlank() -> PlaylistConfig(
                mode = Store.MODE_STALKER,
                stalkerUrl = url,
                mac = mac,
                epgUrl = epg
            )
            // `url user=… pass=…` : compte Xtream.
            user.isNotBlank() && pass.isNotBlank() -> PlaylistConfig(
                mode = Store.MODE_XTREAM,
                host = xtreamHost(url),
                user = user,
                pass = pass,
                epgUrl = epg
            )
            // Portail sans MAC dans la ligne : le MAC suggéré sera utilisé.
            url.contains("/portal.php", true) || url.trimEnd('/').endsWith("/c", true) ->
                PlaylistConfig(mode = Store.MODE_STALKER, stalkerUrl = url, epgUrl = epg)
            else -> PlaylistConfig(mode = Store.MODE_M3U, url = url, epgUrl = epg)
        }
    }

    /** Hôte Xtream d'une adresse `get.php` (ou de l'adresse nue). */
    private fun xtreamHost(url: String): String {
        val base = url.substringBefore('?').trimEnd('/')
        val cut = base.indexOf("/get.php", ignoreCase = true)
        return if (cut > 0) base.substring(0, cut).trimEnd('/') else base
    }

    /**
     * Ancien format NovaTV : `Nom | https://…`, `Nom | xtream | hote | u | p`,
     * `Nom | stalker | portail | mac`.
     */
    private fun parseLegacy(line: String): PlaylistConfig? {
        val parts = line.split('|').map { it.trim() }
        if (parts.size == 1) {
            val url = parts[0]
            if (!url.startsWith("http")) return null
            return PlaylistConfig(name = "", mode = Store.MODE_M3U, url = url)
        }
        val name = parts[0]
        val kind = parts[1].lowercase()
        when {
            kind == "xtream" && parts.size >= 5 -> {
                val host = parts[2].trimEnd('/')
                if (host.isBlank() || parts[3].isBlank()) return null
                return PlaylistConfig(
                    name = name,
                    mode = Store.MODE_XTREAM,
                    host = host,
                    user = parts[3],
                    pass = parts[4]
                )
            }
            kind == "stalker" && parts.size >= 4 -> {
                val portal = parts[2]
                if (portal.isBlank()) return null
                return PlaylistConfig(
                    name = name,
                    mode = Store.MODE_STALKER,
                    stalkerUrl = portal,
                    mac = parts[3]
                )
            }
            parts[1].startsWith("http") -> {
                val url = parts[1]
                val epg = parts.drop(2)
                    .firstOrNull { it.startsWith("epg=", true) }
                    ?.substringAfter('=')
                    .orEmpty()
                return PlaylistConfig(name = name, mode = Store.MODE_M3U, url = url, epgUrl = epg)
            }
            else -> return null
        }
    }

    /** Une playlist importée doit au moins désigner un serveur. */
    fun valid(playlist: PlaylistConfig): Boolean = when (playlist.mode) {
        Store.MODE_XTREAM -> playlist.host.isNotBlank() && playlist.user.isNotBlank()
        Store.MODE_STALKER -> playlist.stalkerUrl.isNotBlank()
        else -> playlist.url.isNotBlank()
    }
}
