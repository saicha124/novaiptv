package com.novatv.player.ui.tv

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.novatv.player.App
import com.novatv.player.data.PlaylistConfig
import com.novatv.player.data.Repo
import com.novatv.player.model.Channel
import com.novatv.player.model.GroupItem
import com.novatv.player.model.Program
import com.novatv.player.util.TimingLog
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class TvUiState(
    val loading: Boolean = true,
    val status: String = "",
    val channels: List<Channel> = emptyList(),
    val groups: List<GroupItem> = emptyList(),
    val selectedGroupKey: String = "all",
    val selectedChannels: List<Channel> = emptyList(),
    val favoriteIds: Set<String> = emptySet(),
    val hiddenGroups: Set<String> = emptySet(),
    val rawGroups: List<String> = emptyList(),
    val playlists: List<PlaylistConfig> = emptyList(),
    val activePlaylistId: String = "",
    val activePlaylistName: String = "",
    val activePlaylistMode: String = ""
)

class TvViewModel(app: Application) : AndroidViewModel(app) {
    private val repo: Repo by lazy { (app as App).repo }
    private val _state = MutableStateFlow(TvUiState())
    val state: StateFlow<TvUiState> = _state

    fun load() {
        viewModelScope.launch {
            val t0 = System.currentTimeMillis()
            TimingLog.log(
                "tv: chargement demandé · playlists=${repo.store.playlists.size} · " +
                    repo.channelsDiagnostics()
            )
            // Écran déjà prêt pour la même IPTV : on garde la liste à l'écran
            // et on rafraîchit seulement groupes, favoris et historique. Pas
            // d'écran « Chargement des chaînes… » ni de nouvelle déduplication.
            val current = _state.value
            val pid = repo.store.activePlaylistId
            if (current.channels.isNotEmpty() && !current.loading &&
                current.activePlaylistId == pid && repo.loadedForActivePlaylist()
            ) {
                withContext(Dispatchers.Default) {
                    val s = _state.value
                    val groups = repo.groups(s.channels)
                    val saved = repo.store.tvGroup
                    val wanted = if (s.selectedGroupKey == "all" && saved.isNotBlank()) saved
                    else s.selectedGroupKey
                    val key = if (groups.any { it.key == wanted }) wanted
                    else if (groups.any { it.key == s.selectedGroupKey }) s.selectedGroupKey
                    else groups.firstOrNull()?.key ?: "all"
                    _state.value = s.copy(
                        groups = groups,
                        selectedGroupKey = key,
                        selectedChannels = filterChannels(s.channels, key),
                        favoriteIds = repo.store.favorites,
                        hiddenGroups = repo.store.hiddenGroups,
                        rawGroups = s.channels.map { it.group }.distinct(),
                        playlists = repo.store.playlists,
                        activePlaylistId = pid,
                        activePlaylistName = repo.store.activePlaylist?.displayName().orEmpty(),
                        activePlaylistMode = repo.store.activePlaylist?.mode.orEmpty()
                    )
                }
                TimingLog.log(
                    "tv: affichage immédiat en ${System.currentTimeMillis() - t0} ms · " +
                        "${current.channels.size} chaînes · groupe=${_state.value.selectedGroupKey} · " +
                        repo.channelsDiagnostics()
                )
                return@launch
            }
            // Chaînes déjà en mémoire pour l'IPTV active : l'écran s'affiche
            // tout de suite, sans « Chargement des chaînes… » ni relecture disque.
            if (repo.loadedForActivePlaylist() && repo.hasChannels) {
                withContext(Dispatchers.Default) {
                    val channels = channelsForTv(repo.visibleChannels())
                    publish(channels)
                }
                TimingLog.log(
                    "tv: affichage immédiat depuis la mémoire en ${System.currentTimeMillis() - t0} ms · " +
                        "${_state.value.channels.size} chaînes · groupe=${_state.value.selectedGroupKey} · " +
                        repo.channelsDiagnostics()
                )
                return@launch
            }
            _state.value = _state.value.copy(
                loading = true,
                status = "Chargement des chaînes…",
                playlists = repo.store.playlists,
                activePlaylistId = repo.store.activePlaylistId
            )
            withContext(Dispatchers.IO) {
                // Des IPTV existent mais aucune n'est active (configuration
                // héritée) : on active la première avant de lire le cache.
                if (repo.store.playlists.isNotEmpty() && repo.store.activePlaylistId.isBlank()) {
                    repo.store.playlists.firstOrNull()?.let { repo.store.activatePlaylist(it.id) }
                    repo.resetMemory()
                }
                val read = runCatching { repo.loadFromCache() }
                read.exceptionOrNull()?.let { err ->
                    TimingLog.log("tv: ERREUR lecture cache · ${err.message ?: err.javaClass.simpleName}")
                }
                // Une lecture concurrente (accueil) a pu laisser la liste vide :
                // on relit le disque une fois avant de télécharger la playlist.
                if (!repo.hasChannels) {
                    runCatching { repo.reloadFromDisk() }
                }
            }
            TimingLog.log(
                "tv: cache lu en ${System.currentTimeMillis() - t0} ms · " +
                    repo.channelsDiagnostics()
            )
            loadAll(t0)
        }
    }

