package com.novatv.player.ui.tv

import com.novatv.player.data.PlaylistConfig
import com.novatv.player.model.GroupItem

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

data class BouquetItem(val key: String, val title: String, val count: Int = 0)

@Composable
fun BouquetsColumn(
    width: androidx.compose.ui.unit.Dp,
    activeFocusArea: String,
    onFocusAreaChange: (String) -> Unit,
    groups: List<GroupItem> = emptyList(),
    selectedKey: String = "all",
    onGroupSelect: (String) -> Unit = {},
    playlistName: String = "",
    playlistMode: String = "",
    onPlaylistClick: () -> Unit = {}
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
            // Sélecteur d'IPTV (liste des playlists + corbeille)
            PlaylistSelector(
                name = playlistName,
                mode = playlistMode,
                onClick = onPlaylistClick
            )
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
fun PlaylistSelector(
    name: String = "",
    mode: String = "",
    onClick: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    val label = name.ifBlank { "Aucune playlist" }
    val badge = when {
        mode.equals("xtream", true) -> "XTR"
        mode.equals("stalker", true) -> "STK"
        mode.isNotBlank() -> "M3U"
        else -> ""
    }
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
            .onFocusChanged { focused = it.isFocused }
            .clickable { onClick() }
            .padding(10.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .background(
                        if (name.isBlank()) Color(0xFF6B7280) else Color(0xFF10B981),
                        RoundedCornerShape(4.dp)
                    )
            )
            Spacer(Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Playlist",
                    color = Color.White.copy(alpha = 0.55f),
                    fontSize = 9.sp
                )
                Text(
                    text = label,
                    color = Color.White,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (badge.isNotBlank()) {
                Spacer(Modifier.width(6.dp))
                Text(
                    text = badge,
                    color = Color(0xFF10B981),
                    fontSize = 9.sp,
                    fontWeight = FontWeight.Bold
                )
            }
            Spacer(Modifier.width(4.dp))
            Text(
                text = "▾",
                color = Color.White.copy(alpha = 0.7f),
                fontSize = 12.sp
            )
        }
    }
}

/**
 * Fenêtre de choix de l'IPTV depuis l'écran TV : liste de toutes les
 * playlists enregistrées, coche sur l'active et corbeille pour supprimer.
 */
@Composable
fun PlaylistPickerDialog(
    playlists: List<PlaylistConfig>,
    activeId: String,
    onSelect: (String) -> Unit,
    onDelete: (String) -> Unit,
    onManage: () -> Unit,
    onDismiss: () -> Unit
) {
    var deleteTarget by remember { mutableStateOf<PlaylistConfig?>(null) }
    val firstFocus = remember { FocusRequester() }
    LaunchedEffect(playlists, deleteTarget == null) {
        delay(120)
        runCatching { firstFocus.requestFocus() }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF141722),
        title = {
            Text(
                text = "Playlists IPTV",
                color = Color.White,
                fontWeight = FontWeight.Bold,
                fontSize = 18.sp
            )
        },
        text = {
            Column(modifier = Modifier.width(420.dp)) {
                if (playlists.isEmpty()) {
                    Text(
                        text = "Aucune playlist IPTV configurée.",
                        color = Color.White.copy(alpha = 0.7f),
                        fontSize = 13.sp
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier.heightIn(max = 300.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        itemsIndexed(playlists, key = { _, pl -> pl.id }) { index, pl ->
                            PlaylistPickerRow(
                                playlist = pl,
                                active = pl.id == activeId,
                                modifier = if (index == 0) Modifier.focusRequester(firstFocus) else Modifier,
                                onSelect = { onSelect(pl.id) },
                                onDelete = { deleteTarget = pl }
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onManage) {
                Text("Gérer les IPTV", color = TvColors.Accent, fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Fermer", color = Color.White.copy(alpha = 0.8f))
            }
        }
    )
    if (deleteTarget != null) {
        val target = deleteTarget!!
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            containerColor = Color(0xFF141722),
            title = {
                Text(
                    text = "Supprimer « ${target.displayName()} » ?",
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    fontSize = 16.sp
                )
            },
            text = {
                Text(
                    text = "Les chaînes, le guide et le cache de cette IPTV seront effacés.",
                    color = Color.White.copy(alpha = 0.7f),
                    fontSize = 13.sp
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    deleteTarget = null
                    onDelete(target.id)
                }) {
                    Text("Supprimer", color = Color(0xFFEF4444), fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) {
                    Text("Annuler", color = Color.White.copy(alpha = 0.8f))
                }
            }
        )
    }
}

@Composable
private fun PlaylistPickerRow(
    playlist: PlaylistConfig,
    active: Boolean,
    modifier: Modifier = Modifier,
    onSelect: () -> Unit,
    onDelete: () -> Unit
) {
    var rowFocused by remember { mutableStateOf(false) }
    var deleteFocused by remember { mutableStateOf(false) }
    val modeColor = when (playlist.mode) {
        "xtream" -> Color(0xFF3B82F6)
        "stalker" -> Color(0xFFF59E0B)
        else -> Color(0xFF10B981)
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(
                when {
                    rowFocused -> TvColors.Accent.copy(alpha = 0.28f)
                    active -> TvColors.Accent.copy(alpha = 0.14f)
                    else -> Color(0xFF1A1D2A)
                },
                RoundedCornerShape(8.dp)
            )
            .border(
                if (rowFocused || active) 1.5.dp else 1.dp,
                if (rowFocused || active) TvColors.Accent else Color.White.copy(alpha = 0.08f),
                RoundedCornerShape(8.dp)
            ),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .onFocusChanged { rowFocused = it.isFocused }
                .clickable { onSelect() }
                .padding(horizontal = 10.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = if (active) "●" else "○",
                color = if (active) Color(0xFF10B981) else Color.White.copy(alpha = 0.35f),
                fontSize = 12.sp
            )
            Spacer(Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = playlist.displayName(),
                    color = Color.White,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = playlist.subtitle(),
                    color = Color.White.copy(alpha = 0.55f),
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(Modifier.width(6.dp))
            Box(
                modifier = Modifier
                    .background(modeColor.copy(alpha = 0.18f), RoundedCornerShape(5.dp))
                    .padding(horizontal = 6.dp, vertical = 2.dp)
            ) {
                Text(
                    text = playlist.mode.uppercase(),
                    color = modeColor,
                    fontSize = 9.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }
        Box(
            modifier = Modifier
                .size(42.dp)
                .background(
                    if (deleteFocused) Color(0xFFEF4444).copy(alpha = 0.25f) else Color.Transparent,
                    RoundedCornerShape(8.dp)
                )
                .border(
                    if (deleteFocused) 2.dp else 0.dp,
                    if (deleteFocused) Color(0xFFEF4444) else Color.Transparent,
                    RoundedCornerShape(8.dp)
                )
                .onFocusChanged { deleteFocused = it.isFocused }
                .clickable { onDelete() },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Default.Delete,
                contentDescription = "Supprimer ${playlist.displayName()}",
                tint = Color(0xFFEF4444),
                modifier = Modifier.size(20.dp)
            )
        }
        Spacer(Modifier.width(4.dp))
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
            .onFocusChanged { focused = it.isFocused; if (it.isFocused) onFocus() }
            .clickable { onClick() }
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
            text = if (item.count > 0) "${item.title}  (${item.count})" else item.title,
            color = if (focused || selected) Color.White else Color.White.copy(alpha = 0.72f),
            fontSize = 13.sp,
            fontWeight = if (focused || selected) FontWeight.Bold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
