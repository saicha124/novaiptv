package com.novatv.player.ui.tv

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.activity.compose.BackHandler

@Composable
fun TvScreen(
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
                    onHomeClick = onHomeClick
                )
            }
            if (bouquetsWidth > 0.dp) {
                BouquetsColumn(
                    width = bouquetsWidth,
                    activeFocusArea = activeFocusArea,
                    onFocusAreaChange = { activeFocusArea = it }
                )
            }
            ContentColumn(
                modifier = Modifier.weight(1f),
                activeFocusArea = activeFocusArea,
                onFocusAreaChange = { activeFocusArea = it }
            )
        }
    }
}