    /** Bascule sur une autre IPTV depuis le sélecteur de l'écran TV. */
    fun selectPlaylist(id: String) {
        if (id == repo.store.activePlaylistId) return
        viewModelScope.launch {
            _state.value = TvUiState(
                loading = true,
                status = "Chargement de la playlist…",
                favoriteIds = repo.store.favorites,
                hiddenGroups = repo.store.hiddenGroups
            )
            withContext(Dispatchers.IO) {
                repo.store.activatePlaylist(id)
                repo.resetMemory()
                repo.loadFromCache()
            }
            loadAll()
        }
    }

    /** Supprime une IPTV et recharge la playlist restante. */
    fun deletePlaylist(id: String) {
        viewModelScope.launch {
            val wasActive = id == repo.store.activePlaylistId
            _state.value = _state.value.copy(
                loading = true,
                status = if (wasActive) "Chargement de la playlist…" else _state.value.status,
                playlists = repo.store.playlists,
                activePlaylistId = repo.store.activePlaylistId
            )
            withContext(Dispatchers.IO) {
                repo.store.deletePlaylist(id)
                repo.resetMemory()
                repo.loadFromCache()
            }
            if (wasActive) {
                _state.value = TvUiState(
                    loading = true,
                    status = "Chargement de la playlist…",
                    favoriteIds = repo.store.favorites,
                    hiddenGroups = repo.store.hiddenGroups,
                    playlists = repo.store.playlists,
                    activePlaylistId = repo.store.activePlaylistId,
                    activePlaylistName = repo.store.activePlaylist?.displayName().orEmpty(),
                    activePlaylistMode = repo.store.activePlaylist?.mode.orEmpty()
                )
                loadAll()
            } else {
                val channels = channelsForTv(repo.visibleChannels())
                publish(channels)
            }
        }
    }

    companion object {
        /** Dernière liste TV dédupliquée : réutilisée tant que la source n'a pas changé. */
        private var dedupKey: Int = 0
        private var dedupList: List<Channel> = emptyList()
    }

    /** Déduplication mémorisée par identité de la liste visible (accueil + TV). */
    private fun channelsForTv(visible: List<Channel>): List<Channel> {
        val key = System.identityHashCode(visible) * 31 + visible.size +
            repo.store.activePlaylistId.hashCode()
        if (key == dedupKey && dedupList.isNotEmpty()) return dedupList
        val list = deduplicateChannels(visible)
        dedupKey = key
        dedupList = list
        return list
    }

    /**
     * Lit les chaînes du cache. Si le cache de l'IPTV active est vide, on
     * télécharge la playlist tout de suite, sans attendre le guide EPG (sinon
     * l'écran reste vide pendant toute la durée du téléchargement du guide).
     */
    private suspend fun loadAll(startedAt: Long = System.currentTimeMillis()) {
        var channels = withContext(Dispatchers.Default) {
            channelsForTv(repo.visibleChannels())
        }
        TimingLog.log(
            "tv: liste prête en ${System.currentTimeMillis() - startedAt} ms · " +
                "${channels.size} chaînes · " + repo.channelsDiagnostics()
        )
        val hasSource = repo.store.playlists.isNotEmpty() || repo.store.hasSource
        var status = ""
        if (channels.isEmpty() && hasSource) {
            TimingLog.log("tv: aucune chaîne en mémoire · téléchargement de la playlist")
            _state.value = _state.value.copy(loading = true, status = "Téléchargement de la playlist…")
            val res = runCatching {
                repo.refresh(includeEpg = false) { msg ->
                    _state.value = _state.value.copy(status = msg)
                }
            }
            val error = res.exceptionOrNull() ?: res.getOrNull()?.exceptionOrNull()
            if (error != null) {
                status = "Erreur : ${error.message ?: "chargement impossible"}"
                TimingLog.log("tv: ERREUR téléchargement playlist · ${error.message ?: error.javaClass.simpleName}")
            }
            channels = channelsForTv(repo.visibleChannels())
            TimingLog.log(
                "tv: après téléchargement en ${System.currentTimeMillis() - startedAt} ms · " +
                    "${channels.size} chaînes · " + repo.channelsDiagnostics()
            )
        } else if (channels.isEmpty() && !hasSource) {
            status = "Aucune IPTV configurée"
        }
        publish(channels, status)
        TimingLog.log(
            "tv: affichage en ${System.currentTimeMillis() - startedAt} ms · " +
                "${channels.size} chaînes · statut=${status.ifBlank { "-" }}"
        )
    }

