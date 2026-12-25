package com.novatv.player.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.key
import com.novatv.player.util.TimingLog
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Tune
import com.novatv.player.ui.home.HomeRailBuilder.GENRES
import androidx.compose.ui.res.dimensionResource
import com.novatv.player.R
import com.novatv.player.ui.home.HomeViewModel
import com.novatv.player.ui.tv.SidebarColumn

/** Sections proposées dans « Personnaliser les lignes » (technique du guide). */
val ALL_WALL_SECTIONS: List<Pair<String, String>> =
    listOf(
        "live" to "📺 En ce moment à la TV (Chaînes françaises HD/SD)",
        "recent_channels" to "🕒 Chaînes récentes (dernières chaînes regardées)",
        "primetime" to "🌙 Ce soir à la TV (21h)",
        "sport" to "⚽ Chaînes Sport en direct",
        "resume" to "🕒 Reprendre la lecture",
        "recent_movies" to "🆕 Nouveautés Films",
        "top_movies" to "🔥 Top 100 Films du moment",
        "random_movies" to "🎲 Films Aléatoires par Catégorie (20 films • 15 min)",
        "recent_series" to "🆕 Nouveautés Séries",
        "top_series" to "🔥 Top 100 Séries du moment",
        "random_series" to "🎲 Séries Aléatoires par Catégorie (20 séries • 15 min)"
    ) + GENRES.map { it.id to "🎲 ${it.label} (20 films aléatoires - dynamique)" }

