package com.novatv.player.ui.home

import androidx.compose.foundation.background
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

data class RailCard(val title: String, val subtitle: String = "")

data class HomeRail(val title: String, val cards: List<RailCard>)

@Composable
fun HomeScreen(
    state: HomeUiState,
    onTvClick: () -> Unit = {},
    onBack: () -> Unit = {}
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(HomeColors.Bg)
    ) {
        // Featured banner
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(260.dp)
                .background(
                    Brush.verticalGradient(listOf(Color(0xFF1A2333), Color(0xFF0A0A0F)))
                )
                .padding(24.dp)
        ) {
            if (state.loading) {
                CircularProgressIndicator(
                    modifier = Modifier.align(Alignment.Center),
                    color = HomeColors.Accent
                )
            } else {
                Column(modifier = Modifier.align(Alignment.BottomStart)) {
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
                        text = state.featured?.plot ?: "Description du film du jour.",
                        color = HomeColors.White.copy(alpha = 0.65f),
                        fontSize = 13.sp,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
        // Rails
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
                                        .background(HomeColors.CardBg),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        card.title,
                                        color = HomeColors.White,
                                        fontSize = 12.sp,
                                        maxLines = 3,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(8.dp)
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