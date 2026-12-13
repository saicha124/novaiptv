package com.novatv.player.ui.tv

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.novatv.player.App
import com.novatv.player.data.Repo
import com.novatv.player.model.Channel
import com.novatv.player.model.GroupItem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

data class TvUiState(
    val loading: Boolean = true,
    val channels: List<Channel> = emptyList(),
    val groups: List<GroupItem> = emptyList(),
    val selectedGroupKey: String = "all",
    val selectedChannels: List<Channel> = emptyList()
)

class TvViewModel(app: Application) : AndroidViewModel(app) {
    private val repo: Repo by lazy { (app as App).repo }
    private val _state = MutableStateFlow(TvUiState())
    val state: StateFlow<TvUiState> = _state

    fun load() {
        viewModelScope.launch {
            _state.value = TvUiState(loading = true)
            repo.loadFromCache()
            val channels = repo.visibleChannels()
            val groups = repo.groups(channels)
            _state.value = TvUiState(loading = false, channels = channels, groups = groups, selectedGroupKey = groups.firstOrNull()?.key ?: "all", selectedChannels = channels)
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

    fun channelsForSelected(): List<Channel> {
        val s = _state.value
        return when {
            s.selectedGroupKey == "all" -> s.channels
            s.selectedGroupKey.startsWith("g:") -> s.channels.filter { it.group == s.selectedGroupKey.removePrefix("g:") }
            s.selectedGroupKey == "fav" -> s.channels.filter { repo.store.favorites.contains(it.id) }
            s.selectedGroupKey == "recents" -> s.channels.filter { repo.store.recents.contains(it.id) }
            else -> s.channels
        }
    }
}