/** Accueil : menu à gauche, bandeau « À l'affiche », puis les rangées. */
@Composable
fun HomeScreen(
    state: HomeUiState,
    onNavigate: (String) -> Unit = {},
    onCardClick: (RailCard) -> Unit = {},
    onFeaturedClick: () -> Unit = {},
    onMix: () -> Unit = {},
    onRailHidden: (String, Boolean) -> Unit = { _, _ -> },
    onRecentChannelRemove: (String) -> Unit = {},
    onBack: () -> Unit = {},
    onRetry: () -> Unit = {},
    onAddSource: () -> Unit = {},
    rotatingMovies: List<com.novatv.player.model.VodItem> = emptyList(),
    rotatingSeries: List<com.novatv.player.model.VodItem> = emptyList(),
    selectedRandomMovieGenreKey: String = "all",
    selectedRandomSeriesGenreKey: String = "all",
    onRandomMovieGenreSelect: (com.novatv.player.ui.home.HomeViewModel.Companion.GenreSection) -> Unit = {},
    onRandomMovieRefresh: () -> Unit = {},
    onRandomSeriesGenreSelect: (com.novatv.player.ui.home.HomeViewModel.Companion.GenreSection) -> Unit = {},
    onRandomSeriesRefresh: () -> Unit = {},
    /** Lecture de l'état au moment où le bloc se dessine : le tirage suit toujours. */
    stateProvider: () -> HomeUiState = { state },
    movieGenreKeyProvider: () -> String = { selectedRandomMovieGenreKey },
    seriesGenreKeyProvider: () -> String = { selectedRandomSeriesGenreKey }
) {
    val nextDraw = rememberNextDrawText()
    val homeFocusRequester = androidx.compose.runtime.remember { FocusRequester() }
    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(150)
        runCatching { homeFocusRequester.requestFocus() }
    }
    LaunchedEffect(state.movieRotation, state.seriesRotation) {
        if (state.movieRotation > 0 || state.seriesRotation > 0) {
            TimingLog.log(
                "accueil: écran maj · films=${state.movieRotation} (${state.rotatingMovies.take(2).joinToString(" | ") { it.name }}) · " +
                    "séries=${state.seriesRotation} (${state.rotatingSeries.take(2).joinToString(" | ") { it.name }})"
            )
        }
    }
    val choices = ALL_WALL_SECTIONS
    var showPicker = androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    // Chaîne à retirer du rail « Chaînes récentes » : confirmation avant suppression.
    var pendingRemove by remember { mutableStateOf<Pair<String, String>?>(null) }
    pendingRemove?.let { (removeId, removeName) ->
        AlertDialog(
            onDismissRequest = { pendingRemove = null },
            title = { Text("Retirer cette chaîne ?", fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    if (removeName.isBlank()) "Cette chaîne sera retirée du rail Chaînes récentes."
                    else "« $removeName » sera retirée du rail Chaînes récentes."
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        pendingRemove = null
                        onRecentChannelRemove(removeId)
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = HomeColors.Accent)
                ) {
                    Text("Retirer", color = HomeColors.White)
                }
            },
            dismissButton = {
                OutlinedButton(onClick = { pendingRemove = null }) {
                    Text("Annuler")
                }
            },
            containerColor = HomeColors.CardBg
        )
    }
    if (showPicker.value) {
        AlertDialog(
            onDismissRequest = { showPicker.value = false },
            title = { Text("Personnaliser le Mur d'Accueil", fontWeight = FontWeight.Bold) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    choices.forEach { (id, label) ->
                        val visible = id !in state.hidden
                        var rowFocused by remember { mutableStateOf(false) }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .onFocusChanged { rowFocused = it.isFocused }
                                .border(
                                    width = if (rowFocused) 2.dp else 0.dp,
                                    color = if (rowFocused) HomeColors.Cyan else Color.Transparent,
                                    shape = RoundedCornerShape(8.dp)
                                )
                                .background(
                                    if (rowFocused) HomeColors.Accent.copy(alpha = 0.22f) else Color.Transparent,
                                    RoundedCornerShape(8.dp)
                                )
                                .clickable { onRailHidden(id, visible) }
                                .padding(vertical = 8.dp, horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(
                                checked = visible,
                                onCheckedChange = null,
                                colors = androidx.compose.material3.CheckboxDefaults.colors(
                                    checkedColor = HomeColors.Accent
                                )
                            )
                            Spacer(Modifier.width(10.dp))
                            Text(
                                label,
                                color = if (visible) HomeColors.White else HomeColors.White.copy(alpha = 0.6f),
                                fontSize = 14.sp
                            )
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = { showPicker.value = false },
                    colors = ButtonDefaults.buttonColors(containerColor = HomeColors.Accent)
                ) {
                    Text("Enregistrer & Fermer", color = HomeColors.White)
                }
            },
            containerColor = HomeColors.CardBg
        )
    }

    // Menu rétractable comme sur la page TV : plein quand le focus est sur le
    // menu, compact quand on navigue dans le contenu. Revenir en arrière
    // redéploie le menu au lieu de quitter tout de suite.
    var activeFocusArea by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf("CATEGORIES") }
    val fullRailWidth = dimensionResource(R.dimen.rail_width)
    val sidebarWidth = if (activeFocusArea == "CATEGORIES") fullRailWidth else 72.dp
    BackHandler {
        if (activeFocusArea != "CATEGORIES") {
            activeFocusArea = "CATEGORIES"
            runCatching { homeFocusRequester.requestFocus() }
        } else onBack()
    }
    Row(modifier = Modifier.fillMaxSize().background(HomeColors.Bg)) {
        SidebarColumn(
            width = sidebarWidth,
            activeFocusArea = activeFocusArea,
            onFocusAreaChange = { activeFocusArea = it },
            onHomeClick = {},
            onNavigate = { key ->
                activeFocusArea = "GROUPS"
                onNavigate(key)
            },
            selectedKey = "home",
            brand = "tv",
            navigateAll = true,
            selectedFocusRequester = homeFocusRequester
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .onFocusChanged { if (it.hasFocus) activeFocusArea = "GROUPS" }
        ) {
            val displayRails = (if (state.extendedReady) state.visibleRails
            else state.visibleRails.filter { it.id in setOf("live", "recent_channels", "sport", "resume", "primetime") })
                .filter { it.id != "random_movies" && it.id != "random_series" }
            LazyColumn(
                modifier = Modifier.fillMaxSize()
            ) {
                item {
                    val isPeak = remember {
                        java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY) in 18..23
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(
                                Brush.horizontalGradient(
                                    listOf(
                                        HomeColors.Accent.copy(alpha = 0.14f),
                                        HomeColors.Violet.copy(alpha = 0.06f),
                                        Color.Transparent
                                    )
                                )
                            )
                            .padding(start = 24.dp, end = 24.dp, top = 16.dp, bottom = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    "NovaTV",
                                    color = HomeColors.Cyan,
                                    fontSize = 27.sp,
                                    fontWeight = FontWeight.ExtraBold
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    "Accueil",
                                    color = HomeColors.White,
                                    fontSize = 27.sp,
                                    fontWeight = FontWeight.Bold
                                )
                                Spacer(Modifier.width(12.dp))
                                val badgeColor = if (isPeak) HomeColors.Green else HomeColors.Cyan
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(badgeColor.copy(alpha = 0.16f))
                                        .border(1.dp, badgeColor.copy(alpha = 0.55f), RoundedCornerShape(8.dp))
                                        .padding(horizontal = 9.dp, vertical = 4.dp)
                                ) {
                                    Text(
                                        if (isPeak) "🛡 Bouclier 18h-00h actif" else "⚡ Anti-coupure actif",
                                        color = badgeColor,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }
                            Spacer(Modifier.height(3.dp))
                            Text(
                                "Direct, reprises, films et séries · Moteur Nexora Watchdog & Boost",
                                color = HomeColors.Muted,
                                fontSize = 13.sp
                            )
                        }
                        var pickerFocused by remember { mutableStateOf(false) }
                        Surface(
                            onClick = { showPicker.value = true },
                            shape = RoundedCornerShape(10.dp),
                            color = if (pickerFocused) HomeColors.Accent.copy(alpha = 0.28f) else HomeColors.Surface,
                            modifier = Modifier
                                .border(
                                    width = if (pickerFocused) 2.dp else 1.dp,
                                    color = if (pickerFocused) HomeColors.Cyan else HomeColors.Border,
                                    shape = RoundedCornerShape(10.dp)
                                )
                                .onFocusChanged { pickerFocused = it.isFocused }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(Icons.Default.Tune, contentDescription = null, tint = HomeColors.Cyan, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(8.dp))
                                Text("Personnaliser", color = HomeColors.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
                item {
                    QuickAccessBar(onNavigate = onNavigate)
                }
                if (state.featured != null || (!state.loading && state.visibleRails.isNotEmpty())) {
                    item {
                        FeaturedBanner(
                            state = state,
                            onClick = {
                                if (state.featured != null) onFeaturedClick() else onNavigate("tv")
                            }
                        )
                    }
                }
                if (state.loading && state.visibleRails.isEmpty()) {
                    item {
                        HomeLoadingCard(
                            message = state.statusMessage.ifBlank { "Synchronisation de votre IPTV…" }
                        )
                    }
                } else if (!state.loading && state.visibleRails.isEmpty() && state.featured == null) {
                    item {
                        HomeEmptyStateCard(
                            hasSource = state.hasSource,
                            errorMessage = state.errorMessage,
                            onAddSource = onAddSource,
                            onRetry = onRetry
                        )
                    }
                } else if (state.loading && state.statusMessage.isNotBlank()) {
                    item {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 24.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            CircularProgressIndicator(
                                color = HomeColors.Cyan,
                                strokeWidth = 2.dp,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(Modifier.width(10.dp))
                            Text(
                                state.statusMessage,
                                color = HomeColors.Muted,
                                fontSize = 12.sp
                            )
                        }
                    }
                }
                items(displayRails, key = { it.id }) { rail ->
                    val shown = if (rail.id.startsWith("genre_")) {
                        rail.copy(subtitle = "${rail.subtitle} · $nextDraw")
                    } else rail
                    RailRow(
                        rail = shown,
                        onCardClick = onCardClick,
                        onAction = onMix,
                        onRemoveChannel = if (shown.id == "recent_channels") { id ->
                            val name = shown.cards.firstOrNull { it.channel?.id == id }?.title.orEmpty()
                            pendingRemove = id to name
                        } else null
                    )
                }
                item(key = "rail_rotating_movies") {
                    val live = stateProvider()
                    if (live.extendedReady && !live.hidden.contains("random_movies")) {
                        key(live.movieRotation) {
                            RotatingMoviesBlock(
                                items = live.rotatingMovies,
                                rotation = live.movieRotation,
                                selectedKey = movieGenreKeyProvider(),
                                onGenreSelect = onRandomMovieGenreSelect,
                                onRefresh = onRandomMovieRefresh,
                                onCardClick = onCardClick,
                                countdown = nextDraw
                            )
                        }
                    }
                }
                item(key = "rail_rotating_series") {
                    val live = stateProvider()
                    if (live.extendedReady && !live.hidden.contains("random_series")) {
                        key(live.seriesRotation) {
                            RotatingSeriesBlock(
                                items = live.rotatingSeries,
                                rotation = live.seriesRotation,
                                selectedKey = seriesGenreKeyProvider(),
                                onGenreSelect = onRandomSeriesGenreSelect,
                                onRefresh = onRandomSeriesRefresh,
                                onCardClick = onCardClick,
                                countdown = nextDraw
                            )
                        }
                    }
                }
                item { Spacer(Modifier.height(24.dp)) }
            }
        }
    }
}

/** Bandeau « À l'affiche » : film récent tiré au hasard, note, année, résumé. */
@Composable
private fun FeaturedBanner(state: HomeUiState, onClick: () -> Unit) {
    val featured = state.featured
    var focused by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 6.dp)
            .height(285.dp)
            .clip(RoundedCornerShape(16.dp))
            .border(
                width = if (focused) 2.5.dp else 1.dp,
                color = if (focused) HomeColors.Cyan else HomeColors.Border,
                shape = RoundedCornerShape(16.dp)
            )
            .background(
                Brush.linearGradient(
                    listOf(HomeColors.CardElevated, HomeColors.Surface)
                )
            )
            .onFocusChanged { focused = it.hasFocus }
            .clickable { onClick() }
    ) {
        val image = featured?.backdrop ?: featured?.poster
        if (!image.isNullOrBlank()) {
            AsyncImage(
                model = image,
                contentDescription = featured?.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.horizontalGradient(
                        listOf(Color(0xF00A0A0F), Color(0xCC0A0A0F), Color(0x330A0A0F))
                    )
                )
        )
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        listOf(Color.Transparent, Color(0xCC0A0A0F))
                    )
                )
        )
        if (state.loading && featured == null) {
            CircularProgressIndicator(
                modifier = Modifier.align(Alignment.Center),
                color = HomeColors.Cyan
            )
        }
        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .padding(24.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(
                            Brush.horizontalGradient(listOf(HomeColors.Accent, HomeColors.Violet))
                        )
                        .padding(horizontal = 10.dp, vertical = 5.dp)
                ) {
                    Text(
                        if (featured != null) "🔥 ${featured.badge}" else "📺 EN DIRECT",
                        color = Color.White,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
                if (!featured?.year.isNullOrBlank()) {
                    Spacer(Modifier.width(10.dp))
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(Color(0x33FFFFFF))
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Text(
                            featured?.year.orEmpty(),
                            color = HomeColors.White,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
                val rating = featured?.rating.orEmpty()
                if (rating.isNotBlank() && rating != "0,0") {
                    Spacer(Modifier.width(10.dp))
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(HomeColors.Green.copy(alpha = 0.20f))
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Text(
                            "★ $rating",
                            color = HomeColors.Green,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            Text(
                text = featured?.title ?: "Vos chaînes TV en direct sont prêtes",
                color = HomeColors.White,
                fontSize = 28.sp,
                fontWeight = FontWeight.ExtraBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = featured?.plot ?: "Regardez vos chaînes en continu avec le Bouclier 18h-00h et le retard réglable jusqu'à 1 min 30.",
                color = HomeColors.White.copy(alpha = 0.80f),
                fontSize = 13.sp,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(14.dp))
            Button(
                onClick = onClick,
                shape = RoundedCornerShape(10.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (focused) HomeColors.Cyan else HomeColors.Accent
                )
            ) {
                Text(
                    if (featured != null) "▶  Découvrir & Regarder" else "▶  Ouvrir la TV en direct",
                    color = if (focused) Color(0xFF0A0A0F) else Color.White,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}

@Composable
private fun HomeLoadingCard(message: String) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 18.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(HomeColors.Surface)
            .border(1.dp, HomeColors.Border, RoundedCornerShape(16.dp))
            .padding(horizontal = 28.dp, vertical = 34.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator(color = HomeColors.Cyan, strokeWidth = 3.dp)
            Spacer(Modifier.height(16.dp))
            Text(
                "Préparation de l'accueil NovaTV…",
                color = HomeColors.White,
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold
            )
            Spacer(Modifier.height(6.dp))
            Text(
                message,
                color = HomeColors.Muted,
                fontSize = 13.sp
            )
        }
    }
}

@Composable
private fun HomeEmptyStateCard(
    hasSource: Boolean,
    errorMessage: String,
    onAddSource: () -> Unit,
    onRetry: () -> Unit
) {
    var addFocused by remember { mutableStateOf(false) }
    var retryFocused by remember { mutableStateOf(false) }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 18.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(
                Brush.linearGradient(
                    listOf(HomeColors.Surface, HomeColors.CardElevated)
                )
            )
            .border(1.dp, HomeColors.Border, RoundedCornerShape(16.dp))
            .padding(28.dp)
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Text(
                if (!hasSource) "Aucune IPTV configurée"
                else if (errorMessage.isNotBlank()) "Connexion au portail impossible"
                else "Aucun contenu disponible pour l'instant",
                color = HomeColors.White,
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold
            )
            Spacer(Modifier.height(8.dp))
            Text(
                when {
                    !hasSource -> "Ajoutez votre portail Stalker (URL + MAC), Xtream Codes ou playlist M3U pour charger la TV en direct, les films et les séries."
                    errorMessage.isNotBlank() -> errorMessage
                    else -> "Votre source est enregistrée mais aucune chaîne ni film n'a encore été chargé. Relancez une synchronisation ou vérifiez vos identifiants."
                },
                color = HomeColors.Muted,
                fontSize = 14.sp
            )
            Spacer(Modifier.height(18.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(
                    onClick = onAddSource,
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (addFocused) HomeColors.Cyan else HomeColors.Accent
                    ),
                    modifier = Modifier
                        .border(
                            if (addFocused) 2.dp else 0.dp,
                            Color.White,
                            RoundedCornerShape(10.dp)
                        )
                        .onFocusChanged { addFocused = it.isFocused }
                ) {
                    Text(
                        if (!hasSource) "＋  Ajouter une IPTV" else "⚙  Gérer l'IPTV",
                        color = if (addFocused) Color(0xFF0A0A0F) else Color.White,
                        fontWeight = FontWeight.Bold
                    )
                }
                if (hasSource) {
                    OutlinedButton(
                        onClick = onRetry,
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = HomeColors.Cyan),
                        modifier = Modifier
                            .border(
                                if (retryFocused) 2.dp else 1.dp,
                                if (retryFocused) HomeColors.Cyan else HomeColors.Border,
                                RoundedCornerShape(10.dp)
                            )
                            .onFocusChanged { retryFocused = it.isFocused }
                    ) {
                        Text("↻  Actualiser", fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

/** Une rangée : titre, sous-titre, bouton « Mélanger » éventuel, vignettes. */
@Composable
private fun RailRow(
    rail: HomeRail,
    onCardClick: (RailCard) -> Unit,
    onAction: () -> Unit,
    onRemoveChannel: ((String) -> Unit)? = null
) {
    val barColor = when {
        rail.id == "top_movies" || rail.id == "top_series" -> Color(0xFFFFB300)
        rail.id == "resume" -> Color(0xFFE53935)
        rail.id == "sport" -> Color(0xFF00E676)
        else -> HomeColors.Accent
    }
    val barHeight = if (rail.subtitle.isNotBlank()) 34.dp else 20.dp
    Column(modifier = Modifier.padding(vertical = 12.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .width(4.dp)
                    .height(barHeight)
                    .clip(RoundedCornerShape(2.dp))
                    .background(barColor)
            )
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    rail.title,
                    color = HomeColors.White,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold
                )
                if (rail.subtitle.isNotBlank()) {
                    Text(
                        rail.subtitle,
                        color = HomeColors.White.copy(alpha = 0.55f),
                        fontSize = 12.sp
                    )
                }
            }
            if (rail.actionLabel.isNotBlank()) {
                var actionFocused by remember { mutableStateOf(false) }
                OutlinedButton(
                    onClick = onAction,
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = if (actionFocused) HomeColors.Cyan else HomeColors.Accent
                    ),
                    modifier = Modifier
                        .onFocusChanged { actionFocused = it.isFocused }
                        .border(
                            width = if (actionFocused) 2.dp else 1.dp,
                            color = if (actionFocused) HomeColors.Cyan else HomeColors.Border,
                            shape = RoundedCornerShape(50)
                        )
                ) {
                    Text("🔄 ${rail.actionLabel}", fontSize = 12.sp, fontWeight = if (actionFocused) FontWeight.Bold else FontWeight.Normal)
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        // Clé de défilement : un nouveau tirage repart du premier film au lieu
        // de garder l'ancienne vignette à gauche (liste ancrée par clé).
        val laneKey = rail.cards.take(3).joinToString("|") { card ->
            card.vodItem?.id ?: card.channel?.id ?: card.title
        }
        if (rail.actionLabel.isNotBlank()) {
            LaunchedEffect(rail.id, laneKey) {
                TimingLog.log(
                    "accueil: rangée dessinée · ${rail.id} · " +
                        rail.cards.take(2).joinToString(" | ") { card -> card.title }
                )
            }
        }
        key(laneKey) {
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 24.dp)
            ) {
                items(rail.cards, key = { it.vodItem?.id ?: it.channel?.id ?: it.title }) { card ->
                    RailCardView(
                        card = card,
                        onClick = { onCardClick(card) },
                        onRemove = if (onRemoveChannel != null && card.channel != null) {
                            { onRemoveChannel.invoke(card.channel.id) }
                        } else null
                    )
                }
            }
        }
    }
}

/** Vignette d'une rangée : affiche, étiquette de qualité, titre, note et année. */
@Composable
private fun RailCardView(card: RailCard, onClick: () -> Unit, onRemove: (() -> Unit)? = null) {
    var focused by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    var removeFocused by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    val hasImage = !card.imageUrl.isNullOrBlank()
    Box(
        modifier = Modifier
            .width(150.dp)
            .height(220.dp)
            .clip(RoundedCornerShape(12.dp))
            .border(
                width = if (focused) 2.5.dp else 1.dp,
                color = if (focused) HomeColors.Cyan else HomeColors.Border,
                shape = RoundedCornerShape(12.dp)
            )
            .background(if (focused) Color(0xFF193552) else HomeColors.CardBg)
            .onFocusChanged { focused = it.isFocused }
            .clickable { onClick() }
    ) {
        if (hasImage) {
            AsyncImage(
                model = card.imageUrl,
                contentDescription = card.title,
                contentScale = if (card.channel != null) ContentScale.Fit else ContentScale.Crop,
                modifier = Modifier.fillMaxSize().padding(if (card.channel != null) 14.dp else 0.dp)
            )
        } else {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    if (card.channel != null) "📺" else "🎬",
                    fontSize = 36.sp,
                    color = HomeColors.Muted.copy(alpha = 0.5f)
                )
            }
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        listOf(Color(0x00000000), Color(0x66000000), Color(0xE6000000))
                    )
                )
        )
        if (card.rank > 0) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(6.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color(0xFFFFB300))
                    .padding(horizontal = 7.dp, vertical = 3.dp)
            ) {
                Text(
                    "TOP ${card.rank}",
                    color = Color(0xFF1A1A1A),
                    fontSize = 10.sp,
                    fontWeight = FontWeight.ExtraBold
                )
            }
        }
        if (onRemove != null) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(4.dp)
                    .size(28.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (removeFocused) Color(0xFFE53935) else Color(0xCC000000))
                    .border(
                        width = if (removeFocused) 2.dp else 1.dp,
                        color = if (removeFocused) HomeColors.White else HomeColors.Border,
                        shape = RoundedCornerShape(8.dp)
                    )
                    .onFocusChanged { removeFocused = it.isFocused }
                    .clickable { onRemove() },
                contentAlignment = Alignment.Center
            ) {
                Text("✕", color = HomeColors.White, fontSize = 13.sp, fontWeight = FontWeight.Bold)
            }
        }
        if (card.badge.isNotBlank()) {
            Box(
                modifier = Modifier
                    .align(if (card.rank > 0) Alignment.TopEnd else Alignment.TopStart)
                    .padding(6.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(
                        if (card.badge == "DIRECT") Color(0xFFE53935)
                        else Color(0xCC000000)
                    )
                    .padding(horizontal = 6.dp, vertical = 2.dp)
            ) {
                Text(
                    if (card.badge == "DIRECT") "● DIRECT" else card.badge,
                    color = HomeColors.White,
                    fontSize = 9.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }
        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .padding(8.dp)
        ) {
            Text(
                card.title,
                color = HomeColors.White,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            if (card.rating.isNotBlank() || card.year.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (card.rating.isNotBlank()) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .background(Color(0xCC000000))
                                .padding(horizontal = 4.dp, vertical = 1.dp)
                        ) {
                            Text(
                                "★ ${card.rating}",
                                color = Color(0xFFFFC107),
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        Spacer(Modifier.width(6.dp))
                    }
                    if (card.year.isNotBlank()) {
                        Text(
                            card.year,
                            color = HomeColors.White.copy(alpha = 0.75f),
                            fontSize = 10.sp
                        )
                    }
                }
            }
        }
    }
}

