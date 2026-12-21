package com.novatv.player.ui.tv

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.dimensionResource
import com.novatv.player.R
import com.novatv.player.model.Channel
import com.novatv.player.model.Program
import com.novatv.player.ui.tv.TvUiState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.activity.compose.BackHandler
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.Checkbox
import androidx.compose.material3.TextButton

@Composable
fun TvScreen(
    state: TvUiState = TvUiState(),
    onGroupSelect: (String) -> Unit = {},
    onChannelClick: (com.novatv.player.model.Channel) -> Unit = {},
    onNavigate: (String) -> Unit = {},
    onHomeClick: () -> Unit = {},
    onBack: () -> Unit = {},
    isPipMode: Boolean = false,
    programAt: (Channel) -> Program? = { null },
    nextProgram: (Channel) -> Program? = { null },
    onEnterPip: () -> Unit = {},
    onPlayingChannelChange: (Channel) -> Unit = {},
    onToggleFavorite: (String) -> Unit = {},
    onToggleGroup: (String) -> Unit = {},
    onPlaylistSelect: (String) -> Unit = {},
    onPlaylistDelete: (String) -> Unit = {},
    onManagePlaylists: () -> Unit = {}
) {
    var activeFocusArea by rememberSaveable { mutableStateOf("CATEGORIES") }
    val sidebarFocusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(150)
        runCatching { sidebarFocusRequester.requestFocus() }
    }
    var showFavDialog by remember { mutableStateOf(false) }
    var showBouquetsDialog by remember { mutableStateOf(false) }
    var showPlaylistDialog by remember { mutableStateOf(false) }
    var playingChannelId by rememberSaveable { mutableStateOf<String?>(null) }
    var favTargetChannel by remember { mutableStateOf<Channel?>(null) }

    if (isPipMode) {
        val ch = state.channels.firstOrNull { it.id == playingChannelId }
            ?: state.channels.firstOrNull()
        Box(
            modifier = Modifier.fillMaxSize().background(Color.Black),
            contentAlignment = Alignment.Center
        ) {
            Text(ch?.name ?: "NovaTV", color = Color.White, fontSize = 12.sp)
        }
        return
    }

    BackHandler {
        when (activeFocusArea) {
            "CHANNELS_LIST", "EPG_GRID" -> activeFocusArea = "GROUPS"
            "GROUPS" -> {
                activeFocusArea = "CATEGORIES"
                runCatching { sidebarFocusRequester.requestFocus() }
            }
            "CATEGORIES" -> onBack()
        }
    }

    val railWidth = dimensionResource(R.dimen.rail_width)
    val sidebarWidth by animateDpAsState(
        targetValue = when (activeFocusArea) {
            "CATEGORIES" -> railWidth
            "GROUPS" -> 72.dp
            "CHANNELS_LIST" -> 72.dp
            "EPG_GRID" -> 0.dp
            else -> railWidth
        },
        animationSpec = tween(250),
        label = "sidebarWidth"
    )
    val bouquetsWidth by animateDpAsState(
        targetValue = when (activeFocusArea) {
            "CATEGORIES" -> 220.dp
            "GROUPS" -> 220.dp
            "CHANNELS_LIST" -> 0.dp
            "EPG_GRID" -> 0.dp
            else -> 220.dp
        },
        animationSpec = tween(250),
        label = "bouquetsWidth"
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(TvColors.Bg)
    ) {
        Row(Modifier.fillMaxSize()) {
            if (sidebarWidth > 0.dp) {
                SidebarColumn(
                    width = sidebarWidth,
                    activeFocusArea = activeFocusArea,
                    onFocusAreaChange = { activeFocusArea = it },
                    onHomeClick = onHomeClick,
                    onNavigate = onNavigate,
                    onBouquetClick = { showBouquetsDialog = true },
                    selectedFocusRequester = sidebarFocusRequester
                )
            }
            if (bouquetsWidth > 0.dp) {
                BouquetsColumn(
                    width = bouquetsWidth,
                    activeFocusArea = activeFocusArea,
                    onFocusAreaChange = { activeFocusArea = it },
                    groups = state.groups,
                    selectedKey = state.selectedGroupKey,
                    onGroupSelect = onGroupSelect,
                    playlistName = state.activePlaylistName,
                    playlistMode = state.activePlaylistMode,
                    onPlaylistClick = { showPlaylistDialog = true }
                )
            }
            ContentColumn(
                modifier = Modifier.weight(1f),
                onFocusAreaChange = { activeFocusArea = it },
                channels = if (state.selectedChannels.isNotEmpty()) state.selectedChannels else state.channels,
                onChannelClick = onChannelClick,
                playingChannelId = playingChannelId,
                onPlayingChannelChange = { ch ->
                    playingChannelId = ch.id
                    onPlayingChannelChange(ch)
                },
                programAt = programAt,
                nextProgram = nextProgram,
                onFavoriteClick = { ch -> favTargetChannel = ch; showFavDialog = true },
                onEnterPip = onEnterPip,
                status = state.status,
                loading = state.loading
            )
        }
    }

    if (showPlaylistDialog) {
        PlaylistPickerDialog(
            playlists = state.playlists,
            activeId = state.activePlaylistId,
            onSelect = { id ->
                showPlaylistDialog = false
                onPlaylistSelect(id)
            },
            onDelete = { id -> onPlaylistDelete(id) },
            onManage = {
                showPlaylistDialog = false
                onManagePlaylists()
            },
            onDismiss = { showPlaylistDialog = false }
        )
    }
    if (showFavDialog) {
        AlertDialog(
            onDismissRequest = { showFavDialog = false },
            confirmButton = { TextButton(onClick = { showFavDialog = false }) { Text("Fermer") } },
            title = { Text("Ajouter aux favoris") },
            text = {
                Column {
                    val ch = favTargetChannel
                    if (ch != null) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(
                                checked = state.favoriteIds.contains(ch.id),
                                onCheckedChange = { onToggleFavorite(ch.id) }
                            )
                            Spacer(Modifier.width(8.dp))
                            Text("⭐ Favoris Généraux  (${ch.name})")
                        }
                    } else {
                        Text("Aucune chaîne sélectionnée.")
                    }
                    Spacer(Modifier.height(8.dp))
                    Text("Favoris actuels : ${state.favoriteIds.size}", fontSize = 12.sp)
                }
            }
        )
    }
    if (showBouquetsDialog) {
        AlertDialog(
            onDismissRequest = { showBouquetsDialog = false },
            confirmButton = { TextButton(onClick = { showBouquetsDialog = false }) { Text("Fermer") } },
            title = { Text("Gestion des bouquets") },
            text = {
                Column {
                    Text("Masquer / afficher les bouquets", fontSize = 12.sp)
                    Spacer(Modifier.height(8.dp))
                    LazyColumn(modifier = Modifier.height(240.dp)) {
                        items(state.rawGroups) { g ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(
                                    checked = !state.hiddenGroups.contains(g),
                                    onCheckedChange = { onToggleGroup(g) }
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(g, maxLines = 1)
                            }
                        }
                    }
                }
            }
        )
    }
}
