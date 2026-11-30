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
 * - TXT : une ligne par serveur, lisible et réimportable :
 *     `Nom | https://exemple/liste.m3u`
 *     `Nom | xtream | http://hote:8080 | utilisateur | motdepasse`
 *     `Nom | stalker | http://portail/c/ | 00:1A:79:12:34:56`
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
    data class Imported(val added: Int, val skipped: Int, val firstId: String?)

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
        backup.playlists.forEach { playlist ->
            if (!valid(playlist)) {
                skipped++
                return@forEach
            }
            val created = store.addPlaylist(playlist)
            if (created == null) skipped++ else {
                added++
                if (firstId == null) firstId = created.id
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
        return Imported(added, skipped, firstId)
    }

    fun txt(store: Store): String = buildString {
        store.playlists.forEach { playlist ->
            val name = playlist.displayName().replace('|', '/')
            append(name)
            when (playlist.mode) {
                Store.MODE_XTREAM -> append(
                    " | xtream | ${playlist.host} | ${playlist.user} | ${playlist.pass}"
                )
                Store.MODE_STALKER -> append(
                    " | stalker | ${playlist.stalkerUrl} | ${playlist.mac}"
                )
                else -> append(" | ${playlist.url}")
            }
            if (playlist.epgUrl.isNotBlank() && playlist.mode == Store.MODE_M3U) {
                append(" | epg=${playlist.epgUrl}")
            }
            append('\n')
        }
    }

    fun importTxt(store: Store, text: String): Imported {
        var added = 0
        var skipped = 0
        var firstId: String? = null
        text.lineSequence().forEach { raw ->
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) return@forEach
            val playlist = parseLine(line) ?: return@forEach
            val created = store.addPlaylist(playlist)
            if (created == null) skipped++ else {
                added++
                if (firstId == null) firstId = created.id
            }
        }
        return Imported(added, skipped, firstId)
    }

    /** Une ligne TXT → playlist ; null si la ligne n'est pas exploitable. */
    private fun parseLine(line: String): PlaylistConfig? {
        val parts = line.split('|').map { it.trim() }
        if (parts.size == 1) {
            // Une URL seule, comme dans un fichier M3U de sources.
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