/** Rail « 20 Films Aléatoires » avec onglets de catégories et bouton Mélanger. */
@Composable
private fun RotatingMoviesBlock(
    items: List<com.novatv.player.model.VodItem>,
    rotation: Long,
    selectedKey: String,
    onGenreSelect: (HomeViewModel.Companion.GenreSection) -> Unit,
    onRefresh: () -> Unit,
    onCardClick: (RailCard) -> Unit,
    countdown: String
) {
    val selected = HomeViewModel.RANDOM_MOVIE_CATEGORIES.firstOrNull { it.key == selectedKey }
        ?: HomeViewModel.RANDOM_MOVIE_CATEGORIES.first()
    LaunchedEffect(rotation, items.firstOrNull()?.id) {
        TimingLog.log(
            "accueil: bloc films dessiné · tirage=$rotation · ${selected.displayName} · " +
                items.take(2).joinToString(" | ") { it.name }
        )
    }
    Column(modifier = Modifier.padding(vertical = 12.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    "🎲 ${if (selected.key == "all") "20 Films Aléatoires" else "20 Films ${selected.displayName}"}",
                    color = HomeColors.White,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    "Tirage n°$rotation · $countdown · Nouveau tirage en changeant de catégorie",
                    color = HomeColors.White.copy(alpha = 0.55f),
                    fontSize = 12.sp
                )
            }
            DynamicRefreshPill(label = "Mélanger 20 films", onClick = onRefresh)
        }
        Spacer(Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                .padding(horizontal = 24.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            HomeViewModel.RANDOM_MOVIE_CATEGORIES.forEach { genre ->
                DynamicCategoryChip(
                    label = genre.displayName,
                    selected = genre.key == selectedKey,
                    onClick = { onGenreSelect(genre) }
                )
            }
        }
        Spacer(Modifier.height(12.dp))
        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = PaddingValues(horizontal = 24.dp)
        ) {
            items(items, key = { it.id }) { vod ->
                VodPosterCard(vod = vod, onClick = { onCardClick(RailCard(title = vod.name, vodItem = vod)) })
            }
        }
    }
}

