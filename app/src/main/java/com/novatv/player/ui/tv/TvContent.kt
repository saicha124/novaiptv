package com.novatv.player.ui.tv

import com.novatv.player.model.Channel
import com.novatv.player.model.Program

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.novatv.player.App
import kotlinx.coroutines.delay

data class ChannelRow(val id: String, val name: String, val number: Int, val quality: String = "HD")

@Composable
fun ContentColumn(
    modifier: Modifier = Modifier,
    onFocusAreaChange: (String) -> Unit,
    channels: List<Channel> = emptyList(),
    onChannelClick: (Channel) -> Unit = {},
    playingChannelId: String? = null,
    onPlayingChannelChange: (Channel) -> Unit = {},
    programAt: (Channel) -> Program? = { null },
    nextProgram: (Channel) -> Program? = { null },
    onFavoriteClick: (Channel?) -> Unit = {},
    onEnterPip: () -> Unit = {},
    status: String = "",
    loading: Boolean = false
) {
    val rows = remember(channels) {
        channels.mapIndexed { index, ch ->
            ChannelRow(ch.id, ch.name, if (ch.number > 0) ch.number else index + 1, qualityOf(ch.name))
        }
    }
    var focusedChannel by remember(channels) { mutableStateOf(rows.firstOrNull()) }
    val playingChannel = channels.firstOrNull { it.id == (playingChannelId ?: focusedChannel?.id) }
        ?: channels.firstOrNull { it.id == focusedChannel?.id }

    // Zapping anti-spam (debounce 450 ms)
    LaunchedEffect(focusedChannel) {
        val ch = channels.firstOrNull { it.id == focusedChannel?.id } ?: return@LaunchedEffect
        delay(450)
        onPlayingChannelChange(ch)
    }

    val currentProg = playingChannel?.let { programAt(it) }
    val nextProg = playingChannel?.let { nextProgram(it) }

    Column(
        modifier = modifier
            .fillMaxHeight()
            .background(TvColors.ContentBg)
    ) {
        TopInfoSection(
            focusedChannel = focusedChannel,
            playingChannel = playingChannel,
            currentProgram = currentProg,
            nextProgram = nextProg,
            onMiniPlayerClick = { playingChannel?.let(onChannelClick) },
            onFavoriteClick = { onFavoriteClick(playingChannel) },
            onEnterPip = onEnterPip,
            status = status,
            loading = loading
        )
        TimelineHeader(channelCount = channels.size)
        LazyColumn(modifier = Modifier.weight(1f)) {
            items(rows) { row ->
                val ch = channels.firstOrNull { it.id == row.id }
                val cur = ch?.let { programAt(it) }
                val nxt = ch?.let { nextProgram(it) }
                ChannelEpgRow(
                    channel = row,
                    isFocused = row.id == focusedChannel?.id,
                    isPlaying = row.id == playingChannel?.id,
                    currentProgram = cur,
                    nextProgram = nxt,
                    onFocus = { focusedChannel = row; onFocusAreaChange("CHANNELS_LIST") },
                    onClick = { if (ch != null) onChannelClick(ch) },
                    onFavoriteClick = { if (ch != null) onFavoriteClick(ch) }
                )
            }
        }
    }
}

