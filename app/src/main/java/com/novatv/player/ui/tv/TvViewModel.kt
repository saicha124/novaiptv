package com.novatv.player.ui.tv

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.novatv.player.App
import com.novatv.player.data.Repo
import com.novatv.player.model.Channel
import com.novatv.player.model.GroupItem
import com.novatv.player.model.Program
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class TvUiState(
    val loading: Boolean = true,
    val channels: List<Channel> = emptyList(),
    val groups: List<GroupItem> = emptyList(),
    val selectedGroupKey: String = "all",
    val selectedChannels: List<Channel> = emptyList(),
    val favoriteIds: Set<String> = emptySet(),
    val hiddenGroups: Set<String> = emptySet(),
    val rawGroups: List<String> = emptyList()
)

class TvViewModel(app: Application) : AndroidViewModel(app) {
    private val repo: Repo by lazy { (app as App).repo }
    private val _state = MutableStateFlow(TvUiState())
    val state: StateFlow<TvUiState> = _state

    fun load() {
        viewModelScope.launch {
            _state.value = TvUiState(loading = true)
            withContext(Dispatchers.IO) { repo.loadFromCache() }
            var channels = deduplicateChannels(repo.visibleChannels())
            // Cache vide alors qu'une IPTV est configurée : on télécharge les
            // chaînes depuis la source active, puis on relit la liste.
            if (channels.isEmpty() && repo.store.hasSource) {
                val refreshed = runCatching {
                    withContext(Dispatchers.IO) { repo.refresh(includeEpg = true) }
                }.getOrNull()
                if (refreshed?.isSuccess == true) {
                    channels = deduplicateChannels(repo.visibleChannels())
                }
            }
            val groups = repo.groups(channels)
            _state.value = TvUiState(
                loading = false,
                channels = channels,
                groups = groups,
                selectedGroupKey = groups.firstOrNull()?.key ?: "all",
                selectedChannels = channels,
                favoriteIds = repo.store.favorites,
                hiddenGroups = repo.store.hiddenGroups,
                rawGroups = channels.map { it.group }.distinct()
            )
        }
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
        val filtered = when {
            key == "all" -> s.channels
            key.startsWith("g:") -> s.channels.filter { it.group == key.removePrefix("g:") }
            key == "fav" -> s.channels.filter { repo.store.favorites.contains(it.id) }
            key == "recents" -> s.channels.filter { repo.store.recents.contains(it.id) }
            else -> s.channels
        }
        _state.value = s.copy(selectedGroupKey = key, selectedChannels = filtered)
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
        _state.value = s.copy(
            hiddenGroups = hidden,
            groups = repo.groups(s.channels)
        )
    }

}