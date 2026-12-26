package com.novatv.player.data

import android.content.Context
import android.provider.Settings
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.novatv.player.model.Channel
import com.novatv.player.model.Program
import com.novatv.player.model.Recording
import com.novatv.player.model.VodItem
import com.novatv.player.util.Adult
import java.io.File
import java.util.Locale
import java.util.UUID

/** Clé de la répartition des anciennes listes globales entre les IPTV. */
private const val CONTENT_MIGRATED_KEY = "contentScopedV2"
private const val START_RETARD_KEY = "startRetardSec"
private const val START_RETARD_EXPLICIT_KEY = "startRetardExplicit"
private const val CHANNEL_RETARD_KEY = "channelRetardMap"
/** Choix de retard acceptés (en secondes) — jusqu'à 1 min 30 (90 s). */
val START_RETARD_CHOICES = intArrayOf(0, 10, 20, 30, 40, 60, 90)
private val START_RETARD_SET = START_RETARD_CHOICES.toSet()

/** Une playlist (service) enregistrée : M3U, Xtream ou portail Stalker. */
data class PlaylistConfig(
    val id: String = "",
    val name: String = "",
    val mode: String = Store.MODE_M3U,
    val url: String = "",
    val epgUrl: String = "",
    val host: String = "",
    val user: String = "",
    val pass: String = "",
    val stalkerUrl: String = "",
    val mac: String = ""
) {
    fun subtitle(): String = when (mode) {
        Store.MODE_XTREAM -> "Xtream · ${hostLabel()}"
        Store.MODE_STALKER -> "Stalker · ${hostLabel()}"
        else -> url.substringBefore('?').takeLast(42)
    }

    /**
     * Nom lisible de l'IPTV : le nom saisi par l'utilisateur, sinon l'adresse
     * du serveur. Les libellés génériques (« Portail Stalker », « Xtream »…)
     * créés quand aucun nom n'était saisi sont remplacés par cette adresse,
     * pour qu'on reconnaisse toujours l'IPTV affiché.
     */
    fun displayName(): String {
        val custom = name.trim()
        val generic = when (custom.lowercase()) {
            "", "portail stalker", "stalker", "xtream", "playlist", "playlist m3u", "iptv" -> true
            else -> false
        }
        if (!generic) return custom
        return hostLabel()
    }

    /** Adresse du serveur, réduite à son hôte (« 44.vb4444.com »). */
    fun hostLabel(): String {
        val raw = when {
            stalkerUrl.isNotBlank() -> stalkerUrl
            host.isNotBlank() -> host
            url.isNotBlank() -> url
            else -> ""
        }.trim().trimEnd('/')
        val withoutScheme = raw.removePrefix("https://").removePrefix("http://")
        val hote = withoutScheme.substringBefore('/').substringBefore('?')
        return hote.ifBlank { "IPTV" }
    }
}

/** Réglages propres à une catégorie (options de groupe de TiviMate). */
data class GroupPref(
    val name: String = "",
    val hidden: Boolean = false,
    val favoritesOnly: Boolean = false,
    val sort: String = SORT_PLAYLIST,
    val epgOffset: Int = 0,
    val external: Boolean = false
) {
    companion object {
        const val SORT_PLAYLIST = "playlist"
        const val SORT_NAME = "name"
        const val SORT_WATCH = "watch"
    }
}

data class ReminderItem(
    val id: String,
    val channelId: String,
    val channelName: String,
    val url: String,
    val title: String,
    val start: Long
)

data class ScheduledRecord(
    val id: String,
    val channelId: String,
    val name: String,
    val url: String,
    val start: Long,
    val durationMin: Int,
    /** Masque de répétition, bit 0 = lundi … bit 6 = dimanche. 0 = une seule fois. */
    val repeatMask: Int = 0,
    val enabled: Boolean = true
) {
    fun repeats(): Boolean = repeatMask != 0
}

class Store(context: Context) {

    /** Contexte de l'application, pour détecter un appareil à mémoire limitée. */
    private val deviceContext: Context = context.applicationContext

    /** Mi Box S et équivalents : 2 Go de RAM annoncés par le système. */
    val lowRamDevice: Boolean by lazy {
        val manager = deviceContext.getSystemService(Context.ACTIVITY_SERVICE)
            as? android.app.ActivityManager
        val heapMb = Runtime.getRuntime().maxMemory() / (1024L * 1024L)
        manager?.isLowRamDevice == true || heapMb in 1..256
    }

    companion object {
        const val MODE_M3U = "m3u"
        const val MODE_XTREAM = "xtream"
        const val MODE_STALKER = "stalker"

        const val MULTI_QUALITY_AUTO = 0
        const val MULTI_QUALITY_1080P = 1
        const val MULTI_QUALITY_ORIGINAL = 2

        const val QUALITY_AUTO = 0
        const val QUALITY_1080P = 1
        const val QUALITY_720P = 2
        const val QUALITY_480P = 3

        /**
         * Profil utilisé par toutes les instances de [Store]. Le profil par défaut
         * garde les clés et le dossier d'origine : une mise à jour ne perd donc
         * aucune playlist, aucun guide ni aucun favori.
         */
        @Volatile
        var currentProfile: String = ""

        /**
         * Génération des préférences : incrémentée quand elles sont remplacées
         * hors des setters (restauration d'une sauvegarde, suppression d'un
         * profil). Les caches mémoire du [Store] se vident alors d'eux-mêmes.
         */
        @Volatile
        private var cacheGeneration: Int = 0

        fun invalidateCaches() {
            cacheGeneration++
        }

        fun cacheGeneration(): Int = cacheGeneration

        /** Préfixe des préférences d'un profil (vide pour le profil d'origine). */
        fun profilePrefix(id: String): String =
            if (id.isBlank() || id == Profiles.DEFAULT_ID) "" else "p$id:"

        /** Dossier des caches d'un profil (celui d'origine pour le premier profil). */
        fun profileDir(context: Context, id: String): File {
            val base = File(context.applicationContext.filesDir, "novatv")
            return if (profilePrefix(id).isEmpty()) base else File(base, id)
        }

        /** Efface préférences et caches d'un profil supprimé. */
        fun clearProfileData(context: Context, id: String) {
            val app = context.applicationContext
            runCatching { profileDir(app, id).deleteRecursively() }
            val prefs = app.getSharedPreferences("novatv_prefs", Context.MODE_PRIVATE)
            val prefix = profilePrefix(id)
            val editor = prefs.edit()
            prefs.all.keys.filter { name ->
                if (prefix.isEmpty()) !Regex("^p[0-9a-f]{8}:").containsMatchIn(name)
                else name.startsWith(prefix)
            }.forEach { name -> editor.remove(name) }
            editor.apply()
            invalidateCaches()
        }
    }

    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("novatv_prefs", Context.MODE_PRIVATE)