@Composable
fun TopInfoSection(
    focusedChannel: ChannelRow?,
    playingChannel: Channel? = null,
    currentProgram: Program? = null,
    nextProgram: Program? = null,
    onMiniPlayerClick: () -> Unit = {},
    onFavoriteClick: () -> Unit = {},
    onEnterPip: () -> Unit = {},
    status: String = "",
    loading: Boolean = false
) {
    val name = playingChannel?.name ?: focusedChannel?.name
    val quality = playingChannel?.let { qualityOf(it.name) } ?: focusedChannel?.quality ?: "HD"
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(210.dp)
            .background(
                Brush.verticalGradient(listOf(TvColors.TopInfoBgTop, TvColors.TopInfoBgBottom))
            )
            .padding(horizontal = 16.dp, vertical = 14.dp)
    ) {
        Row(Modifier.fillMaxSize()) {
            // MiniPlayer vidéo réel (ExoPlayer muet, comme l'aperçu TV)
            TvMiniPlayer(
                channel = playingChannel,
                name = name,
                quality = quality,
                status = status,
                loading = loading,
                onClick = onMiniPlayerClick
            )
            Spacer(Modifier.width(20.dp))
            // Metadata
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = name ?: "",
                        color = TvColors.Accent,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(Modifier.width(8.dp))
                    Box(
                        modifier = Modifier
                            .background(Color.White.copy(alpha = 0.08f), RoundedCornerShape(6.dp))
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    ) {
                        Text("Bouquet", color = Color.White, fontSize = 10.sp)
                    }
                    Spacer(Modifier.width(8.dp))
                    Box(
                        modifier = Modifier
                            .size(28.dp)
                            .clickable { onFavoriteClick() },
                        contentAlignment = Alignment.Center
                    ) {
                        Text("★", color = Color(0xFFFFD700), fontSize = 16.sp)
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    text = currentProgram?.title ?: name?.let { "Programme en cours" }
                        ?: status.ifBlank { if (loading) "Chargement des chaînes…" else "Aucune chaîne" },
                    color = Color.White,
                    fontSize = 21.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1
                )
                Spacer(Modifier.height(4.dp))
                if (currentProgram != null) {
                    Text(
                        text = "EN COURS  •  ${formatTime(currentProgram.start)} – ${formatTime(currentProgram.stop)}  •  encore ${((currentProgram.stop - System.currentTimeMillis()) / 60000).coerceAtLeast(0)} min",
                        color = Color(0xFF80D8FF),
                        fontSize = 12.sp
                    )
                    Spacer(Modifier.height(6.dp))
                    val total = (currentProgram.stop - currentProgram.start).coerceAtLeast(1L)
                    val progress = ((System.currentTimeMillis() - currentProgram.start).toFloat() / total).coerceIn(0f, 1f)
                    LinearProgressIndicator(
                        progress = progress,
                        modifier = Modifier
                            .width(260.dp)
                            .height(4.dp),
                        color = TvColors.Accent,
                        trackColor = Color.White.copy(alpha = 0.16f)
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = currentProgram.desc.ifBlank { nextProgram?.title?.let { "À suivre : $it" } ?: "Description du programme en cours de diffusion." },
                        color = Color.White.copy(alpha = 0.65f),
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        maxLines = 2
                    )
                } else {
                    Text(
                        text = "Appuyez sur OK pour ouvrir cette chaîne en plein écran",
                        color = Color(0xFF80D8FF),
                        fontSize = 12.sp
                    )
                }
                Spacer(Modifier.weight(1f))
                Row {
                    Text(
                        text = "[OK / ▶] Plein écran    [Menu] Favoris    [◀] Bouquets    [PiP] Mini-player",
                        color = Color.White.copy(alpha = 0.45f),
                        fontSize = 11.sp
                    )
                    Spacer(Modifier.width(12.dp))
                    Text(
                        text = "PiP",
                        color = TvColors.Accent,
                        fontSize = 11.sp,
                        modifier = Modifier.clickable { onEnterPip() }
                    )
                }
            }
        }
    }
}

/**
 * Mini-player de l'écran TV : joue la chaîne survolée en muet dans un petit
 * lecteur vidéo. Le flux est résolu hors du fil principal, le lecteur est mis
 * en pause quand l'application passe en arrière-plan et libéré dès que
 * l'écran TV se ferme (le décodeur reste libre pour le plein écran).
 */