/** Rail « 20 Séries Aléatoires » avec onglets de catégories et bouton Mélanger. */
@Composable
private fun RotatingSeriesBlock(
    items: List<com.novatv.player.model.VodItem>,
    rotation: Long,
    selectedKey: String,
    onGenreSelect: (HomeViewModel.Companion.GenreSection) -> Unit,
    onRefresh: () -> Unit,
    onCardClick: (RailCard) -> Unit,
    countdown: String
) {
    val selected = HomeViewModel.RANDOM_SERIES_CATEGORIES.firstOrNull { it.key == selectedKey }
        ?: HomeViewModel.RANDOM_SERIES_CATEGORIES.first()
    LaunchedEffect(rotation, items.firstOrNull()?.id) {
        TimingLog.log(
            "accueil: bloc séries dessiné · tirage=$rotation · ${selected.displayName} · " +
                items.take(2).joinToString(" | ") { it.name }
        )
    }
    Column(modifier = Modifier.padding(vertical = 12.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    "🎲 ${if (selected.key == "all") "20 Séries Aléatoires" else "20 Séries ${selected.displayName}"}",
                    color = HomeColors.White,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    "Tirage n°$rotation · $countdown · Nouveau tirage en changeant de catégorie",
                    color = HomeColors.White.copy(alpha = 0.55f),
                    fontSize = 12.sp
                )
            }
            DynamicRefreshPill(label = "Mélanger 20 séries", onClick = onRefresh)
        }
        Spacer(Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                .padding(horizontal = 24.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            HomeViewModel.RANDOM_SERIES_CATEGORIES.forEach { genre ->
                DynamicCategoryChip(
                    label = genre.displayName,
                    selected = genre.key == selectedKey,
                    onClick = { onGenreSelect(genre) }
                )
            }
        }
        Spacer(Modifier.height(12.dp))
        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = PaddingValues(horizontal = 24.dp)
        ) {
            items(items, key = { it.id }) { vod ->
                VodPosterCard(vod = vod, onClick = { onCardClick(RailCard(title = vod.name, vodItem = vod)) })
            }
        }
    }
}

