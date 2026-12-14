package com.novatv.player.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.LocalMovies
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.PlaylistAdd
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Explore
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.novatv.player.model.Channel
import com.novatv.player.model.VodItem

data class RailCard(
    val title: String,
    val subtitle: String = "",
    val imageUrl: String? = null,
    val vodItem: VodItem? = null,
    val channel: Channel? = null
)

data class HomeRail(val title: String, val cards: List<RailCard>)

data class HomeNavItem(val label: String, val icon: ImageVector, val key: String)

val HOME_NAV_ITEMS = listOf(
    HomeNavItem("Accueil", Icons.Default.Home, "home"),
    HomeNavItem("TV", Icons.Default.Tv, "tv"),
    HomeNavItem("Guide", Icons.Default.DateRange, "guide"),
    HomeNavItem("Films", Icons.Default.Movie, "movies"),
    HomeNavItem("Séries", Icons.Default.LocalMovies, "series"),
    HomeNavItem("Ma liste", Icons.Default.BookmarkBorder, "myList"),
    HomeNavItem("Replay", Icons.Default.History, "replay"),
    HomeNavItem("Mosaïque", Icons.Default.Dashboard, "multi"),
    HomeNavItem("Enregistrements", Icons.Default.FiberManualRecord, "recordings"),
    HomeNavItem("Téléchargements", Icons.Default.Download, "downloads"),
    HomeNavItem("Sources IPTV", Icons.Default.PlaylistAdd, "sources"),
    HomeNavItem("Recherche", Icons.Default.Search, "search"),
    HomeNavItem("Découverte", Icons.Default.Explore, "discovery"),
    HomeNavItem("Paramètres", Icons.Default.Settings, "settings")
)

@Composable
fun HomeScreen(
    state: HomeUiState,
    onNavigate: (String) -> Unit = {},
    onCardClick: (RailCard) -> Unit = {},
    onFeaturedClick: () -> Unit = {},
    onBack: () -> Unit = {}
) {
    Row(modifier = Modifier.fillMaxSize().background(HomeColors.Bg)) {
        Column(
            modifier = Modifier
                .width(72.dp)
                .fillMaxHeight()
                .background(HomeColors.CardBg)
                .verticalScroll(rememberScrollState())
                .padding(vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            HOME_NAV_ITEMS.forEach { item ->
                Box(
                    modifier = Modifier
                        .size(56.dp)
                        .padding(4.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { onNavigate(item.key) },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = item.icon,
                        contentDescription = item.label,
                        tint = HomeColors.White,
                        modifier = Modifier.size(24.dp)
                    )
                }
            }
        }
        Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(200.dp)
                    .background(
                        Brush.verticalGradient(listOf(Color(0xFF1A2333), Color(0xFF0A0A0F)))
                    )
            ) {
                state.featured?.poster?.takeIf { !it.isNullOrBlank() }?.let { url ->
                    AsyncImage(
                        model = url,
                        contentDescription = state.featured?.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                }
                if (state.loading && state.featured == null) {
                    CircularProgressIndicator(
                        modifier = Modifier.align(Alignment.Center),
                        color = HomeColors.Accent
                    )
                }
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xCC000000))))
                        .fillMaxWidth()
                        .padding(24.dp)
                ) {
                    Text(
                        text = state.featured?.title ?: "Film à l'affiche",
                        color = HomeColors.White,
                        fontSize = 28.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = state.featured?.plot ?: "Description non disponible.",
                        color = HomeColors.White.copy(alpha = 0.65f),
                        fontSize = 13.sp,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.height(8.dp))
                    Button(
                        onClick = onFeaturedClick,
                        colors = ButtonDefaults.buttonColors(containerColor = HomeColors.Accent)
                    ) {
                        Text("Regarder", color = HomeColors.White, fontWeight = FontWeight.Bold)
                    }
                }
            }
            if (state.loading && state.rails.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = HomeColors.Accent)
                }
            } else {
                LazyColumn(modifier = Modifier.weight(1f)) {
                    items(state.rails) { rail ->
                        Column(modifier = Modifier.padding(vertical = 8.dp)) {
                            Text(
                                text = rail.title,
                                color = HomeColors.White,
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                            )
                            LazyRow(
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                modifier = Modifier.padding(horizontal = 16.dp)
                            ) {
                                items(rail.cards) { card ->
                                    Box(
                                        modifier = Modifier
                                            .width(140.dp)
                                            .height(200.dp)
                                            .clip(RoundedCornerShape(8.dp))
                                            .background(HomeColors.CardBg)
                                            .clickable { onCardClick(card) },
                                        contentAlignment = Alignment.Center
                                    ) {
                                        card.imageUrl?.takeIf { it.isNotBlank() }?.let { url ->
                                            AsyncImage(
                                                model = url,
                                                contentDescription = card.title,
                                                contentScale = ContentScale.Crop,
                                                modifier = Modifier.fillMaxSize()
                                            )
                                        }
                                        Box(
                                            modifier = Modifier
                                                .fillMaxSize()
                                                .background(
                                                    Brush.verticalGradient(
                                                        listOf(Color.Transparent, Color(0xCC000000))
                                                    )
                                                ),
                                            contentAlignment = Alignment.BottomStart
                                        ) {
                                            Column(modifier = Modifier.padding(8.dp)) {
                                                Text(
                                                    card.title,
                                                    color = HomeColors.White,
                                                    fontSize = 12.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    maxLines = 2,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                if (card.subtitle.isNotBlank()) {
                                                    Text(
                                                        card.subtitle,
                                                        color = HomeColors.White.copy(alpha = 0.7f),
                                                        fontSize = 10.sp,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}