@Composable
private fun TvMiniPlayer(
    channel: Channel?,
    name: String?,
    quality: String,
    status: String = "",
    loading: Boolean = false,
    onClick: () -> Unit
) {
    val context = LocalContext.current
    val repo = remember { (context.applicationContext as App).repo }
    var miniFocused by remember { mutableStateOf(false) }
    val enabled = remember { repo.store.tvMiniPlayer && !repo.store.ecoMode }
    var miniStatus by remember { mutableStateOf<String?>(null) }
    val lifecycleOwner = LocalLifecycleOwner.current
    var isResumed by remember {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }

    // L'application passe en arrière-plan : le lecteur est libéré tout de suite
    // pour rendre le décodeur disponible (plein écran, autre application).
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> isResumed = true
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> isResumed = false
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    var player by remember { mutableStateOf<ExoPlayer?>(null) }
    DisposableEffect(enabled, isResumed) {
        val exo = if (enabled && isResumed) {
            ExoPlayer.Builder(context).build().apply {
                volume = if (repo.store.tvMiniPlayerMuted) 0f else 0.4f
                playWhenReady = true
                addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(state: Int) {
                        when (state) {
                            Player.STATE_READY -> miniStatus = null
                            Player.STATE_BUFFERING -> miniStatus = "Chargement de l'aperçu…"
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        miniStatus = "Aperçu indisponible"
                    }
                })
            }
        } else null
        player = exo
        onDispose {
            if (player === exo) player = null
            exo?.release()
        }
    }

    LaunchedEffect(channel?.id, enabled, isResumed, player) {
        val ch = channel
        val exo = player
        if (!enabled) {
            miniStatus = "Aperçu vidéo désactivé"
            return@LaunchedEffect
        }
        if (!isResumed || exo == null) return@LaunchedEffect
        if (ch == null) {
            miniStatus = "Aucune chaîne"
            exo.stop()
            return@LaunchedEffect
        }
        if (repo.isLocked(ch)) {
            miniStatus = "Chaîne verrouillée"
            exo.stop()
            return@LaunchedEffect
        }
        miniStatus = "Chargement de l'aperçu…"
        val url = runCatching { repo.streamUrl(ch) }.getOrDefault("")
        if (url.isBlank()) {
            miniStatus = "Aperçu indisponible"
            return@LaunchedEffect
        }
        exo.setMediaItem(MediaItem.fromUri(url))
        exo.prepare()
        exo.playWhenReady = true
    }

    Box(
        modifier = Modifier
            .width(305.dp)
            .fillMaxHeight()
            .clip(RoundedCornerShape(10.dp))
            .background(Color.Black)
            .border(
                if (miniFocused) 2.5.dp else 1.5.dp,
                if (miniFocused) Color.White else TvColors.Accent.copy(alpha = 0.45f),
                RoundedCornerShape(10.dp)
            )
            .onFocusChanged { miniFocused = it.isFocused }
            .clickable { onClick() }
    ) {
        if (player != null) {
            AndroidView(
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        useController = false
                        isFocusable = false
                        isClickable = false
                        setShutterBackgroundColor(android.graphics.Color.BLACK)
                        this.player = player
                    }
                },
                update = { view -> view.player = player },
                modifier = Modifier.fillMaxSize()
            )
        }
        val overlay = miniStatus ?: if (name == null) {
            status.ifBlank { if (loading) "Chargement des chaînes…" else "Aucune chaîne" }
        } else null
        if (overlay != null) {
            Box(
                modifier = Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.55f)),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = if (name != null) "$name · $overlay" else overlay,
                    color = Color.White.copy(alpha = 0.85f),
                    fontSize = 12.sp,
                    maxLines = 2
                )
            }
        }
        if (name != null) {
            // Live badge
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(6.dp)
                    .background(TvColors.LiveRed.copy(alpha = 0.9f), RoundedCornerShape(4.dp))
                    .padding(horizontal = 6.dp, vertical = 2.dp)
            ) {
                Text("● EN DIRECT", color = Color.White, fontSize = 9.sp, fontWeight = FontWeight.ExtraBold)
            }
            // Quality badge
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(6.dp)
                    .background(Color.Black.copy(alpha = 0.72f), RoundedCornerShape(4.dp))
                    .border(1.dp, qualityColor(quality), RoundedCornerShape(4.dp))
                    .padding(horizontal = 6.dp, vertical = 2.dp)
            ) {
                Text(quality, color = qualityColor(quality), fontSize = 9.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
fun TimelineHeader(channelCount: Int) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(38.dp)
            .background(TvColors.TimelineBg)
            .border(0.5.dp, Color.White.copy(alpha = 0.08f)),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier.width(235.dp),
            contentAlignment = Alignment.CenterStart
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "Lun 13 déc • 20:30",
                    color = TvColors.Accent,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold
                )
                Spacer(Modifier.width(8.dp))
                Box(
                    modifier = Modifier
                        .background(Color.White.copy(alpha = 0.08f), RoundedCornerShape(10.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                ) {
                    Text("$channelCount ch.", color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
        Row(modifier = Modifier.weight(1f)) {
            for (i in 0 until 6) {
                Column(
                    modifier = Modifier.weight(1f),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Box(Modifier.width(1.dp).height(14.dp).background(Color.White.copy(alpha = 0.14f)))
                    Text(
                        text = if (i == 0) "20:30" else "+${i * 30}m",
                        color = if (i == 0) TvColors.Accent else Color.White.copy(alpha = 0.6f),
                        fontSize = 11.sp,
                        fontWeight = if (i == 0) FontWeight.Bold else FontWeight.Medium
                    )
                }
            }
        }
    }
}

@Composable
fun ChannelEpgRow(
    channel: ChannelRow,
    isFocused: Boolean,
    isPlaying: Boolean = false,
    currentProgram: Program? = null,
    nextProgram: Program? = null,
    onFocus: () -> Unit,
    onClick: () -> Unit = {},
    onFavoriteClick: () -> Unit = {}
) {
    val bg = when {
        isFocused -> Color(0xFF193552)
        isPlaying -> Color(0xFF14273C)
        else -> TvColors.RowAlt1
    }
    var starFocused by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(74.dp)
            .background(bg)
            .border(
                if (isFocused) 2.dp else if (isPlaying) 1.dp else 0.dp,
                if (isFocused) TvColors.Accent else TvColors.Accent.copy(alpha = 0.45f),
                RoundedCornerShape(0.dp)
            )
            .onFocusChanged { if (it.isFocused) onFocus() }
            .clickable { onClick() }
    ) {
        // Channel cell
        Row(
            modifier = Modifier
                .width(235.dp)
                .fillMaxHeight()
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "${channel.number}",
                color = if (isFocused || isPlaying) TvColors.Accent else Color.White.copy(alpha = 0.6f),
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.width(30.dp)
            )
            Box(
                modifier = Modifier
                    .size(width = 46.dp, height = 34.dp)
                    .background(Color(0xFF1E2534), RoundedCornerShape(6.dp)),
                contentAlignment = Alignment.Center
            ) {
                Text(channel.name.take(2), color = Color.White.copy(alpha = 0.7f), fontSize = 10.sp)
            }
            Spacer(Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = channel.name,
                        color = Color.White,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1
                    )
                    if (isPlaying) {
                        Spacer(Modifier.width(6.dp))
                        Text("● En lecture", color = TvColors.Green, fontSize = 10.sp)
                    }
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = "★",
                        color = Color(0xFFFFD700),
                        fontSize = 12.sp,
                        modifier = Modifier
                            .background(
                                if (starFocused) Color.White.copy(alpha = 0.22f) else Color.Transparent,
                                RoundedCornerShape(4.dp)
                            )
                            .onFocusChanged { starFocused = it.isFocused }
                            .clickable { onFavoriteClick() }
                            .padding(horizontal = 4.dp, vertical = 2.dp)
                    )
                }
                Text(
                    text = if (currentProgram != null && currentProgram.title.isNotBlank()) currentProgram.title else "● En direct",
                    color = if (currentProgram != null && currentProgram.title.isNotBlank()) Color.White.copy(alpha = 0.7f) else TvColors.Green,
                    fontSize = 11.sp,
                    maxLines = 1
                )
            }
            QualityBadge(channel.quality)
        }
        // Program blocks
        Row(
            modifier = Modifier.weight(1f).fillMaxHeight().padding(horizontal = 4.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            if (currentProgram == null && nextProgram == null) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .background(Color(0xFF161B26), RoundedCornerShape(6.dp))
                        .padding(6.dp),
                    contentAlignment = Alignment.CenterStart
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(6.dp).background(TvColors.Green.copy(alpha = 0.7f), RoundedCornerShape(3.dp)))
                        Spacer(Modifier.width(6.dp))
                        Text("${channel.name}  •  Diffusion en direct (guide EPG non fourni)", color = Color.White.copy(alpha = 0.7f), fontSize = 11.sp, maxLines = 1)
                    }
                }
            } else {
                Box(
                    modifier = Modifier
                        .weight(1.15f)
                        .fillMaxHeight()
                        .background(
                            if (isFocused) Color(0xFF16426B) else Color(0xFF11263D),
                            RoundedCornerShape(6.dp)
                        )
                        .border(
                            if (isFocused) 2.dp else 0.8.dp,
                            TvColors.Accent.copy(alpha = if (isFocused) 1f else 0.25f),
                            RoundedCornerShape(6.dp)
                        )
                        .padding(6.dp)
                ) {
                    Column {
                        Text("EN COURS", color = TvColors.Accent, fontSize = 9.sp, fontWeight = FontWeight.ExtraBold)
                        if (currentProgram != null) {
                            Text("${formatTime(currentProgram.start)} – ${formatTime(currentProgram.stop)}", color = Color.White.copy(alpha = 0.8f), fontSize = 10.sp)
                            Text(currentProgram.title, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                        } else {
                            Text("En direct", color = Color.White.copy(alpha = 0.8f), fontSize = 10.sp)
                            Text(channel.name, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                        }
                    }
                }
                Box(
                    modifier = Modifier
                        .weight(0.85f)
                        .fillMaxHeight()
                        .background(
                            if (isFocused) Color(0xFF1F2B3D) else Color(0xFF171C26),
                            RoundedCornerShape(6.dp)
                        )
                        .border(
                            if (isFocused) 2.dp else 0.dp,
                            if (isFocused) TvColors.Accent else Color.Transparent,
                            RoundedCornerShape(6.dp)
                        )
                        .padding(6.dp)
                ) {
                    Column {
                        Text("À SUIVRE", color = Color.White.copy(alpha = 0.45f), fontSize = 9.sp, fontWeight = FontWeight.Bold)
                        if (nextProgram != null) {
                            Text("${formatTime(nextProgram.start)} – ${formatTime(nextProgram.stop)}", color = Color.White.copy(alpha = 0.6f), fontSize = 10.sp)
                            Text(nextProgram.title, color = Color.White, fontSize = 12.sp, maxLines = 1)
                        } else {
                            Text("", color = Color.White.copy(alpha = 0.6f), fontSize = 10.sp)
                            Text("Programme suivant", color = Color.White, fontSize = 12.sp, maxLines = 1)
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun QualityBadge(quality: String) {
    val color = qualityColor(quality)
    Box(
        modifier = Modifier
            .padding(start = 4.dp)
            .background(color.copy(alpha = 0.2f), RoundedCornerShape(4.dp))
            .border(1.dp, color, RoundedCornerShape(4.dp))
            .padding(horizontal = 4.dp, vertical = 2.dp)
    ) {
        Text(quality, color = color, fontSize = 8.sp, fontWeight = FontWeight.Bold)
    }
}

fun qualityOf(name: String): String = when {
    name.contains("4K", true) -> "4K"
    name.contains("HEVC", true) -> "HEVC"
    name.contains("FHD", true) || name.contains("1080", true) -> "FHD"
    name.contains("HD", true) -> "HD"
    else -> "HD"
}

fun qualityColor(q: String): Color = when (q) {
    "4K" -> Color(0xFFFFB300)
    "HEVC" -> Color(0xFF00E676)
    "FHD" -> Color(0xFF00BFFF)
    "HD" -> Color(0xFF64B5F6)
    else -> Color.White
}

private fun formatTime(ms: Long): String {
    val cal = java.util.Calendar.getInstance()
    cal.timeInMillis = ms
    return "%02d:%02d".format(cal.get(java.util.Calendar.HOUR_OF_DAY), cal.get(java.util.Calendar.MINUTE))
}