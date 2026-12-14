package com.novatv.player.ui.home

import com.novatv.player.model.Channel
import com.novatv.player.model.VodItem

/**
 * Modèles de l'accueil Compose. Aucun import Android : les rangées peuvent
 * être construites et mesurées hors de l'appareil (voir les tests).
 */
data class RailCard(
    val title: String,
    val subtitle: String = "",
    val imageUrl: String? = null,
    val vodItem: VodItem? = null,
    val channel: Channel? = null
)

data class HomeRail(val title: String, val cards: List<RailCard>)

data class HomeFeatured(
    val title: String,
    val plot: String,
    val poster: String? = null,
    val vodItem: VodItem? = null
)

data class HomeUiState(
    val loading: Boolean = true,
    val extendedReady: Boolean = false,
    val featured: HomeFeatured? = null,
    val rails: List<HomeRail> = emptyList()
)