@Composable
private fun QuickAccessBar(onNavigate: (String) -> Unit) {
    val entries = remember {
        listOf(
            Triple("tv", "📺", "TV en direct"),
            Triple("movies", "🎬", "Films"),
            Triple("series", "🍿", "Séries"),
            Triple("guide", "🗓", "Guide EPG"),
            Triple("downloads", "⬇", "Hors-ligne"),
            Triple("search", "🔍", "Recherche")
        )
    }
    LazyRow(
        modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        contentPadding = PaddingValues(horizontal = 24.dp)
    ) {
        items(entries, key = { it.first }) { (key, icon, label) ->
            var focused by remember { mutableStateOf(false) }
            Surface(
                onClick = { onNavigate(key) },
                shape = RoundedCornerShape(10.dp),
                color = if (focused) HomeColors.Accent.copy(alpha = 0.25f) else HomeColors.Surface,
                modifier = Modifier
                    .border(
                        width = if (focused) 2.dp else 1.dp,
                        color = if (focused) HomeColors.Cyan else HomeColors.Border,
                        shape = RoundedCornerShape(10.dp)
                    )
                    .onFocusChanged { focused = it.isFocused }
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(icon, fontSize = 14.sp)
                    Spacer(Modifier.width(7.dp))
                    Text(
                        label,
                        color = HomeColors.White,
                        fontSize = 13.sp,
                        fontWeight = if (focused) FontWeight.Bold else FontWeight.Medium
                    )
                }
            }
        }
    }
}

