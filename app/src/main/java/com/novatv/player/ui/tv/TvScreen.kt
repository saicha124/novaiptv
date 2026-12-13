package com.novatv.player.ui.tv

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import com.novatv.player.model.Channel
import com.novatv.player.ui.tv.TvUiState
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.activity.compose.BackHandler

@Composable
fun TvScreen(
    state: TvUiState = TvUiState(),
    onGroupSelect: (String) -> Unit = {},
    onChannelClick: (com.novatv.player.model.Channel) -> Unit = {},
    onNavigate: (String) -> Unit = {},
    onHomeClick: () -> Unit = {},
    onBack: () -> Unit = {}
) {
    var activeFocusArea by rememberSaveable { mutableStateOf("CATEGORIES") }

    BackHandler {
        when (activeFocusArea) {
            "CHANNELS_LIST", "EPG_GRID" -> activeFocusArea = "GROUPS"
            "GROUPS" -> activeFocusArea = "CATEGORIES"
            "CATEGORIES" -> onBack()
        }
    }

    val sidebarWidth by animateDpAsState(
        targetValue = when (activeFocusArea) {
            "CATEGORIES" -> 220.dp
            "GROUPS" -> 70.dp
            "CHANNELS_LIST" -> 70.dp
            "EPG_GRID" -> 0.dp
            else -> 220.dp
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
                    onNavigate = onNavigate
                )
            }
            if (bouquetsWidth > 0.dp) {
                BouquetsColumn(
                    width = bouquetsWidth,
                    activeFocusArea = activeFocusArea,
                    onFocusAreaChange = { activeFocusArea = it },
                    groups = state.groups,
                    selectedKey = state.selectedGroupKey,
                    onGroupSelect = onGroupSelect
                )
            }
            ContentColumn(
                modifier = Modifier.weight(1f),
                activeFocusArea = activeFocusArea,
                onFocusAreaChange = { activeFocusArea = it },
                channels = if (state.selectedChannels.isNotEmpty()) state.selectedChannels else state.channels,
                onChannelClick = onChannelClick
            )
        }
    }
}

private fun filterChannels(state: TvUiState): List<Channel> = when {
    state.selectedGroupKey == "all" -> state.channels
    state.selectedGroupKey.startsWith("g:") -> state.channels.filter { it.group == state.selectedGroupKey.removePrefix("g:") }
    state.selectedGroupKey == "fav" -> state.channels.filter { /* favorites resolved by caller */ true }
    else -> state.channels
}