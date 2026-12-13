package com.novatv.player.ui.tv

import com.novatv.player.model.GroupItem

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

data class BouquetItem(val key: String, val title: String, val count: Int = 0)

@Composable
fun BouquetsColumn(
    width: androidx.compose.ui.unit.Dp,
    activeFocusArea: String,
    onFocusAreaChange: (String) -> Unit,
    groups: List<GroupItem> = emptyList(),
    selectedKey: String = "all",
    onGroupSelect: (String) -> Unit = {}
) {
    val bouquetItems = remember(groups) {
        if (groups.isEmpty()) {
            listOf(
                BouquetItem("all", "Toutes les chaînes", 0)
            )
        } else {
            groups.map { BouquetItem(it.key, it.title, it.count) }
        }
    }
    var selectedKeyState by remember(selectedKey) { mutableStateOf(selectedKey) }

    Box(
        modifier = Modifier
            .width(width)
            .fillMaxHeight()
            .clipToBounds()
    ) {
        Column(
            modifier = Modifier
                .width(220.dp)
                .fillMaxHeight()
                .background(
                    androidx.compose.ui.graphics.Brush.verticalGradient(
                        listOf(TvColors.BouquetBgTop, TvColors.BouquetBgBottom)
                    )
                )
        ) {
            // Playlist selector
            PlaylistSelector(onClick = {})
            // Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "BOUQUETS TV",
                    color = TvColors.Accent.copy(alpha = 0.85f),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.8.sp
                )
                Spacer(Modifier.width(8.dp))
                Box(
                    modifier = Modifier
                        .background(Color.White.copy(alpha = 0.08f), RoundedCornerShape(10.dp))
                        .padding(horizontal = 8.dp, vertical = 2.dp)
                ) {
                    Text(
                        text = "${bouquetItems.size}",
                        color = Color.White,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(0.5.dp)
                    .background(Color.White.copy(alpha = 0.06f))
            )
            LazyColumn(modifier = Modifier.fillMaxHeight()) {
                items(bouquetItems) { g ->
                    BouquetRow(
                        item = g,
                        selected = g.key == selectedKeyState,
                        onClick = {
                            selectedKeyState = g.key
                            onGroupSelect(g.key)
                            onFocusAreaChange("CHANNELS_LIST")
                        },
                        onFocus = { onFocusAreaChange("GROUPS") }
                    )
                }
            }
        }
    }
}

@Composable
fun PlaylistSelector(onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(8.dp)
            .background(
                if (focused) TvColors.Accent.copy(alpha = 0.35f) else Color(0xFF1A1A25),
                RoundedCornerShape(8.dp)
            )
            .border(
                if (focused) 2.dp else 0.dp,
                TvColors.Accent,
                RoundedCornerShape(8.dp)
            )
            .clickable { onClick() }
            .focusable()
            .onFocusChanged { focused = it.isFocused }
            .padding(10.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .background(Color(0xFF10B981), RoundedCornerShape(4.dp))
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = "Playlist",
                color = Color.White,
                fontSize = 11.sp,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = "XTR",
                color = Color(0xFF10B981),
                fontSize = 9.sp,
                fontWeight = FontWeight.Bold
            )
        }
    }
}

@Composable
fun BouquetRow(
    item: BouquetItem,
    selected: Boolean,
    onClick: () -> Unit,
    onFocus: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    val bg = when {
        focused && selected -> TvColors.Accent.copy(alpha = 0.32f)
        focused -> Color(0xFF2E3B4E)
        selected -> TvColors.Accent.copy(alpha = 0.16f)
        else -> Color.Transparent
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(bg)
            .border(
                if (focused) 1.5.dp else if (selected) 1.dp else 0.dp,
                if (focused) TvColors.Accent else TvColors.Accent.copy(alpha = 0.6f),
                RoundedCornerShape(0.dp)
            )
            .clickable { onClick() }
            .focusable()
            .onFocusChanged { focused = it.isFocused; if (it.isFocused) onFocus() }
            .padding(horizontal = 12.dp, vertical = 10.dp)
    ) {
        if (selected || focused) {
            Box(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .width(3.dp)
                    .height(16.dp)
                    .background(TvColors.Accent)
            )
        }
        Text(
            text = item.title,
            color = if (focused || selected) Color.White else Color.White.copy(alpha = 0.72f),
            fontSize = 13.sp,
            fontWeight = if (focused || selected) FontWeight.Bold else FontWeight.Normal,
            maxLines = 1
        )
    }
}