@Composable
private fun DynamicRefreshPill(label: String, onClick: () -> Unit) {
    var focused by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(20.dp),
        color = if (focused) HomeColors.Accent.copy(alpha = 0.35f) else HomeColors.Accent.copy(alpha = 0.15f),
        modifier = Modifier
            .border(if (focused) 2.dp else 0.dp, HomeColors.Accent, RoundedCornerShape(20.dp))
            .onFocusChanged { focused = it.isFocused }
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("🔄 $label", color = HomeColors.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        }
    }
}

/**
 * Temps restant avant le prochain tirage automatique (quart d'heure suivant).
 * La valeur est recalculée au changement de minute : « prochain tirage dans 12 min ».
 */
@Composable
private fun rememberNextDrawText(): String {
    val holder = androidx.compose.runtime.remember {
        androidx.compose.runtime.mutableStateOf(nextDrawText())
    }
    LaunchedEffect(Unit) {
        while (true) {
            val now = System.currentTimeMillis()
            val nextMinute = ((now / 60_000L) + 1) * 60_000L
            kotlinx.coroutines.delay((nextMinute - now).coerceAtLeast(1_000L))
            holder.value = nextDrawText()
        }
    }
    // Au retour dans l'application, le texte est recalculé tout de suite
    // (les minuteurs peuvent être gelés pendant la veille).
    androidx.lifecycle.compose.LifecycleResumeEffect(holder) {
        holder.value = nextDrawText()
        onPauseOrDispose { }
    }
    return holder.value
}