    /** Répartition des anciennes listes : elle lit les caches disque, hors fil principal. */
    private val migrationExecutor =
        java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "novatv-scoped-migration").apply { isDaemon = true }
        }
    @Volatile
    private var migrationRunning: Boolean = false
    private val gson = Gson()

    // ------------------------------------------------------------------ caches
    //
    // Les getters de préférences sont appelés des milliers de fois par
    // rafraîchissement (favoris et noms personnalisés pour chaque chaîne,
    // réglages de groupe pour chaque programme). Sans mémoire, chaque appel
    // relisait SharedPreferences, reparsait le JSON ou reconstruisait un
    // ensemble de chaînes : c'est ce qui figeait la navigation plusieurs
    // secondes sur les grosses playlists. Les caches ci-dessous ne servent que
    // la copie en mémoire, et sont réécrits à chaque affectation.

    @Volatile
    private var cachedGeneration: Int = -1
    // Ces caches sont lus et écrits depuis plusieurs fils (liste des chaînes
    // filtrée hors du fil principal, réseau, lecteur, service d'enregistrement).
    // Un HashMap ordinaire se corrompait quand deux fils écrivaient en même
    // temps, et les ensembles renvoyés provoquaient des
    // « ConcurrentModificationException » dès qu'une énumération croisait une
    // modification : c'étaient des plantages aléatoires impossibles à rattacher
    // à un écran. Les caches et les collections qu'ils contiennent sont donc
    // concurrents.
    private val setCache = java.util.concurrent.ConcurrentHashMap<String, MutableSet<String>>()
    private val mapCache = java.util.concurrent.ConcurrentHashMap<String, MutableMap<String, String>>()
    @Volatile
    private var groupPrefsCache: MutableMap<String, GroupPref>? = null
    @Volatile
    private var groupPrefsCacheKey: String = ""

    @Synchronized
    private fun ensureCaches() {
        val generation = cacheGeneration()
        if (cachedGeneration == generation) return
        cachedGeneration = generation
        setCache.clear()
        mapCache.clear()
        groupPrefsCache = null
        groupPrefsCacheKey = ""
    }
    private val dir: File get() = profileDir(app, currentProfile)

    // ---------------------------------------------------------------- divers

    private val keyPrefix: String get() = profilePrefix(currentProfile)

    /** Clé de préférence réelle, préfixée par le profil courant. */
    private fun pk(name: String): String = keyPrefix + name

    /**
     * Clé propre à une IPTV. Favoris, historique, noms de chaînes, catégories
     * masquées et guide manuel ne se mélangent plus entre deux abonnements :
     * chaque IPTV garde ses propres listes.
     */
    private fun playlistPref(name: String, pid: String = activePlaylistId): String =
        if (pid.isBlank()) name else "${name}_$pid"

    /**
     * Liste propre à une IPTV. Tant que les anciennes listes globales n'ont pas
     * été réparties entre les IPTV, elles restent affichées : changer de source
     * ne fait jamais disparaître les favoris ou les noms déjà enregistrés.
     */
    private fun scopedSet(name: String, pid: String = activePlaylistId): MutableSet<String> {
        val key = playlistPref(name, pid)
        if (pid.isBlank() || prefs.contains(pk(key))) return strSet(key)
        return if (bool(CONTENT_MIGRATED_KEY)) mutableSetOf() else strSet(name)
    }

    private fun scopedList(name: String, pid: String = activePlaylistId): List<String> {
        val key = playlistPref(name, pid)
        if (pid.isBlank() || prefs.contains(pk(key))) return readList(key, emptyList<String>())
        return if (bool(CONTENT_MIGRATED_KEY)) emptyList() else readList(name, emptyList<String>())
    }

    private fun scopedStrMap(name: String, pid: String = activePlaylistId): MutableMap<String, String> {
        val key = playlistPref(name, pid)
        if (pid.isBlank() || prefs.contains(pk(key))) return readStrMap(key)
        return if (bool(CONTENT_MIGRATED_KEY)) mutableMapOf() else readStrMap(name)
    }

    private fun scopedJson(name: String, pid: String = activePlaylistId): String {
        val key = playlistPref(name, pid)
        if (pid.isBlank() || prefs.contains(pk(key))) return str(key)
        return if (bool(CONTENT_MIGRATED_KEY)) "" else str(name)
    }

    /** Noms personnalisés d'une IPTV précise (recherche multi-sources). */
    fun channelNamesFor(pid: String): Map<String, String> = scopedStrMap("channelNames", pid)

    /** Favoris d'une IPTV précise (recherche multi-sources). */
    fun favoritesFor(pid: String): Set<String> = scopedSet("favorites", pid).toSet()

    /** Chaînes masquées d'une IPTV précise (recherche multi-sources). */
    fun hiddenChannelsFor(pid: String): Set<String> = scopedSet("hiddenChannels", pid).toSet()

    /**
     * Répartit les listes des versions précédentes entre les IPTV qui possèdent
     * réellement chaque chaîne, film ou série, au lieu de tout attribuer à
     * l'IPTV active : les favoris, noms de chaînes et réglages de catégories
     * des autres IPTV ne sont plus perdus. Une entrée dont l'IPTV d'origine est
     * inconnue (cache absent) est recopiée dans toutes les IPTV. La répartition
     * lit les caches disque, elle tourne donc hors du fil principal.
     */
    fun migrateScopedContent() {
        if (bool(CONTENT_MIGRATED_KEY) || migrationRunning) return
        val all = playlists
        val activeId = activePlaylistId
        // Sans IPTV enregistrée, on réessaiera au prochain démarrage : les
        // anciennes listes restent lisibles en attendant.
        if (all.isEmpty() || activeId.isBlank()) return
        migrationRunning = true
        migrationExecutor.execute {
            try {
                distributeScopedContent(all, activeId)
                putBool(CONTENT_MIGRATED_KEY, true)
            } catch (_: Throwable) {
                // Rien n'a été effacé : la répartition sera retentée.
            } finally {
                migrationRunning = false
                invalidateCaches()
            }
        }
    }

    private fun distributeScopedContent(all: List<PlaylistConfig>, activeId: String) {
        val ids = all.map { it.id }.filter { it.isNotBlank() }.distinct()
        if (ids.isEmpty()) return
        val everyId = ids.toSet()
        // Propriétaires connus de chaque identifiant, d'après les caches disque.
        val owners = HashMap<String, MutableSet<String>>()
        val groupOwners = HashMap<String, MutableSet<String>>()
        for (pid in ids) {
            loadChannelsForPlaylist(pid).forEach { ch ->
                if (ch.id.isNotBlank()) owners.getOrPut(ch.id) { HashSet() }.add(pid)
                if (ch.group.isNotBlank()) groupOwners.getOrPut(ch.group) { HashSet() }.add(pid)
            }
            for (kind in listOf(VodItem.KIND_MOVIE, VodItem.KIND_SERIES)) {
                loadCachedVod(kind, pid).forEach { item ->
                    if (item.id.isNotBlank()) owners.getOrPut(item.id) { HashSet() }.add(pid)
                }
            }
        }

        // Entrée dont l'IPTV est inconnue : elle appartient à toutes les IPTV.
        fun ownerOf(key: String, table: Map<String, MutableSet<String>>): Set<String> =
            table[key]?.takeIf { it.isNotEmpty() } ?: everyId

        fun channelOwner(key: String): Set<String> = ownerOf(key, owners)
        fun groupOwner(key: String): Set<String> = ownerOf(key, groupOwners)

        // Anciennes données : la liste globale, et celle déjà rangée sous l'IPTV
        // active par la version précédente.
        for (name in listOf("favorites", "recents", "hiddenChannels", "lockedChannels", "myList")) {
            val legacy = HashSet(strSet(name))
            legacy.addAll(strSet(playlistPref(name, activeId)))
            if (legacy.isEmpty()) continue
            mergeScopedSet(name, ids, activeId, legacy) { channelOwner(it) }
            putStrSet(name, emptySet())
        }
        val legacyGroups = HashSet(strSet("lockedGroups"))
        legacyGroups.addAll(strSet(playlistPref("lockedGroups", activeId)))
        if (legacyGroups.isNotEmpty()) {
            mergeScopedSet("lockedGroups", ids, activeId, legacyGroups) { groupOwner(it) }
            putStrSet("lockedGroups", emptySet())
        }

        for (name in listOf(
            "channelNames", "channelEpg", "watchTime",
            "channelVideoDecoder", "channelAudioDecoder"
        )) {
            val legacy = HashMap<String, String>(readStrMap(name))
            legacy.putAll(readStrMap(playlistPref(name, activeId)))
            if (legacy.isEmpty()) continue
            mergeScopedMap(name, ids, activeId, legacy) { channelOwner(it) }
            putStrSet(name, emptySet())
        }

        // Réglages de catégories (masquage, tri, favoris seuls) par groupe.
        val legacyPrefs = LinkedHashMap<String, GroupPref>()
        for (raw in listOf(str("groupPrefs"), str(playlistPref("groupPrefs", activeId)))) {
            if (raw.isBlank()) continue
            runCatching {
                gson.fromJson<Map<String, GroupPref>>(
                    raw,
                    object : TypeToken<Map<String, GroupPref>>() {}.type
                )
            }.getOrNull()?.let { legacyPrefs.putAll(it) }
        }
        if (legacyPrefs.isNotEmpty()) {
            for (pid in ids) {
                val key = playlistPref("groupPrefs", pid)
                val target = LinkedHashMap<String, GroupPref>()
                runCatching {
                    gson.fromJson<Map<String, GroupPref>>(
                        str(key),
                        object : TypeToken<Map<String, GroupPref>>() {}.type
                    )
                }.getOrNull()?.let { target.putAll(it) }
                legacyPrefs.forEach { (group, pref) ->
                    if (pid in groupOwner(group)) target[group] = pref
                }
                if (pid == activeId) {
                    target.keys.removeAll { group -> activeId !in groupOwner(group) }
                }
                putStr(key, gson.toJson(target))
            }
            putStr("groupPrefs", "")
        }

        // Favoris et reprises VOD : chaque titre reçoit l'IPTV qui le fournit.
        // Si l'IPTV d'origine est inconnue (cache pas encore présent), le
        // titre est recopié pour toutes les IPTV : aucune ne le perd, et le
        // filtrage n'a plus à lire le catalogue à l'affichage.
        for (name in listOf("favoriteVod", "vodRecent")) {
            val raw = readList<VodItem>(name, emptyList())
            if (raw.isEmpty()) continue
            var changed = false
            val tagged = ArrayList<VodItem>()
            for (item in raw) {
                if (!item.sourceId.isNullOrBlank()) {
                    tagged.add(item)
                    continue
                }
                changed = true
                val owner = if (item.id.isNullOrBlank()) null else owners[item.id]?.takeIf { it.isNotEmpty() }
                if (owner == null) {
                    for (pid in ids) tagged.add(item.copy(sourceId = pid))
                } else if (activeId in owner) {
                    tagged.add(item.copy(sourceId = activeId))
                } else {
                    tagged.add(item.copy(sourceId = owner.first()))
                }
            }
            if (changed) writeList(name, tagged)
        }
    }

    /**
     * Recopie chaque ancienne entrée dans la liste de son IPTV. L'IPTV active
     * ne garde que ce qui lui appartient (ou ce dont l'origine est inconnue),
     * les autres IPTV gagnent ce qu'elles avaient avant la mise à jour.
     */
    private fun mergeScopedSet(
        name: String,
        ids: List<String>,
        activeId: String,
        legacy: Set<String>,
        ownersOf: (String) -> Set<String>
    ) {
        for (pid in ids) {
            val key = playlistPref(name, pid)
            val target = HashSet(strSet(key))
            legacy.forEach { if (pid in ownersOf(it)) target.add(it) }
            if (pid == activeId) target.removeAll { activeId !in ownersOf(it) }
            putStrSet(key, target)
        }
    }

    private fun mergeScopedMap(
        name: String,
        ids: List<String>,
        activeId: String,
        legacy: Map<String, String>,
        ownersOf: (String) -> Set<String>
    ) {
        for (pid in ids) {
            val key = playlistPref(name, pid)
            val target = HashMap(readStrMap(key))
            legacy.forEach { (entry, value) -> if (pid in ownersOf(entry)) target[entry] = value }
            if (pid == activeId) target.keys.removeAll { activeId !in ownersOf(it) }
            writeStrMap(key, target)
        }
    }

    private fun str(name: String, fallback: String = "") =
        prefs.getString(pk(name), fallback) ?: fallback

    private fun putStr(name: String, value: String) =
        prefs.edit().putString(pk(name), value).apply()

    private fun bool(name: String, fallback: Boolean = false) =
        prefs.getBoolean(pk(name), fallback)

    private fun putBool(name: String, value: Boolean) =
        prefs.edit().putBoolean(pk(name), value).apply()

    private fun int(name: String, fallback: Int = 0) = prefs.getInt(pk(name), fallback)

    private fun putInt(name: String, value: Int) =
        prefs.edit().putInt(pk(name), value).apply()

    private fun long(name: String, fallback: Long = 0L) = prefs.getLong(pk(name), fallback)

    private fun putLong(name: String, value: Long) =
        prefs.edit().putLong(pk(name), value).apply()

    // ------------------------------------------- en-têtes retenus par playlist

    /**
     * Clé d'état des hôtes pour une playlist. Le préfixe de profil de [pk]
     * isole déjà les profils entre eux ; le suffixe garde une valeur par
     * playlist, donc changer de service ne mélange pas les choix.
     */
    private fun hostStateKey(kind: String, playlistId: String = activePlaylistId): String =
        "hoststate_${kind}_" + playlistId.ifBlank { "current" }

    /**
     * Empreinte de la source dont proviennent les en-têtes mémorisés : mode,
     * adresse du portail (ou du fichier), compte Xtream et MAC Stalker. Changer
     * l'URL d'une playlist ou son MAC rend l'état de l'ancien portail caduc,
     * au lieu de rejouer ses en-têtes sur le nouveau et de récolter un 401.
     */
    private fun sourceFingerprint(): String {
        val raw = when (sourceMode) {
            MODE_XTREAM -> "xtream|" + xtreamHost.trim().trimEnd('/').lowercase() +
                "|" + xtreamUser.trim()
            MODE_STALKER -> "stalker|" + stalkerUrl.trim().trimEnd('/').lowercase() +
                "|" + stalkerMac.trim().lowercase()
            else -> "m3u|" + playlistUrl.trim()
        }
        return runCatching {
            java.security.MessageDigest.getInstance("SHA-256")
                .digest(raw.toByteArray())
                .joinToString("") { "%02x".format(it) }
        }.getOrDefault(raw)
    }

    /**
     * L'état d'hôtes enregistré correspond-il à la source actuelle ? Après un
     * changement de portail ou de MAC dans la playlist, la réponse est non et
     * l'état est effacé : les tables repartent vides pour la nouvelle source.
     */
    /** Empreinte de la source active : change dès que le portail ou le compte change. */
    fun activeSourceFingerprint(): String = sourceFingerprint()

    private fun hostStateReadable(): Boolean {
        val current = runCatching { str(hostStateKey("source")) == sourceFingerprint() }
            .getOrDefault(false)
        if (current) return true
        prefs.edit()
            .remove(pk(hostStateKey("auth")))
            .remove(pk(hostStateKey("headers")))
            .remove(pk(hostStateKey("modes")))
            .remove(pk(hostStateKey("source")))
            .apply()
        return false
    }

    /** Choix de jeton par hôte de stockage (0 = sans, 1 = avec) de la playlist active. */
    fun readStorageAuth(): Map<String, Int> = if (!hostStateReadable()) emptyMap() else runCatching {
        val type = object : TypeToken<Map<String, Int>>() {}.type
        gson.fromJson<Map<String, Int>>(str(hostStateKey("auth")), type)
    }.getOrNull().orEmpty()

    fun writeStorageAuth(value: Map<String, Int>) {
        prefs.edit()
            .putString(pk(hostStateKey("source")), sourceFingerprint())
            .putString(pk(hostStateKey("auth")), gson.toJson(value))
            .apply()
    }

    /** En-têtes stables annoncés par le portail, par hôte de stockage. */
    fun readStreamHeaders(): Map<String, Map<String, String>> =
        if (!hostStateReadable()) emptyMap() else runCatching {
            val type = object : TypeToken<Map<String, Map<String, String>>>() {}.type
            gson.fromJson<Map<String, Map<String, String>>>(str(hostStateKey("headers")), type)
        }.getOrNull().orEmpty()

    fun writeStreamHeaders(value: Map<String, Map<String, String>>) {
        prefs.edit()
            .putString(pk(hostStateKey("source")), sourceFingerprint())
            .putString(pk(hostStateKey("headers")), gson.toJson(value))
            .apply()
    }

    /** Jeu d'en-têtes média retenu par hôte (0 = complet, 1 = sans cookie, 2 = minimal). */
    fun readMediaModes(): Map<String, Int> = if (!hostStateReadable()) emptyMap() else runCatching {
        val type = object : TypeToken<Map<String, Int>>() {}.type
        gson.fromJson<Map<String, Int>>(str(hostStateKey("modes")), type)
    }.getOrNull().orEmpty()

    fun writeMediaModes(value: Map<String, Int>) {
        prefs.edit()
            .putString(pk(hostStateKey("source")), sourceFingerprint())
            .putString(pk(hostStateKey("modes")), gson.toJson(value))
            .apply()
    }

    private fun strSet(name: String): MutableSet<String> {
        ensureCaches()
        val key = pk(name)
        setCache[key]?.let { return it }
        val stored = prefs.getStringSet(key, emptySet())
        val value: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
        if (!stored.isNullOrEmpty()) value.addAll(stored)
        setCache[key] = value
        return value
    }

    private fun putStrSet(name: String, value: Set<String>) {
        ensureCaches()
        val key = pk(name)
        val copy: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
        copy.addAll(value)
        setCache[key] = copy
        prefs.edit().putStringSet(key, HashSet(copy)).apply()
    }

    private inline fun <reified T> readList(key: String, fallback: List<T>): List<T> =
        runCatching {
            val type = TypeToken.getParameterized(List::class.java, T::class.java).type
            gson.fromJson<List<T>>(str(key), type) ?: fallback
        }.getOrDefault(fallback)

    private fun writeList(key: String, value: List<*>) =
        putStr(key, gson.toJson(value))

    private fun readStrMap(key: String): MutableMap<String, String> {
        ensureCaches()
        val cacheKey = pk(key)
        mapCache[cacheKey]?.let { return it }
        val map = java.util.concurrent.ConcurrentHashMap<String, String>()
        strSet(key).forEach { entry ->
            val name = entry.substringBefore('=')
            if (name.isNotBlank()) map[name] = entry.substringAfter('=', "")
        }
        mapCache[cacheKey] = map
        return map
    }

    private fun writeStrMap(key: String, value: Map<String, String>) {
        ensureCaches()
        val copy = java.util.concurrent.ConcurrentHashMap<String, String>()
        copy.putAll(value)
        mapCache[pk(key)] = copy
        putStrSet(key, copy.map { "${it.key}=${it.value}" }.toSet())
    }

    // ------------------------------------------------------------ playlists

    var playlists: List<PlaylistConfig>
        get() = readList("playlists", emptyList())
        set(value) = writeList("playlists", value)

    var activePlaylistId: String
        get() = str("activePlaylistId")
        set(value) = putStr("activePlaylistId", value)

    val activePlaylist: PlaylistConfig?
        get() = playlists.firstOrNull { it.id == activePlaylistId }

    private fun cacheFile(name: String): String = cacheFile(name, activePlaylistId)

    /**
     * Nom de fichier du cache d'une playlist précise. Le nom est explicite pour
     * qu'un chargement terminé après un changement de source écrive dans le
     * cache de l'IPTV qui l'a fourni, jamais dans celui de la nouvelle.
     */
    private fun cacheFile(name: String, playlistId: String): String {
        val suffix = playlistId.takeIf { it.isNotBlank() }?.let { "_$it" } ?: ""
        if (suffix.isEmpty()) return name
        val dot = name.lastIndexOf('.')
        return if (dot <= 0) "$name$suffix"
        else name.substring(0, dot) + suffix + name.substring(dot)
    }

    fun activatePlaylist(id: String) {
        val playlist = playlists.firstOrNull { it.id == id } ?: return
        activePlaylistId = playlist.id
        sourceMode = playlist.mode
        playlistUrl = playlist.url
        epgUrl = playlist.epgUrl
        xtreamHost = playlist.host
        xtreamUser = playlist.user
        xtreamPass = playlist.pass
        stalkerUrl = playlist.stalkerUrl
        stalkerMac = playlist.mac
    }

    /**
     * Enregistre la configuration source courante dans la liste des playlists.
     *
     * Le serveur décrit est d'abord cherché parmi les playlists déjà
     * enregistrées : s'il correspond à l'une d'elles, cette entrée est mise à
     * jour (nom, adresse du guide) sans toucher aux autres. Sinon une NOUVELLE
     * playlist est ajoutée et activée : la précédente reste dans la liste avec
     * ses chaînes, son guide et son catalogue en cache. Avant, remplacer la
     * source écrasait l'entrée active et l'ancien abonnement disparaissait.
     */
    fun saveCurrentSource(name: String? = null): PlaylistConfig {
        val cleanName = name?.trim()?.takeIf { it.isNotBlank() }
        val candidate = PlaylistConfig(
            id = "",
            name = cleanName ?: defaultPlaylistName(),
            mode = sourceMode,
            url = playlistUrl,
            epgUrl = epgUrl,
            host = xtreamHost,
            user = xtreamUser,
            pass = xtreamPass,
            stalkerUrl = stalkerUrl,
            mac = stalkerMac
        )
        val existing = playlists.firstOrNull { sameSource(it, candidate) }
        if (existing != null) {
            val updated = candidate.copy(id = existing.id, name = cleanName ?: existing.name)
            playlists = playlists.map { if (it.id == updated.id) updated else it }
            if (activePlaylistId != updated.id) activatePlaylist(updated.id)
            return updated
        }
        val created = candidate.copy(id = UUID.randomUUID().toString().take(8))
        playlists = playlists + created
        activePlaylistId = created.id
        return created
    }

    /**
     * Ajoute une playlist déjà constituée (import JSON/TXT, télécommande web).
     * Renvoie null si elle est déjà présente à l'identique.
     */
    fun addPlaylist(config: PlaylistConfig): PlaylistConfig? {
        val candidate = config.copy(id = config.id.ifBlank { UUID.randomUUID().toString().take(8) })
        if (playlists.any { sameSource(it, candidate) }) return null
        playlists = playlists + candidate
        return candidate
    }

    /** Même serveur déjà enregistré (même mode et même adresse/identifiants). */
    fun sameSource(a: PlaylistConfig, b: PlaylistConfig): Boolean =
        a.mode == b.mode && when (a.mode) {
            MODE_XTREAM -> a.host.trim().trimEnd('/') == b.host.trim().trimEnd('/') &&
                a.user == b.user
            MODE_STALKER -> a.stalkerUrl.trim().trimEnd('/') == b.stalkerUrl.trim().trimEnd('/') &&
                a.normalizedMac() == b.normalizedMac()
            else -> a.url.trim() == b.url.trim()
        }

    private fun PlaylistConfig.normalizedMac(): String = mac.trim().lowercase()

    fun renamePlaylist(id: String, name: String) {
        playlists = playlists.map { if (it.id == id) it.copy(name = name) else it }
    }

    /** Met à jour une playlist existante par son identifiant (sans créer de doublon). */
    fun savePlaylist(updated: PlaylistConfig) {
        val exists = playlists.any { it.id == updated.id }
        playlists = if (exists) {
            playlists.map { if (it.id == updated.id) updated else it }
        } else {
            playlists + updated
        }
    }

    fun deletePlaylist(id: String) {
        playlists = playlists.filterNot { it.id == id }
        prefs.edit()
            .remove(pk(hostStateKey("auth", id)))
            .remove(pk(hostStateKey("headers", id)))
            .remove(pk(hostStateKey("modes", id)))
            .remove(pk(hostStateKey("source", id)))
            .apply()
        listOf("channels2", "homechannels", "epg2", "vod_movie", "vod_series")
            .forEach { base -> runCatching { File(dir, "${base}_$id.json").delete() } }
        dir.listFiles()
            ?.filter { it.name.startsWith("vodcat_") && it.name.endsWith("_$id.json") }
            ?.forEach { file -> runCatching { file.delete() } }
        if (activePlaylistId == id) {
            val next = playlists.firstOrNull()
            if (next != null) activatePlaylist(next.id) else {
                activePlaylistId = ""
                sourceMode = MODE_M3U
                playlistUrl = ""
                epgUrl = ""
                xtreamHost = ""
                xtreamUser = ""
                xtreamPass = ""
                stalkerUrl = ""
                stalkerMac = ""
            }
        }
    }

    private fun defaultPlaylistName(): String = when (sourceMode) {
        MODE_XTREAM -> xtreamHost.ifBlank { "Xtream" }
        MODE_STALKER -> "Portail Stalker"
        else -> playlistUrl.substringBefore('?').substringAfterLast('/').ifBlank { "Playlist M3U" }
    }

    /** Nombre de chaînes/films/séries mis en cache pour la playlist active. */
    fun counts(): Triple<Int, Int, Int> =
        Triple(loadChannels().size, loadVod(VodItem.KIND_MOVIE).size, loadVod(VodItem.KIND_SERIES).size)

    // --------------------------------------------------------- configuration

    var sourceMode: String
        get() = str("sourceMode", MODE_M3U)
        set(value) = putStr("sourceMode", value)

    var playlistUrl: String
        get() = str("playlistUrl")
        set(value) = putStr("playlistUrl", value)

    var epgUrl: String
        get() = str("epgUrl")
        set(value) = putStr("epgUrl", value)

    var xtreamHost: String
        get() = str("xtreamHost")
        set(value) = putStr("xtreamHost", value)

    var xtreamUser: String
        get() = str("xtreamUser")
        set(value) = putStr("xtreamUser", value)

    var xtreamPass: String
        get() = str("xtreamPass")
        set(value) = putStr("xtreamPass", value)

    var stalkerUrl: String
        get() = str("stalkerUrl")
        set(value) = putStr("stalkerUrl", value)

    var stalkerMac: String
        get() = str("stalkerMac")
        set(value) = putStr("stalkerMac", value)

    /** MAC stable suggérée, dérivée de l'identifiant de l'appareil. */
    val suggestedMac: String
        get() {
            val raw = runCatching {
                Settings.Secure.getString(app.contentResolver, Settings.Secure.ANDROID_ID)
            }.getOrNull() ?: "novatv"
            val hex = String.format(Locale.US, "%08X", raw.hashCode())
            return "00:1A:79:${hex.substring(0, 2)}:${hex.substring(2, 4)}:${hex.substring(4, 6)}"
        }

    val effectiveMac: String
        get() = stalkerMac.ifBlank { suggestedMac }

    /** Date de la dernière mise à jour, propre à chaque IPTV. */
    var lastRefresh: Long
        get() = long(playlistPref("lastRefresh"))
        set(value) = putLong(playlistPref("lastRefresh"), value)

    var resizeMode: Int
        get() = int("resizeMode")
        set(value) = putInt("resizeMode", value)

    val hasSource: Boolean
        get() = when (sourceMode) {
            MODE_XTREAM -> xtreamHost.isNotBlank() && xtreamUser.isNotBlank()
            MODE_STALKER -> stalkerUrl.isNotBlank()
            else -> playlistUrl.isNotBlank()
        }

    // ------------------------------------------------------------- parental

    var parentalEnabled: Boolean
        get() = bool("parentalEnabled")
        set(value) = putBool("parentalEnabled", value)

    var parentalPin: String
        get() = str("parentalPin")
        set(value) = putStr("parentalPin", value)

    var lockAdult: Boolean
        get() = bool("lockAdult", true)
        set(value) = putBool("lockAdult", value)

    /**
     * Aperçu vidéo (mini-player) de l'onglet TV. À désactiver sur une box qui
     * rame : le panneau reste en place avec le logo, le nom et la description.
     */
    var tvMiniPlayer: Boolean
        get() = bool("tvMiniPlayer", true)
        set(value) = putBool("tvMiniPlayer", value)

    /** Son de l'aperçu vidéo (mini-player) de l'onglet TV. Muet par défaut. */
    var tvMiniPlayerMuted: Boolean
        get() = bool("tvMiniPlayerMuted", true)
        set(value) = putBool("tvMiniPlayerMuted", value)

    /** Masque chaînes, groupes, films et séries pour adultes dans toute l'app. */
    var hideAdult: Boolean
        get() = bool("hideAdult", true)
        set(value) = putBool("hideAdult", value)

    var lockedGroups: MutableSet<String>
        get() = scopedSet("lockedGroups")
        set(value) { putStrSet(playlistPref("lockedGroups"), value) }

    var lockedChannels: MutableSet<String>
        get() = scopedSet("lockedChannels")
        set(value) { putStrSet(playlistPref("lockedChannels"), value) }

    // ---------------------------------------------------------------- cache

    var activeRecPath: String
        get() = str("activeRecPath")
        set(value) = putStr("activeRecPath", value)

    var activeRecName: String
        get() = str("activeRecName")
        set(value) = putStr("activeRecName", value)

    var activeRecStart: Long
        get() = long("activeRecStart")
        set(value) = putLong("activeRecStart", value)

    var favorites: MutableSet<String>
        get() = scopedSet("favorites")
        set(value) { putStrSet(playlistPref("favorites"), value) }

    /** Favoris enregistrés, toutes IPTV confondues (usage interne). */
    private fun rawFavoriteVod(): List<VodItem> = readList("favoriteVod", emptyList())

    /**
     * Films et séries favoris de l'IPTV active seulement : un titre gardé
     * depuis un autre abonnement n'est plus affiché dans ★ Favoris.
     */
    var favoriteVod: List<VodItem>
        get() = filterActiveSource(rawFavoriteVod())
        set(value) = writeList("favoriteVod", value)

    fun isVodFavorite(id: String): Boolean = favoriteVod.any { it.id == id }

    /** Ajoute ou retire un titre des favoris ; renvoie true s'il vient d'être ajouté. */
    fun toggleVodFavorite(item: VodItem): Boolean {
        val raw = rawFavoriteVod()
        val tagged = item.withSource(activePlaylistId)
        val added = raw.none { it.id == tagged.id && it.kind == tagged.kind }
        writeList(
            "favoriteVod",
            if (added) listOf(tagged) + raw
            else raw.filterNot { it.id == tagged.id && it.kind == tagged.kind }
        )
        return added
    }

    /** Marque un titre avec l'IPTV qui le fournit (une seule fois). */
    private fun VodItem.withSource(id: String): VodItem =
        if (!sourceId.isNullOrBlank() || id.isBlank()) this else copy(sourceId = id)

    /** Ne garde que les titres de l'IPTV active (favoris, historique VOD). */
    private fun filterActiveSource(list: List<VodItem>): List<VodItem> {
        if (list.isEmpty()) return list
        val pid = activePlaylistId
        // Aucun catalogue n'est lu ici : cette liste est affichée sur le fil
        // principal (★ Favoris, « Reprendre la lecture »). Tant que la
        // répartition n'a pas marqué les anciens titres, ils restent visibles
        // pour l'IPTV active au lieu d'être relus depuis le cache disque.
        val pending = !bool(CONTENT_MIGRATED_KEY)
        return list.filter { item ->
            if (!item.sourceId.isNullOrBlank()) item.sourceId == pid
            else pending || pid.isBlank()
        }
    }

    var myList: MutableSet<String>
        get() = scopedSet("myList")
        set(value) { putStrSet(playlistPref("myList"), value) }

    var recents: List<String>
        get() = scopedList("recents")
        set(value) = writeList(playlistPref("recents"), value)

    var hiddenChannels: MutableSet<String>
        get() = scopedSet("hiddenChannels")
        set(value) { putStrSet(playlistPref("hiddenChannels"), value) }

    /** Affectation manuelle d'une source EPG à une chaîne : id de chaîne → clé EPG. */
    var channelEpg: MutableMap<String, String>
        get() = scopedStrMap("channelEpg")
        set(value) = writeStrMap(playlistPref("channelEpg"), value)

    /** Nom personnalisé d'une chaîne (renommage) : id → nom. Vide = nom d'origine. */
    var channelNames: MutableMap<String, String>
        get() = scopedStrMap("channelNames")
        set(value) = writeStrMap(playlistPref("channelNames"), value)

    fun setChannelName(id: String, name: String) {
        if (id.isBlank()) return
        val map = channelNames
        if (name.isBlank()) map.remove(id) else map[id] = name
        channelNames = map
    }

    /** Temps de visionnage cumulé par chaîne, en millisecondes. */
    var watchTime: MutableMap<String, Long>
        get() = scopedStrMap("watchTime")
            .mapNotNull { (id, value) -> value.toLongOrNull()?.let { id to it } }
            .toMap().toMutableMap()
        set(value) = writeStrMap(playlistPref("watchTime"), value.mapValues { it.value.toString() })

    fun addWatchTime(channelId: String, millis: Long) {
        if (millis <= 0L) return
        val map = watchTime
        map[channelId] = (map[channelId] ?: 0L) + millis
        watchTime = map
    }

    // --------------------------------------------------------- groupe/chaîne

    /** Réglages de catégories, propres à l'IPTV active (masquage, favoris seuls, tri). */
    var groupPrefs: MutableMap<String, GroupPref>
        get() {
            ensureCaches()
            val name = playlistPref("groupPrefs")
            val key = pk(name)
            groupPrefsCache?.let { if (groupPrefsCacheKey == key) return it }
            val map = java.util.concurrent.ConcurrentHashMap<String, GroupPref>()
            runCatching {
                gson.fromJson<Map<String, GroupPref>>(
                    scopedJson("groupPrefs"),
                    object : TypeToken<Map<String, GroupPref>>() {}.type
                )
            }.getOrNull()?.let { map.putAll(it) }
            groupPrefsCache = map
            groupPrefsCacheKey = key
            return map
        }
        set(value) {
            ensureCaches()
            val name = playlistPref("groupPrefs")
            val copy = java.util.concurrent.ConcurrentHashMap<String, GroupPref>()
            copy.putAll(value)
            groupPrefsCache = copy
            groupPrefsCacheKey = pk(name)
            putStr(name, gson.toJson(copy))
        }

    fun groupPref(group: String): GroupPref = groupPrefs[group] ?: GroupPref()

    fun saveGroupPref(group: String, pref: GroupPref) {
        val map = groupPrefs
        map[group] = pref
        groupPrefs = map
    }

    var hiddenGroups: MutableSet<String>
        get() = groupPrefs.filterValues { it.hidden }.keys.toMutableSet()
        set(value) {
            val map = groupPrefs
            value.forEach { map[it] = (map[it] ?: GroupPref()).copy(hidden = true) }
            map.keys.filterNot { value.contains(it) }.forEach { key ->
                map[key] = (map[key] ?: GroupPref()).copy(hidden = false)
            }
            groupPrefs = map
        }

    // ----------------------------------------------------------- EPG / guide

    var epgDays: Int
        get() = int("epgDays", 3)
        set(value) = putInt("epgDays", value)

    var epgStoreDesc: Boolean
        get() = bool("epgStoreDesc", true)
        set(value) = putBool("epgStoreDesc", value)

    var epgIntervalHrs: Int
        get() = int("epgIntervalHrs", 12)
        set(value) = putInt("epgIntervalHrs", value)

    var epgOnStart: Boolean
        get() = bool("epgOnStart", true)
        set(value) = putBool("epgOnStart", value)

    var epgOnPlaylistChange: Boolean
        get() = bool("epgOnPlaylistChange", false)
        set(value) = putBool("epgOnPlaylistChange", value)

    /** Dernier essai de guide public de secours, pour ne pas le retélécharger sans cesse. */
    var lastFallbackEpg: Long
        get() = long("lastFallbackEpg")
        set(value) = putLong("lastFallbackEpg", value)

    /** Dernier film proposé dans « À l'affiche » : le démarrage suivant en change. */
    var featuredFilmId: String
        get() = str("featuredFilmId")
        set(value) = putStr("featuredFilmId", value)

    /** Catégorie du rail « Films par catégorie » de l'accueil ("" = rotation auto). */
    var homeMovieCategory: String
        get() = str("homeMovieCategory")
        set(value) = putStr("homeMovieCategory", value)

    /** Catégorie du rail « Séries par catégorie » de l'accueil ("" = rotation auto). */
    var homeSeriesCategory: String
        get() = str("homeSeriesCategory")
        set(value) = putStr("homeSeriesCategory", value)

    /** Rails masqués de l'accueil (« Personnaliser les rails ») ; vide = tous visibles. */
    var homeHiddenRails: MutableSet<String>
        get() = strSet(pk("homeHiddenRails"))
        set(value) { putStrSet(pk("homeHiddenRails"), value) }

    /** Catégorie (bouquet) choisie sur l'écran TV, réaffichée à l'ouverture. */
    var tvGroup: String
        get() = str("tvGroup")
        set(value) = putStr("tvGroup", value)

    /** Titres du « Top 100 du moment » retenus du site de classement, par type. */
    fun readTopChart(kind: String): List<String> = runCatching {
        val type = object : TypeToken<List<String>>() {}.type
        gson.fromJson<List<String>>(str("topChart_$kind"), type)
    }.getOrNull().orEmpty()

    /** Heure de récupération du classement, pour ne pas le redemander à chaque accueil. */
    fun topChartAt(kind: String): Long = long("topChartAt_$kind")

    fun writeTopChart(kind: String, titles: List<String>) {
        prefs.edit()
            .putString(pk("topChart_$kind"), gson.toJson(titles))
            .putLong(pk("topChartAt_$kind"), System.currentTimeMillis())
            .apply()
    }

    /** Titres du classement IMDb (moviemeter) du moment, par type. */
    fun readMoviemeter(kind: String): List<String> = runCatching {
        val type = object : TypeToken<List<String>>() {}.type
        gson.fromJson<List<String>>(str("moviemeter_$kind"), type)
    }.getOrNull().orEmpty()

    /** Heure de récupération du classement IMDb moviemeter. */
    fun moviemeterAt(kind: String): Long = long("moviemeterAt_$kind")

    fun writeMoviemeter(kind: String, titles: List<String>) {
        prefs.edit()
            .putString(pk("moviemeter_$kind"), gson.toJson(titles))
            .putLong(pk("moviemeterAt_$kind"), System.currentTimeMillis())
            .apply()
    }

    fun epgUpdateDue(): Boolean {
        if (epgIntervalHrs <= 0) return false
        val elapsed = System.currentTimeMillis() - lastRefresh
        return elapsed > epgIntervalHrs * 60L * 60L * 1000L
    }

    // ------------------------------------------------------------ lecture

    /** 0 = petit, 1 = moyen, 2 = grand, 3 = très grand. */
    var bufferLevel: Int
        get() = int("bufferLevel", 1)
        set(value) {
            putInt("bufferLevel", value)
            // Choix manuel : le budget mémoire ne doit plus réduire ce tampon.
            putBool("bufferExplicit", true)
        }

    /** Vrai si l'utilisateur a choisi lui-même le buffer anti-coupure. */
    val bufferExplicit: Boolean
        get() = bool("bufferExplicit", false)

    var autoFrameRate: Boolean
        get() = bool("autoFrameRate")
        set(value) = putBool("autoFrameRate", value)

    var audioPassthrough: Boolean
        get() = bool("audioPassthrough")
        set(value) = putBool("audioPassthrough", value)

    var selectSurround: Boolean
        get() = bool("selectSurround")
        set(value) = putBool("selectSurround", value)

    var externalPlayer: Boolean
        get() = bool("externalPlayer")
        set(value) = putBool("externalPlayer", value)

    /** "auto", "hardware" ou "software". */
    var videoDecoder: String
        get() = str("videoDecoder", "auto")
        set(value) = putStr("videoDecoder", value)

    /** "auto", "hardware" ou "software". */
    var audioDecoder: String
        get() = str("audioDecoder", "auto")
        set(value) = putStr("audioDecoder", value)

    var skipSec: Int
        get() = int("skipSec", 10)
        set(value) = putInt("skipSec", value)

    /**
     * Définition des tuiles du multi-écrans : [MULTI_QUALITY_AUTO] borne à 720p
     * dès trois flux, [MULTI_QUALITY_1080P] garde la HD, [MULTI_QUALITY_ORIGINAL]
     * laisse le flux tel que le fournisseur l'envoie.
     */
    var multiQuality: Int
        get() = int("multiQuality", MULTI_QUALITY_AUTO)
        set(value) = putInt("multiQuality", value.coerceIn(0, 2))

    /** Relance automatique après une coupure (lecteur simple et tuiles du multi-écrans). */
    var reconnectAuto: Boolean
        get() = bool("reconnectAuto", true)
        set(value) = putBool("reconnectAuto", value)

    /** Relances avant abandon : 0 = illimité, sinon 3, 5, 10 ou 20. */
    var reconnectAttempts: Int
        get() = int("reconnectAttempts", 0)
        set(value) = putInt("reconnectAttempts", value.coerceIn(0, 20))

    /** Noms utilisés par le multi-écrans : mêmes réglages que le lecteur simple. */
    var multiReconnect: Boolean
        get() = reconnectAuto
        set(value) { reconnectAuto = value }

    var multiReconnectAttempts: Int
        get() = reconnectAttempts
        set(value) { reconnectAttempts = value }

    /**
     * Priorité de lecture : "stable" privilégie la continuité (tampon plus large,
     * démarrage un peu plus lent), "low" la faible latence du direct.
     */
    var livePriority: String
        get() = str("livePriority", "stable")
        set(value) = putStr("livePriority", if (value == "low") "low" else "stable")

    /**
     * Tampon de départ global, en secondes : 0 (aucun), 10, 20, 30, 40, 60 ou
     * 90 s (1 min 30). Le direct attend ce délai avant la première image (plus
     * la réserve DVR), et un film/épisode charge la même avance avant lecture.
     * Chaque chaîne ou film peut aussi avoir son propre retard via [retardFor].
     */
    var startRetardSec: Int
        get() {
            val stored = int(START_RETARD_KEY, -1)
            if (stored >= 0) {
                if (stored in START_RETARD_SET) return stored
                // Migration des anciennes valeurs (6, 15, 45, 120…) vers le palier proche.
                return when {
                    stored == 0 -> 0
                    stored <= 15 -> 10
                    stored <= 25 -> 20
                    stored <= 35 -> 30
                    stored <= 50 -> 40
                    stored <= 75 -> 60
                    else -> 90
                }
            }
            if (!bool("startRetard", true)) return 0
            // 10 s par défaut : démarrage fluide avec coussin anti-coupure.
            return 10
        }
        set(value) {
            putInt(
                START_RETARD_KEY,
                if (value in START_RETARD_SET) value else value.coerceIn(0, 90)
            )
            // Choix manuel : le retard auto du soir ne doit plus l'augmenter.
            putBool(START_RETARD_EXPLICIT_KEY, true)
        }

    /** Vrai si l'utilisateur a choisi lui-même le retard global. */
    val startRetardExplicit: Boolean
        get() = bool(START_RETARD_EXPLICIT_KEY, false) || int(START_RETARD_KEY, -1) >= 0

    /** Retard personnalisé par chaîne / film / série (clé = id). */
    private fun loadRetardMap(): MutableMap<String, Int> {
        val raw = str(CHANNEL_RETARD_KEY, "")
        if (raw.isBlank()) return mutableMapOf()
        return runCatching {
            val type = object : TypeToken<MutableMap<String, Int>>() {}.type
            Gson().fromJson<MutableMap<String, Int>>(raw, type) ?: mutableMapOf()
        }.getOrDefault(mutableMapOf())
    }

    /** Retard effectif pour une chaîne ou un film : override local, sinon global. */
    fun retardFor(key: String): Int {
        if (key.isBlank()) return startRetardSec
        val custom = loadRetardMap()[key] ?: return startRetardSec
        return custom.coerceIn(0, 90)
    }

    /** Vrai si cette chaîne / ce film dispose d'un retard personnalisé. */
    fun hasRetardOverride(key: String): Boolean =
        key.isNotBlank() && loadRetardMap().containsKey(key)

    /** Enregistre (ou efface si null) le retard personnalisé d'une chaîne / d'un film. */
    fun setRetardFor(key: String, sec: Int?) {
        if (key.isBlank()) return
        val map = loadRetardMap()
        if (sec == null) map.remove(key) else map[key] = sec.coerceIn(0, 90)
        putStr(CHANNEL_RETARD_KEY, Gson().toJson(map))
    }

    /** Retard Auto Soirée (18h-00h) : pré-charge adaptative élastique sur films/séries & live. */
    var autoEveningRetard: Boolean
        get() = bool("autoEveningRetard", true)
        set(value) = putBool("autoEveningRetard", value)

    /** Bouclier Anti-Bridage FAI (DoH IPv4 + camouflage UA non-auth + TCP Boost). */
    var antiBridageShield: Boolean
        get() = bool("antiBridageShield", true)
        set(value) {
            putBool("antiBridageShield", value)
            com.novatv.player.util.Doh.clearCache()
        }

    /** Préférer HEVC / H.265 en soirée (18h-00h) : ~40 % de débit économisé. */
    var preferHevcEvening: Boolean
        get() = bool("preferHevcEvening", true)
        set(value) = putBool("preferHevcEvening", value)

    /** Tunneling matériel Audio/Vidéo (Mi Box S, optionnel). */
    var hardwareTunneling: Boolean
        get() = bool("hardwareTunneling", false)
        set(value) = putBool("hardwareTunneling", value)

    /** Proxy HTTP / SOCKS5 optionnel (anti-bridage peering FAI). */
    var proxyEnabled: Boolean
        get() = bool("proxyEnabled", false)
        set(value) = putBool("proxyEnabled", value)

    /** Type de proxy : "http" ou "socks". */
    var proxyType: String
        get() = str("proxyType", "http").lowercase(Locale.ROOT).let {
            if (it == "socks") "socks" else "http"
        }
        set(value) = putStr("proxyType", if (value.equals("socks", true)) "socks" else "http")

    /** Hôte du proxy (IP ou domaine). */
    var proxyHost: String
        get() = str("proxyHost", "").trim()
        set(value) = putStr("proxyHost", value.trim())

    /** Port du proxy (1..65535). */
    var proxyPort: Int
        get() = int("proxyPort", 0).coerceIn(0, 65535)
        set(value) = putInt("proxyPort", value.coerceIn(0, 65535))

    /** Proxy actif prêt pour OkHttp (sans résolution DNS bloquante). */
    fun activeProxy(): java.net.Proxy? {
        if (!proxyEnabled) return null
        val host = proxyHost
        val port = proxyPort
        if (host.isBlank() || port !in 1..65535) return null
        val type = if (proxyType == "socks") java.net.Proxy.Type.SOCKS else java.net.Proxy.Type.HTTP
        return java.net.Proxy(type, java.net.InetSocketAddress.createUnresolved(host, port))
    }

    /** Régulateur continu PID (0,90× ↔ 1,03×) en mode soirée. */
    var smoothPidSpeed: Boolean
        get() = bool("smoothPidSpeed", true)
        set(value) = putBool("smoothPidSpeed", value)

    /** Apprentissage local du débit réel par hôte CDN et heure (0..23). */
    var cdnHourlyRaw: String
        get() = str("cdnHourlyRaw", "")
        set(value) = putStr("cdnHourlyRaw", value)

    /** File de pré-téléchargement nocturne « Regarder ce soir » (03h–11h). */
    fun eveningPrepQueue(): List<com.novatv.player.playback.EveningPrepItem> = runCatching {
        val raw = str("eveningPrepQueue", "")
        if (raw.isBlank()) emptyList()
        else gson.fromJson<List<com.novatv.player.playback.EveningPrepItem>>(
            raw,
            object : TypeToken<List<com.novatv.player.playback.EveningPrepItem>>() {}.type
        ) ?: emptyList()
    }.getOrDefault(emptyList())

    fun saveEveningPrepQueue(items: List<com.novatv.player.playback.EveningPrepItem>) {
        putStr("eveningPrepQueue", gson.toJson(items.take(12)))
    }

    fun enqueueEveningPrep(item: com.novatv.player.playback.EveningPrepItem) {
        val list = eveningPrepQueue().toMutableList()
        list.removeAll { it.vodId.isNotBlank() && it.vodId == item.vodId }
        list.add(item)
        saveEveningPrepQueue(list)
    }

    /** Mode DNS : "smart", "cloudflare", "google", "quad9", "system". */
    var dnsMode: String
        get() = str("dnsMode", "smart")
        set(value) {
            putStr("dnsMode", value)
            com.novatv.player.util.Doh.clearCache()
        }

    /** Thème : "dark", "oled", "auto". */
    var appTheme: String
        get() = str("appTheme", "dark")
        set(value) = putStr("appTheme", value)

    /** Couleur d'accent : "blue", "cyan", "violet", "gold", "green", "red". */
    var appAccent: String
        get() = str("appAccent", "blue")
        set(value) = putStr("appAccent", value)

    /** Mode OLED anti burn-in. */
    var oledMode: Boolean
        get() = bool("oledMode", false)
        set(value) = putBool("oledMode", value)

    /** Vrai si un retard de départ est demandé. */
    val startRetard: Boolean get() = startRetardSec > 0

    /** Réseau non mesuré (fibre, Ethernet) : une petite avance suffit. */
    private fun unmeteredNetwork(): Boolean = runCatching {
        val cm = deviceContext.getSystemService(Context.CONNECTIVITY_SERVICE)
            as? android.net.ConnectivityManager
        val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
        caps?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true
    }.getOrDefault(false)

    /**
     * Change de règle d'affiche : le cache d'images est vidé une fois pour que
     * les anciennes vignettes ne restent pas affichées. Renvoie true au premier
     * passage de cette version.
     */
    fun migrateImageCacheEpoch(): Boolean {
        val current = 2
        if (int("imageCacheEpoch", 0) >= current) return false
        putInt("imageCacheEpoch", current)
        return true
    }

    /** Mode soirée : lecture à 0,90× pour absorber les micro-coupures. */
    var eveningMode: Boolean
        get() = bool("eveningMode", false)
        set(value) = putBool("eveningMode", value)

    /** Mode appareil à mémoire limitée (Mi Box S et équivalents) : tampon réduit et aperçus coupés. */
    var lowEndMode: Boolean
        get() = bool("lowEndMode", lowRamDevice)
        set(value) = putBool("lowEndMode", value)

    /** Mode économie : moins d'aperçus, tampon minimal, animations réduites. */
    var ecoMode: Boolean
        get() = bool("ecoMode", false)
        set(value) = putBool("ecoMode", value)

    /** Bascule seule vers une autre source après deux coupures du même flux. */
    var autoFailover: Boolean
        get() = bool("autoFailover", true)
        set(value) = putBool("autoFailover", value)

    /** Téléchargements simultanés : 1 par défaut (box), 2 sur appareil rapide. */
    var downloadParallel: Int
        get() = int("downloadParallel", if (lowRamDevice) 1 else 2).coerceIn(1, 2)
        set(value) = putInt("downloadParallel", value.coerceIn(1, 2))

    /** Support des téléchargements : "internal" ou "external" (clé USB). */
    var downloadStorage: String
        get() = str("downloadStorage", "internal")
        set(value) = putStr("downloadStorage", if (value == "external") "external" else "internal")

    /** Langue de sous-titres retenue (code ISO, vide = choix du flux). */
    var subtitleLang: String
        get() = str("subtitleLang", "")
        set(value) = putStr("subtitleLang", value)

    /** Taille des sous-titres : 0 petit, 1 normal, 2 grand. */
    var subtitleSize: Int
        get() = int("subtitleSize", 1).coerceIn(0, 2)
        set(value) = putInt("subtitleSize", value.coerceIn(0, 2))

    /** Historique de recherche (jusqu'à 15 termes, séparés par \u001F). */
    var searchHistory: List<String>
        get() = str("searchHistory", "").split('\u001F').filter { it.isNotBlank() }.take(15)
        set(value) = putStr("searchHistory", value.take(15).joinToString("\u001F"))

    /** Définition maximale du lecteur simple (pas du multi-écrans). */
    var videoQuality: Int
        get() = int("videoQuality", QUALITY_AUTO)
        set(value) = putInt("videoQuality", value.coerceIn(0, 3))

    /** Cache disque des films et épisodes (800 Mo, éviction des plus anciens). */
    var vodCache: Boolean
        get() = bool("vodCache", true)
        set(value) = putBool("vodCache", value)

    /** Résolution DNS chiffrée (DoH), utile si le fournisseur filtre les portails. */
    var dohEnabled: Boolean
        get() = bool("dohEnabled", false)
        set(value) = putBool("dohEnabled", value)

    /** Code d'accès de la télécommande web (port 8970), créé au premier usage. */
    var remoteCode: String
        get() = str("remoteCode")
        set(value) = putStr("remoteCode", value)

    fun remoteCodeOrCreate(): String {
        val current = remoteCode
        if (current.length == 4) return current
        val code = String.format(Locale.US, "%04d", (System.currentTimeMillis() % 9000 + 1000)).take(4)
        remoteCode = code
        return code
    }

    /** Décodeur vidéo imposé à une chaîne précise : id → "auto" / "hardware" / "software". */
    var channelVideoDecoder: MutableMap<String, String>
        get() = scopedStrMap("channelVideoDecoder")
        set(value) = writeStrMap(playlistPref("channelVideoDecoder"), value)

    /** Décodeur audio imposé à une chaîne précise. */
    var channelAudioDecoder: MutableMap<String, String>
        get() = scopedStrMap("channelAudioDecoder")
        set(value) = writeStrMap(playlistPref("channelAudioDecoder"), value)

    fun videoDecoderFor(channelId: String): String =
        channelVideoDecoder[channelId] ?: videoDecoder

    fun audioDecoderFor(channelId: String): String =
        channelAudioDecoder[channelId] ?: audioDecoder

    // ---------------------------------------------------------- apparence

    var showLogos: Boolean
        get() = bool("showLogos", true)
        set(value) = putBool("showLogos", value)

    var bigText: Boolean
        get() = bool("bigText")
        set(value) = putBool("bigText", value)

    /** Chaînes de l'onglet TV en grille de vignettes plutôt qu'en rangées. */
    var channelGrid: Boolean
        get() = bool("channelGrid")
        set(value) = putBool("channelGrid", value)

    // ------------------------------------------------------------- télécommande

    var zapUpDown: Boolean
        get() = bool("zapUpDown", true)
        set(value) = putBool("zapUpDown", value)

    var menuOpensGuide: Boolean
        get() = bool("menuOpensGuide", true)
        set(value) = putBool("menuOpensGuide", value)

    var numericZap: Boolean
        get() = bool("numericZap", true)
        set(value) = putBool("numericZap", value)

    // ------------------------------------------------------ enregistrement

    var recBeforeMin: Int
        get() = int("recBeforeMin", 1)
        set(value) = putInt("recBeforeMin", value)

    var recAfterMin: Int
        get() = int("recAfterMin", 2)
        set(value) = putInt("recAfterMin", value)

    var scheduled: List<ScheduledRecord>
        get() = readList("scheduled", emptyList())
        set(value) = writeList("scheduled", value)

    fun addScheduled(record: ScheduledRecord) {
        scheduled = scheduled + record
    }

    fun removeScheduled(id: String) {
        scheduled = scheduled.filterNot { it.id == id }
    }

    fun updateScheduled(record: ScheduledRecord) {
        scheduled = scheduled.map { if (it.id == record.id) record else it }
    }

    // -------------------------------------------------------------- rappels

    var reminders: List<ReminderItem>
        get() = readList("reminders", emptyList())
        set(value) = writeList("reminders", value)

    var reminderLeadMin: Int
        get() = int("reminderLeadMin", 2)
        set(value) = putInt("reminderLeadMin", value)

    var reminderPopupSec: Int
        get() = int("reminderPopupSec", 20)
        set(value) = putInt("reminderPopupSec", value)

    /** "notify" = simple notification, "watch" = ouvre la chaîne. */
    var reminderAction: String
        get() = str("reminderAction", "notify")
        set(value) = putStr("reminderAction", value)

    var reminderWake: Boolean
        get() = bool("reminderWake", true)
        set(value) = putBool("reminderWake", value)

    fun addReminder(item: ReminderItem) {
        reminders = (reminders.filterNot { it.channelId == item.channelId && it.start == item.start }) + item
    }

    fun removeReminder(id: String) {
        reminders = reminders.filterNot { it.id == id }
    }

    fun reminderFor(channelId: String, start: Long): ReminderItem? =
        reminders.firstOrNull { it.channelId == channelId && it.start == start }

    /** true = la recherche porte sur toutes les chaînes, false = groupe courant. */
    var searchAllChannels: Boolean
        get() = bool("searchAllChannels", true)
        set(value) = putBool("searchAllChannels", value)

    // ------------------------------------------------------------------ VOD

    var vodAutoplayNext: Boolean
        get() = bool("vodAutoplayNext", true)
        set(value) = putBool("vodAutoplayNext", value)

    /** Ne lance les téléchargements que sur un réseau Wi-Fi (ou filaire). */
    var downloadWifiOnly: Boolean
        get() = bool("downloadWifiOnly", false)
        set(value) = putBool("downloadWifiOnly", value)

    /** Efface le fichier hors-ligne à la fin de la lecture. */
    var vodDeleteAfterWatch: Boolean
        get() = bool("vodDeleteAfterWatch", false)
        set(value) = putBool("vodDeleteAfterWatch", value)

    /** Derniers titres lancés depuis la fiche, pour la rangée « Reprendre la lecture ». */
    /**
     * « Reprendre la lecture » de l'IPTV active uniquement : un film lancé
     * depuis un autre abonnement ne remonte plus dans l'accueil.
     */
    var vodRecent: List<VodItem>
        get() {
            val list = filterActiveSource(readList("vodRecent", emptyList()))
            return if (hideAdult) {
                list.filterNot { Adult.matches(it.name.orEmpty(), it.category.orEmpty()) }
            } else {
                list
            }
        }
        set(value) = writeList("vodRecent", value)

    fun addVodRecent(item: VodItem) {
        val tagged = item.withSource(activePlaylistId)
        val list = rawFavoriteSourceList("vodRecent")
        list.removeAll { it.id == tagged.id && it.kind == tagged.kind }
        list.add(0, tagged)
        while (list.size > 24) list.removeAt(list.size - 1)
        writeList("vodRecent", list)
    }

    /** Toute la liste enregistrée, toutes IPTV confondues (usage interne). */
    private fun rawFavoriteSourceList(name: String): ArrayList<VodItem> =
        ArrayList(readList(name, emptyList()))

    fun removeVodRecent(id: String) {
        val kept = rawFavoriteSourceList("vodRecent").filterNot { item ->
            item.id == id && filterActiveSource(listOf(item)).isNotEmpty()
        }
        writeList("vodRecent", kept)
        setVodPosition(id, 0L)
    }

    /** Dernier épisode lancé par série (id de la série → id de l'épisode). */
    var lastEpisode: MutableMap<String, String>
        get() = readStrMap("lastEpisode")
        set(value) = writeStrMap("lastEpisode", value)

    fun lastEpisodeId(seriesId: String): String =
        if (seriesId.isBlank()) "" else lastEpisode[seriesId].orEmpty()

    fun setLastEpisode(seriesId: String, episodeId: String) {
        if (seriesId.isBlank() || episodeId.isBlank()) return
        val map = lastEpisode
        map[seriesId] = episodeId
        lastEpisode = map
    }

    /**
     * Descriptions déjà reçues du portail (id du titre → texte). Le bandeau
     * « À l'affiche » et la fiche du film gardent ainsi leur résumé quand le
     * réseau est coupé : sans ce cache, la description disparaissait.
     */
    var vodPlots: MutableMap<String, String>
        get() = readStrMap("vodPlots")
        set(value) = writeStrMap("vodPlots", value)

    fun vodPlot(id: String): String =
        if (id.isBlank()) "" else vodPlots[id].orEmpty()

    /**
     * Origine des descriptions de secours (id du titre → « IMDb en anglais »,
     * « Wikipédia en français »…). La fiche et le bandeau peuvent ainsi dire
     * d'où vient le texte, même après un redémarrage.
     */
    var vodPlotSources: MutableMap<String, String>
        get() = readStrMap("vodPlotSources")
        set(value) = writeStrMap("vodPlotSources", value)

    fun vodPlotSource(id: String): String =
        if (id.isBlank()) "" else vodPlotSources[id].orEmpty()

    fun setVodPlot(id: String, plot: String, source: String = "") {
        if (id.isBlank() || plot.isBlank()) return
        if (source.isNotBlank()) {
            val sources = vodPlotSources
            if (sources[id] != source) {
                sources[id] = source
                vodPlotSources = if (sources.size > 400) {
                    sources.entries.toList().takeLast(200).associate { it.key to it.value }
                        .toMutableMap()
                } else {
                    sources
                }
            }
        }
        val map = vodPlots
        if (map[id] == plot) return
        map[id] = plot
        // Cache borné : les préférences ne doivent pas grossir sans fin.
        vodPlots = if (map.size > 400) {
            map.entries.toList().takeLast(200).associate { it.key to it.value }.toMutableMap()
        } else {
            map
        }
    }

    /** Position de lecture d'un film ou d'un épisode, en millisecondes. */
    var vodPositions: MutableMap<String, Long>
        get() = readStrMap("vodPositions")
            .mapNotNull { (id, value) -> value.toLongOrNull()?.let { id to it } }
            .toMap().toMutableMap()
        set(value) = writeStrMap("vodPositions", value.mapValues { it.value.toString() })

    fun vodPosition(id: String): Long = vodPositions[id] ?: 0L

    fun setVodPosition(id: String, millis: Long) {
        if (id.isBlank()) return
        val map = vodPositions
        if (millis <= 0L) map.remove(id) else map[id] = millis
        vodPositions = map
    }

    /** Durée connue d'un film ou d'un épisode, pour la barre des rails d'accueil. */
    var vodDurations: MutableMap<String, Long>
        get() = readStrMap("vodDurations")
            .mapNotNull { (id, value) -> value.toLongOrNull()?.let { id to it } }
            .toMap().toMutableMap()
        set(value) = writeStrMap("vodDurations", value.mapValues { it.value.toString() })

    fun setVodDuration(id: String, millis: Long) {
        if (id.isBlank() || millis <= 0L) return
        val map = vodDurations
        map[id] = millis
        vodDurations = map
    }

    // ------------------------------------------------------------ fichiers

    private fun writeJson(name: String, value: Any) {
        runCatching {
            val file = File(dir, name)
            file.parentFile?.mkdirs()
            file.writeText(gson.toJson(value))
        }
    }

    private fun <T> readJson(name: String, type: java.lang.reflect.Type, fallback: T): T {
        return runCatching {
            val file = File(dir, name)
            if (!file.exists()) fallback
            else gson.fromJson<T>(file.readText(), type) ?: fallback
        }.getOrDefault(fallback)
    }

    /** Chaînes enregistrées dans le cache de la playlist qui les a fournies. */
    fun saveChannelsForPlaylist(list: List<Channel>, playlistId: String) =
        writeJson(cacheFile("channels2.json", playlistId), list)

    fun loadChannels(): List<Channel> {
        val primary = readJson(
            cacheFile("channels2.json"),
            object : TypeToken<List<Channel>>() {}.type,
            emptyList<Channel>()
        )
        if (primary.isNotEmpty()) return primary
        // Repli sûr : seul le cache global sans suffixe (ancienne version) est
        // relu. On n'emprunte jamais le cache d'une autre IPTV, pour ne pas
        // mélanger les chaînes entre abonnements. Le fichier est ensuite rangé
        // sous l'IPTV active.
        val target = File(dir, cacheFile("channels2.json"))
        val global = File(dir, "channels2.json")
        if (global.exists() && global.absolutePath != target.absolutePath) {
            val list = runCatching {
                gson.fromJson<List<Channel>>(global.readText(), object : TypeToken<List<Channel>>() {}.type)
            }.getOrNull().orEmpty()
            if (list.isNotEmpty()) {
                runCatching { global.copyTo(target, overwrite = false) }
                return list
            }
        }
        return emptyList()
    }

    /** Enregistre la sélection de chaînes utile à l'accueil (françaises en direct + sport). */
    fun saveHomeChannels(list: List<Channel>, playlistId: String) =
        writeJson(cacheFile("homechannels.json", playlistId), list)

    fun loadHomeChannels(): List<Channel> {
        val primary = readJson(
            cacheFile("homechannels.json"),
            object : TypeToken<List<Channel>>() {}.type,
            emptyList<Channel>()
        )
        if (primary.isNotEmpty()) return primary
        val target = File(dir, cacheFile("homechannels.json"))
        val global = File(dir, "homechannels.json")
        if (global.exists() && global.absolutePath != target.absolutePath) {
            val list = runCatching {
                gson.fromJson<List<Channel>>(global.readText(), object : TypeToken<List<Channel>>() {}.type)
            }.getOrNull().orEmpty()
            if (list.isNotEmpty()) {
                runCatching { global.copyTo(target, overwrite = false) }
                return list
            }
        }
        return emptyList()
    }

    /** Taille (ou absence) des caches de chaînes de l'IPTV active, pour le journal. */
    fun channelsCacheInfo(): String {
        fun label(name: String): String {
            val file = File(dir, cacheFile(name))
            return if (file.isFile) "${file.length()}o" else "absent"
        }
        return "disque: channels=${label("channels2.json")} home=${label("homechannels.json")}"
    }

    /** Charge la sélection de chaînes de l'accueil pour une playlist donnée. */
    fun loadHomeChannelsForPlaylist(playlistId: String): List<Channel> {
        val suffix = if (playlistId.isBlank()) "" else "_$playlistId"
        return runCatching {
            val file = File(dir, "homechannels$suffix.json")
            if (!file.exists()) emptyList()
            else gson.fromJson<List<Channel>>(file.readText(), object : TypeToken<List<Channel>>() {}.type)
                ?: emptyList()
        }.getOrDefault(emptyList())
    }

    /** Charge les chaînes en cache pour une playlist donnée (multi-sources). */
    fun loadChannelsForPlaylist(playlistId: String): List<Channel> {
        val suffix = if (playlistId.isBlank()) "" else "_$playlistId"
        return runCatching {
            val file = File(dir, "channels2$suffix.json")
            if (!file.exists()) emptyList()
            else gson.fromJson<List<Channel>>(file.readText(), object : TypeToken<List<Channel>>() {}.type)
                ?: emptyList()
        }.getOrDefault(emptyList())
    }

    /** Charge le catalogue VOD en cache pour une playlist donnée (multi-sources). */
    fun loadVodForPlaylist(kind: String, playlistId: String): List<VodItem> {
        val suffix = if (playlistId.isBlank()) "" else "_$playlistId"
        return runCatching {
            val file = File(dir, "vod_${kind}$suffix.json")
            if (!file.exists()) emptyList()
            else gson.fromJson<List<VodItem>>(file.readText(), object : TypeToken<List<VodItem>>() {}.type)
                ?: emptyList()
        }.getOrDefault(emptyList()).filterVisibleVod()
    }

    /**
     * Agrège les catégories VOD déjà mises en cache disque pour une playlist,
     * sans aucun téléchargement. Sert à la recherche sur les données chargées,
     * pour ne pas alourdir l'application en téléchargeant tout le catalogue.
     */
    fun loadCachedVodCategories(kind: String, playlistId: String): List<VodItem> {
        val suffix = if (playlistId.isBlank()) "" else "_$playlistId"
        val prefix = "vodcat_${kind}_"
        val expectedEnd = if (suffix.isEmpty()) ".json" else "$suffix.json"
        // Sans identifiant (source héritée), seuls les fichiers non suffixés
        // sont lus : les catégories des IPTV enregistrées ne se mélangent pas.
        val foreign = Regex("_[0-9a-f]{8}(\\.total)?\\.json$")
        val result = ArrayList<VodItem>()
        val seen = HashSet<String>()
        dir.listFiles()?.forEach { file ->
            if (!file.name.startsWith(prefix) || !file.name.endsWith(expectedEnd)) return@forEach
            if (suffix.isEmpty() && foreign.containsMatchIn(file.name)) return@forEach
            val items = runCatching {
                gson.fromJson<List<VodItem>>(
                    file.readText(),
                    object : TypeToken<List<VodItem>>() {}.type
                )
            }.getOrNull() ?: return@forEach
            items.forEach { item ->
                if (seen.add(item.id)) result.add(item)
            }
        }
        return if (hideAdult) result.filterNot { Adult.matches(it.name.orEmpty(), it.category.orEmpty()) } else result
    }

    /**
     * Tout le VOD déjà en cache pour une playlist (catalogue complet +
     * catégories chargées), dédupliqué par id. Aucun réseau.
     */
    fun loadCachedVod(kind: String, playlistId: String): List<VodItem> {
        val result = ArrayList<VodItem>()
        val seen = HashSet<String>()
        (loadVodForPlaylist(kind, playlistId) + loadCachedVodCategories(kind, playlistId)).forEach { item ->
            if (seen.add(item.id)) result.add(item)
        }
        return result
    }

    /** Guide rangé dans le cache de la playlist qui l'a fourni. */
    fun saveEpgForPlaylist(map: Map<String, List<Program>>, playlistId: String) =
        writeJson(cacheFile("epg2.json", playlistId), map)

    fun loadEpg(): Map<String, List<Program>> {
        val primary = readJson(
            cacheFile("epg2.json"),
            object : TypeToken<Map<String, List<Program>>>() {}.type,
            emptyMap<String, List<Program>>()
        )
        if (primary.isNotEmpty()) return primary
        // Repli sûr : seul le guide global sans suffixe est relu, jamais celui
        // d'une autre IPTV.
        val target = File(dir, cacheFile("epg2.json"))
        val global = File(dir, "epg2.json")
        if (global.exists() && global.absolutePath != target.absolutePath) {
            val map = runCatching {
                gson.fromJson<Map<String, List<Program>>>(
                    global.readText(),
                    object : TypeToken<Map<String, List<Program>>>() {}.type
                )
            }.getOrNull().orEmpty()
            if (map.isNotEmpty()) {
                runCatching { global.copyTo(target, overwrite = false) }
                return map
            }
        }
        return emptyMap()
    }

    /** Catalogue films/séries enregistré dans le cache de la playlist d'origine. */
    fun saveVodForPlaylist(kind: String, list: List<VodItem>, playlistId: String) {
        writeJson(cacheFile("vod_$kind.json", playlistId), list)
    }

    fun loadVod(kind: String): List<VodItem> {
        val target = File(dir, cacheFile("vod_$kind.json"))
        val primary = readJson<List<VodItem>>(
            cacheFile("vod_$kind.json"),
            object : TypeToken<List<VodItem>>() {}.type,
            emptyList()
        )
        if (primary.isNotEmpty()) return primary.filterVisibleVod()
        // Repli sûr : seul le catalogue global sans suffixe est relu.
        val global = File(dir, "vod_$kind.json")
        if (global.exists() && global.absolutePath != target.absolutePath) {
            val list = runCatching {
                gson.fromJson<List<VodItem>>(global.readText(), object : TypeToken<List<VodItem>>() {}.type)
            }.getOrNull().orEmpty()
            if (list.isNotEmpty()) {
                runCatching { global.copyTo(target, overwrite = false) }
                return list.filterVisibleVod()
            }
        }
        return emptyList()
    }

    /**
     * Empreinte du fichier de catalogue : taille et date de dernière écriture.
     * Elle change dès qu'un nouveau catalogue est enregistré. L'accueil peut
     * donc garder le catalogue en mémoire sans risquer d'afficher l'ancien.
     */
    fun vodCacheStamp(kind: String): String {
        val primary = File(dir, cacheFile("vod_$kind.json"))
        val global = File(dir, "vod_$kind.json")
        fun stamp(file: File) =
            if (file.exists()) "${file.length()}|${file.lastModified()}" else "-"
        val pid = activePlaylistId
        val catPrefix = "vodcat_${kind}_"
        val catSuffix = if (pid.isBlank()) ".json" else "_$pid.json"
        var catCount = 0
        var catBytes = 0L
        dir.listFiles()?.forEach { f ->
            if (f.name.startsWith(catPrefix) && f.name.endsWith(catSuffix)) {
                catCount++
                catBytes += f.length()
            }
        }
        return stamp(primary) + "/" + stamp(global) + "/$catCount:$catBytes"
    }

    /** Catégorie enregistrée dans le cache de la playlist qui l'a fournie. */
    fun saveVodCategoryForPlaylist(
        kind: String,
        genreId: String,
        list: List<VodItem>,
        playlistId: String
    ) {
        writeJson(categoryCacheFile(kind, genreId, playlistId), list)
    }

    fun loadVodCategory(kind: String, genreId: String): List<VodItem> = readJson<List<VodItem>>(
        categoryCacheFile(kind, genreId),
        object : TypeToken<List<VodItem>>() {}.type,
        emptyList()
    ).filterVisibleVod()

    /** Enregistre le `total_items` annoncé par le portail pour une catégorie. */
    fun saveVodCategoryTotal(kind: String, genreId: String, total: Int, playlistId: String = activePlaylistId) {
        runCatching {
            File(dir, categoryCacheFile(kind, genreId, playlistId).removeSuffix(".json") + ".total.json")
                .writeText(total.toString())
        }
    }

    /** Enregistre que la catégorie a été téléchargée dans son intégralité. */
    fun saveVodCategoryComplete(kind: String, genreId: String, complete: Boolean, playlistId: String = activePlaylistId) {
        runCatching {
            val base = categoryCacheFile(kind, genreId, playlistId).removeSuffix(".json")
            File(dir, "$base.complete").writeText(if (complete) "1" else "0")
        }
    }

    /** Vrai si la catégorie en cache a été téléchargée intégralement. */
    fun loadVodCategoryComplete(kind: String, genreId: String, playlistId: String = activePlaylistId): Boolean {
        val base = categoryCacheFile(kind, genreId, playlistId).removeSuffix(".json")
        return runCatching { File(dir, "$base.complete").readText().trim() == "1" }.getOrDefault(false)
    }

    /**
     * Efface une fois le cache de catégories des versions précédentes (2.10.15 à 2.10.17),
     * qui ont pu y laisser des listes tronquées resservies comme des catégories entières.
     */
    fun migrateCategoryCache() {
        if (int("categoryCacheEpoch", 0) >= 5) return
        dir.listFiles()?.forEach { file ->
            if (file.name.startsWith("vodcat_")) runCatching { file.delete() }
        }
        putInt("categoryCacheEpoch", 5)
    }

    /**
     * Efface une fois le catalogue VOD en cache : jusqu'à 2.13.172 l'affiche
     * venait de `screenshot_uri`, une capture 16:9 du film, et non de `cover`.
     * Les listes enregistrées gardent ces fausses affiches, il faut les relire.
     */
    fun migrateVodPosterCache() {
        // Époque 2 : une même affiche pour tous les films est écartée, les
        // listes enregistrées doivent être relues pour en profiter.
        if (int("vodPosterEpoch", 0) >= 2) return
        dir.listFiles()?.forEach { file ->
            if (file.name.startsWith("vod_") || file.name.startsWith("vodcat_")) {
                runCatching { file.delete() }
            }
        }
        putInt("vodPosterEpoch", 2)
    }

    /** Le cache disque ne doit jamais ressortir de titre adulte quand l'option est active. */
    private fun List<VodItem>.filterVisibleVod(): List<VodItem> =
        if (!hideAdult) this else filterNot { Adult.matches(it.name.orEmpty(), it.category.orEmpty()) }

    private fun categoryCacheFile(kind: String, genreId: String): String =
        categoryCacheFile(kind, genreId, activePlaylistId)

    private fun categoryCacheFile(kind: String, genreId: String, playlistId: String): String =
        cacheFile(
            "vodcat_${kind}_${genreId.replace(Regex("[^A-Za-z0-9*_-]"), "_")}.json",
            playlistId
        )

    /** Guide brut téléchargé, rangé par playlist comme les autres caches. */
    fun epgFile(playlistId: String = activePlaylistId): File =
        File(dir, cacheFile("epg.xml", playlistId))

    fun recordingsDir(): File = File(dir, "recordings").apply { mkdirs() }

    fun recordings(): List<Recording> = runCatching {
        recordingsDir().listFiles { file -> file.isFile && file.name.endsWith(".ts", true) }
            ?.map { file ->
                val base = file.nameWithoutExtension
                Recording(
                    path = file.absolutePath,
                    name = base.substringBeforeLast('_').ifBlank { base },
                    start = file.lastModified(),
                    size = file.length()
                )
            }
            ?.sortedByDescending { it.start }
            ?: emptyList()
    }.getOrDefault(emptyList())

    fun deleteRecording(recording: Recording): Boolean =
        runCatching { File(recording.path).delete() }.getOrDefault(false)

    fun clearVodCache(playlistId: String = activePlaylistId) {
        listOf("vod_movie.json", "vod_series.json")
            .forEach { name -> runCatching { File(dir, cacheFile(name, playlistId)).delete() } }
        deleteVodCategories(playlistId)
    }

    private fun deleteVodCategories(playlistId: String = activePlaylistId) {
        val suffix = playlistId.takeIf { it.isNotBlank() }?.let { "_$it" } ?: ""
        dir.listFiles()?.forEach { file ->
            if (!file.name.startsWith("vodcat_")) return@forEach
            if (suffix.isEmpty() || file.name.endsWith("$suffix.json") ||
                file.name.endsWith("$suffix.total.json") ||
                file.name.endsWith("$suffix.complete")
            ) {
                runCatching { file.delete() }
            }
        }
    }

    fun clearEpg() {
        runCatching { File(dir, cacheFile("epg2.json")).delete() }
        runCatching { epgFile().delete() }
    }

    fun clearCache() {
        listOf("channels2.json", "homechannels.json", "epg2.json", "vod_movie.json", "vod_series.json", "epg.xml")
            .forEach { name -> runCatching { File(dir, cacheFile(name)).delete() } }
        deleteVodCategories()
    }

    /**
     * Vide le cache disque d'une IPTV précise (sans l'activer), pour libérer de
     * l'espace ou repartir de zéro sur une source sans toucher aux autres.
     */
    fun clearCacheForPlaylist(id: String) {
        val pid = id.trim()
        listOf("channels2.json", "homechannels.json", "epg2.json", "vod_movie.json", "vod_series.json", "epg.xml")
            .forEach { name -> runCatching { File(dir, cacheFile(name, pid)).delete() } }
        dir.listFiles()
            ?.filter { it.name.startsWith("vodcat_") && it.name.endsWith("_${pid}.json") }
            ?.forEach { file -> runCatching { file.delete() } }
    }

    /** Taille approximative du cache disque d'une IPTV précise, en octets. */
    fun cacheSizeForPlaylist(id: String): Long {
        val pid = id.trim()
        val names = listOf("channels2.json", "epg2.json", "vod_movie.json", "vod_series.json", "epg.xml")
            .map { cacheFile(it, pid) }
        val vodCats = dir.listFiles()
            ?.filter { it.name.startsWith("vodcat_") && it.name.endsWith("_${pid}.json") }
            ?.map { it.name }
            .orEmpty()
        return (names + vodCats)
            .map { File(dir, it) }
            .filter { it.isFile }
            .sumOf { it.length() }
    }
}