    private fun publish(channels: List<Channel>, status: String = "") {
        val s = _state.value
        val groups = repo.groups(channels)
        // Garde la catégorie choisie si elle existe encore, sinon « Toutes ».
        // À la première ouverture, reprend la dernière catégorie utilisée.
        val saved = repo.store.tvGroup
        val wanted = if (s.selectedGroupKey == "all" && saved.isNotBlank()) saved
        else s.selectedGroupKey
        val key = if (groups.any { it.key == wanted }) wanted
        else if (groups.any { it.key == s.selectedGroupKey }) s.selectedGroupKey
        else groups.firstOrNull()?.key ?: "all"
        val selected = filterChannels(channels, key)
        _state.value = s.copy(
            loading = false,
            status = status,
            channels = channels,
            groups = groups,
            selectedGroupKey = key,
            selectedChannels = selected,
            favoriteIds = repo.store.favorites,
            hiddenGroups = repo.store.hiddenGroups,
            rawGroups = channels.map { it.group }.distinct(),
            playlists = repo.store.playlists,
            activePlaylistId = repo.store.activePlaylistId,
            activePlaylistName = repo.store.activePlaylist?.displayName().orEmpty(),
            activePlaylistMode = repo.store.activePlaylist?.mode.orEmpty()
        )
        TimingLog.log(
            "tv: publié · ${channels.size} chaînes · groupe=$key · ${selected.size} affichées · " +
                "${groups.size} groupes"
        )
    }

    private fun filterChannels(channels: List<Channel>, key: String): List<Channel> = when {
        key == "all" -> channels
        key.startsWith("g:") -> channels.filter { it.group == key.removePrefix("g:") }
        key == "fav" -> channels.filter { repo.store.favorites.contains(it.id) }
        key == "recents" -> channels.filter { repo.store.recents.contains(it.id) }
        key == "mylist" -> channels.filter { repo.store.myList.contains(it.id) }
        else -> channels
    }

    /** Déduplication intelligente des chaînes par nom normalisé (spec TV). */
    private fun deduplicateChannels(channels: List<Channel>): List<Channel> {
        val groups = LinkedHashMap<String, MutableList<Channel>>()
        for (ch in channels) {
            val key = normalizeChannelName(ch.name)
            groups.getOrPut(key) { mutableListOf() }.add(ch)
        }
        val out = ArrayList<Channel>()
        for ((_, group) in groups) {
            if (group.size == 1) { out.add(group.first()); continue }
            val chosen = group.maxByOrNull { qualityRank(it.name) } ?: group.first()
            val finalCh = if (chosen.tvgId.isBlank()) {
                val donor = group.firstOrNull { it.tvgId.isNotBlank() }
                donor?.let { chosen.copy(tvgId = it.tvgId) } ?: chosen
            } else chosen
            out.add(finalCh)
        }
        return out
    }

    private fun normalizeChannelName(name: String): String {
        var s = name.lowercase(Locale.ROOT)
        s = s.replace(Regex("\\[fr\\]|fr:|fr\\||tnt"), " ")
        s = s.replace(Regex("4k|uhd|fhd|hd|hevc"), " ")
        s = s.replace(Regex("[^a-z0-9 ]"), " ")
        s = s.replace(Regex("\\s+"), " ").trim()
        return s
    }

    private fun qualityRank(name: String): Int {
        val n = name.lowercase(Locale.ROOT)
        return when {
            n.contains("sd") && !n.contains("hd") -> 10
            !(n.contains("hd") || n.contains("4k") || n.contains("uhd") ||
                n.contains("hevc") || n.contains("fhd") || n.contains("1080") ||
                n.contains("720") || n.contains("2160")) -> 9
            n.contains("4k") || n.contains("uhd") || n.contains("hdr") ||
                n.contains("hevc") || n.contains("2160") -> 4
            n.contains("fhd") || n.contains("1080") -> 6
            n.contains("hd") || n.contains("720") -> 8
            else -> 5
        }
    }

    fun selectGroup(key: String) {
        val s = _state.value
        repo.store.tvGroup = key
        _state.value = s.copy(
            selectedGroupKey = key,
            selectedChannels = filterChannels(s.channels, key)
        )
    }

    fun programsFor(channel: Channel): List<Program> = repo.programsFor(channel)
    fun programAt(channel: Channel): Program? = repo.programAt(channel)
    fun nextProgram(channel: Channel): Program? =
        repo.programsFor(channel).firstOrNull { it.start > System.currentTimeMillis() }

    fun toggleFavorite(id: String): Boolean {
        val added = repo.toggleFavorite(id)
        val s = _state.value
        _state.value = s.copy(
            favoriteIds = repo.store.favorites,
            groups = repo.groups(s.channels)
        )
        return added
    }

    fun toggleGroupHidden(name: String) {
        val hidden = repo.store.hiddenGroups.toMutableSet()
        if (hidden.contains(name)) hidden.remove(name) else hidden.add(name)
        repo.store.hiddenGroups = hidden
        val s = _state.value
        val groups = repo.groups(s.channels)
        val key = if (groups.any { it.key == s.selectedGroupKey }) s.selectedGroupKey
        else groups.firstOrNull()?.key ?: "all"
        _state.value = s.copy(
            hiddenGroups = hidden,
            groups = groups,
            selectedGroupKey = key,
            selectedChannels = filterChannels(s.channels, key)
        )
    }
}