/** « prochain tirage dans 12 min » : le tirage change à chaque quart d'heure. */
internal fun nextDrawText(now: Long = System.currentTimeMillis()): String {
    val slotMs = 15 * 60 * 1000L
    val remain = slotMs - (now % slotMs)
    val minutes = ((remain + 59_999L) / 60_000L).coerceAtLeast(1L)
    return "prochain tirage dans $minutes min"
}

@Composable
private fun DynamicCategoryChip(label: String, selected: Boolean, onClick: () -> Unit) {
    var focused by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(16.dp),
        color = if (selected) HomeColors.Accent else if (focused) HomeColors.CardBg.copy(alpha = 0.85f) else HomeColors.CardBg,
        modifier = Modifier
            .border(if (focused) 2.dp else 0.dp, HomeColors.Accent, RoundedCornerShape(16.dp))
            .onFocusChanged { focused = it.isFocused }
    ) {
        Text(
            label,
            color = if (selected) HomeColors.White else HomeColors.White.copy(alpha = 0.8f),
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
        )
    }
}

@Composable
private fun VodPosterCard(vod: com.novatv.player.model.VodItem, onClick: () -> Unit) {
    var focused by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    val hasPoster = !vod.poster.isNullOrBlank()
    Box(
        modifier = Modifier
            .width(150.dp)
            .height(220.dp)
            .clip(RoundedCornerShape(12.dp))
            .border(
                width = if (focused) 2.5.dp else 1.dp,
                color = if (focused) HomeColors.Cyan else HomeColors.Border,
                shape = RoundedCornerShape(12.dp)
            )
            .background(if (focused) Color(0xFF193552) else HomeColors.CardBg)
            .onFocusChanged { focused = it.isFocused }
            .clickable { onClick() }
    ) {
        if (hasPoster) {
            AsyncImage(
                model = vod.poster,
                contentDescription = vod.name,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("🎬", fontSize = 36.sp, color = HomeColors.Muted.copy(alpha = 0.5f))
            }
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        listOf(Color(0x00000000), Color(0x66000000), Color(0xE6000000))
                    )
                )
        )
        Column(
            modifier = Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(8.dp)
        ) {
            Text(
                vod.name,
                color = HomeColors.White,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
