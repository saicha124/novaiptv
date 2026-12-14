package com.novatv.player.ui.home

import androidx.compose.foundation.background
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
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
import com.novatv.player.ui.home.HomeViewModel
import com.novatv.player.ui.tv.SIDEBAR_ITEMS

/** Sections proposées dans « Personnaliser les lignes » (technique du guide). */
val ALL_WALL_SECTIONS: List<Pair<String, String>> =
    listOf(
        "live" to "📺 En ce moment à la TV (Chaînes françaises HD/SD)",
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
    onBack: () -> Unit = {},
    rotatingMovies: List<com.novatv.player.model.VodItem> = emptyList(),
    rotatingSeries: List<com.novatv.player.model.VodItem> = emptyList(),
    selectedRandomMovieGenreKey: String = "all",
    selectedRandomSeriesGenreKey: String = "all",
    onRandomMovieGenreSelect: (com.novatv.player.ui.home.HomeViewModel.Companion.GenreSection) -> Unit = {},
    onRandomMovieRefresh: () -> Unit = {},
    onRandomSeriesGenreSelect: (com.novatv.player.ui.home.HomeViewModel.Companion.GenreSection) -> Unit = {},
    onRandomSeriesRefresh: () -> Unit = {}
) {
    BackHandler { onBack() }
    val choices = ALL_WALL_SECTIONS
    var showPicker = androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    if (showPicker.value) {
        AlertDialog(
            onDismissRequest = { showPicker.value = false },
            title = { Text("Personnaliser le Mur d'Accueil", fontWeight = FontWeight.Bold) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    choices.forEach { (id, label) ->
                        val visible = id !in state.hidden
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onRailHidden(id, visible) }
                                .padding(vertical = 8.dp, horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(
                                checked = visible,
                                onCheckedChange = { checked -> onRailHidden(id, !checked) },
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

    Row(modifier = Modifier.fillMaxSize().background(HomeColors.Bg)) {
        HomeSidebar(onNavigate = onNavigate)
        Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
            val displayRails = (if (state.extendedReady) state.visibleRails
            else state.visibleRails.filter { it.id in setOf("live", "sport", "resume", "primetime") })
                .filter { it.id != "random_movies" && it.id != "random_series" }
            LazyColumn(modifier = Modifier.fillMaxSize()) {
                item {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 24.dp, end = 24.dp, top = 18.dp, bottom = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    "Accueil",
                                    color = HomeColors.White,
                                    fontSize = 27.sp,
                                    fontWeight = FontWeight.ExtraBold
                                )
                            }
                            Spacer(Modifier.height(4.dp))
                            Text(
                                "TV en direct, reprises, nouveautés et Top du moment",
                                color = HomeColors.White.copy(alpha = 0.62f),
                                fontSize = 13.sp
                            )
                        }
                        Surface(
                            onClick = { showPicker.value = true },
                            shape = RoundedCornerShape(10.dp),
                            color = HomeColors.Accent.copy(alpha = 0.15f)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(Icons.Default.Tune, contentDescription = null, tint = HomeColors.Accent, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(8.dp))
                                Text("Personnaliser les lignes", color = HomeColors.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
                item {
                    FeaturedBanner(state = state, onClick = onFeaturedClick)
                }
                if (state.loading && state.rails.isEmpty()) {
                    item {
                        Box(
                            modifier = Modifier.fillMaxWidth().height(220.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            CircularProgressIndicator(color = HomeColors.Accent)
                        }
                    }
                }
                items(displayRails, key = { it.id }) { rail ->
                    RailRow(rail = rail, onCardClick = onCardClick, onAction = onMix)
                }
                if (state.extendedReady && !state.hidden.contains("random_movies")) {
                    item(key = "rail_rotating_movies") {
                        RotatingMoviesBlock(
                            items = rotatingMovies,
                            selectedKey = selectedRandomMovieGenreKey,
                            onGenreSelect = onRandomMovieGenreSelect,
                            onRefresh = onRandomMovieRefresh,
                            onCardClick = onCardClick
                        )
                    }
                }
                if (state.extendedReady && !state.hidden.contains("random_series")) {
                    item(key = "rail_rotating_series") {
                        RotatingSeriesBlock(
                            items = rotatingSeries,
                            selectedKey = selectedRandomSeriesGenreKey,
                            onGenreSelect = onRandomSeriesGenreSelect,
                            onRefresh = onRandomSeriesRefresh,
                            onCardClick = onCardClick
                        )
                    }
                }
                item { Spacer(Modifier.height(24.dp)) }
            }
        }
    }
}

/** Menu principal : mêmes entrées que le reste de l'application. */
@Composable
private fun HomeSidebar(onNavigate: (String) -> Unit) {
    Column(
        modifier = Modifier
            .width(104.dp)
            .fillMaxHeight()
            .background(Color(0xFF0D1220))
            .verticalScroll(rememberScrollState())
            .padding(vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            "N",
            color = HomeColors.Accent,
            fontSize = 24.sp,
            fontWeight = FontWeight.ExtraBold,
            modifier = Modifier.padding(bottom = 10.dp)
        )
        SIDEBAR_ITEMS.forEach { item ->
            val selected = item.key == "home"
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 2.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(
                        if (selected) HomeColors.Accent.copy(alpha = 0.16f) else Color.Transparent
                    )
                    .clickable { onNavigate(item.key) }
                    .padding(vertical = 7.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(
                    imageVector = item.icon,
                    contentDescription = item.label,
                    tint = if (selected) HomeColors.Accent else HomeColors.White.copy(alpha = 0.85f),
                    modifier = Modifier.size(22.dp)
                )
                Spacer(Modifier.height(3.dp))
                Text(
                    item.label,
                    color = if (selected) HomeColors.Accent else HomeColors.White.copy(alpha = 0.7f),
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

/** Bandeau « À l'affiche » : film récent tiré au hasard, note, année, résumé. */
@Composable
private fun FeaturedBanner(state: HomeUiState, onClick: () -> Unit) {
    val featured = state.featured
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp)
            .height(300.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(Color(0xFF1A2333))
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
                        listOf(Color(0xE6000000), Color(0x99000000), Color(0x22000000))
                    )
                )
        )
        if (state.loading && featured == null) {
            CircularProgressIndicator(
                modifier = Modifier.align(Alignment.Center),
                color = HomeColors.Accent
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
                        .background(Color(0xFFE53935))
                        .padding(horizontal = 10.dp, vertical = 5.dp)
                ) {
                    Text(
                        "🔥 ${featured?.badge ?: "À L'AFFICHE"}",
                        color = HomeColors.White,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
                if (!featured?.year.isNullOrBlank()) {
                    Spacer(Modifier.width(10.dp))
                    Text(
                        featured?.year.orEmpty(),
                        color = HomeColors.White.copy(alpha = 0.75f),
                        fontSize = 13.sp
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            Text(
                text = featured?.title ?: "Film à l'affiche",
                color = HomeColors.White,
                fontSize = 30.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = featured?.plot ?: "Description en cours de chargement…",
                color = HomeColors.White.copy(alpha = 0.8f),
                fontSize = 14.sp,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(
                    onClick = onClick,
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF3A3F4B))
                ) {
                    Text(
                        "▶  Découvrir & Regarder",
                        color = HomeColors.White,
                        fontWeight = FontWeight.Bold
                    )
                }
                val rating = featured?.rating.orEmpty()
                if (rating.isNotBlank() && rating != "0,0") {
                    Spacer(Modifier.width(14.dp))
                    Text(
                        "★ $rating",
                        color = HomeColors.Green,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    }
}

/** Une rangée : titre, sous-titre, bouton « Mélanger » éventuel, vignettes. */
@Composable
private fun RailRow(rail: HomeRail, onCardClick: (RailCard) -> Unit, onAction: () -> Unit) {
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
                OutlinedButton(
                    onClick = onAction,
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = HomeColors.Accent
                    )
                ) {
                    Text("🔄 ${rail.actionLabel}", fontSize = 12.sp)
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 24.dp)
        ) {
            items(rail.cards) { card ->
                RailCardView(card = card, onClick = { onCardClick(card) })
            }
        }
    }
}

/** Vignette d'une rangée : affiche, étiquette de qualité, titre, note et année. */
@Composable
private fun RailCardView(card: RailCard, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .width(150.dp)
            .height(220.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(HomeColors.CardBg)
            .clickable { onClick() }
    ) {
        card.imageUrl?.takeIf { it.isNotBlank() }?.let { url ->
            AsyncImage(
                model = url,
                contentDescription = card.title,
                contentScale = if (card.channel != null) ContentScale.Fit else ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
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
        if (card.badge.isNotBlank()) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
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
    selectedKey: String,
    onGenreSelect: (HomeViewModel.Companion.GenreSection) -> Unit,
    onRefresh: () -> Unit,
    onCardClick: (RailCard) -> Unit
) {
    val selected = HomeViewModel.RANDOM_MOVIE_CATEGORIES.firstOrNull { it.key == selectedKey }
        ?: HomeViewModel.RANDOM_MOVIE_CATEGORIES.first()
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
                    "Renouvellement automatique toutes les 15 min ou en changeant de catégorie",
                    color = HomeColors.White.copy(alpha = 0.55f),
                    fontSize = 12.sp
                )
            }
            DynamicRefreshPill(label = "Mélanger 20 films", onClick = onRefresh)
        }
        Spacer(Modifier.height(10.dp))
        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(horizontal = 24.dp)
        ) {
            items(HomeViewModel.RANDOM_MOVIE_CATEGORIES.size) { idx ->
                val genre = HomeViewModel.RANDOM_MOVIE_CATEGORIES[idx]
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
            items(items.size) { idx ->
                val vod = items[idx]
                VodPosterCard(vod = vod, onClick = { onCardClick(RailCard(title = vod.name, vodItem = vod)) })
            }
        }
    }
}

/** Rail « 20 Séries Aléatoires » avec onglets de catégories et bouton Mélanger. */
@Composable
private fun RotatingSeriesBlock(
    items: List<com.novatv.player.model.VodItem>,
    selectedKey: String,
    onGenreSelect: (HomeViewModel.Companion.GenreSection) -> Unit,
    onRefresh: () -> Unit,
    onCardClick: (RailCard) -> Unit
) {
    val selected = HomeViewModel.RANDOM_SERIES_CATEGORIES.firstOrNull { it.key == selectedKey }
        ?: HomeViewModel.RANDOM_SERIES_CATEGORIES.first()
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
                    "Renouvellement automatique toutes les 15 min ou en changeant de catégorie",
                    color = HomeColors.White.copy(alpha = 0.55f),
                    fontSize = 12.sp
                )
            }
            DynamicRefreshPill(label = "Mélanger 20 séries", onClick = onRefresh)
        }
        Spacer(Modifier.height(10.dp))
        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(horizontal = 24.dp)
        ) {
            items(HomeViewModel.RANDOM_SERIES_CATEGORIES.size) { idx ->
                val genre = HomeViewModel.RANDOM_SERIES_CATEGORIES[idx]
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
            items(items.size) { idx ->
                val vod = items[idx]
                VodPosterCard(vod = vod, onClick = { onCardClick(RailCard(title = vod.name, vodItem = vod)) })
            }
        }
    }
}

@Composable
private fun DynamicRefreshPill(label: String, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(20.dp),
        color = HomeColors.Accent.copy(alpha = 0.15f)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("🔄 $label", color = HomeColors.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun DynamicCategoryChip(label: String, selected: Boolean, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(16.dp),
        color = if (selected) HomeColors.Accent else HomeColors.CardBg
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
    Box(
        modifier = Modifier
            .width(150.dp)
            .height(220.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(HomeColors.CardBg)
            .clickable { onClick() }
    ) {
        vod.poster?.takeIf { it.isNotBlank() }?.let { url ->
            AsyncImage(
                model = url,
                contentDescription = vod.name,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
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
