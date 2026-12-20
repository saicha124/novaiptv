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
    /** Note du portail ou de TMDB, déjà mise en forme (« 8,1 »). */
    val rating: String = "",
    /** Année du titre (« 2026 »). */
    val year: String = "",
    /** Étiquette de qualité lue dans le titre (« 4K », « HDR10+ »). */
    val badge: String = "",
    /** Rang dans un classement (« Top du moment ») : 1 = tête de liste, 0 = aucun. */
    val rank: Int = 0,
    val vodItem: VodItem? = null,
    val channel: Channel? = null
)

/**
 * Une rangée de l'accueil. [id] sert à « Personnaliser les lignes » : c'est
 * la même clé que celle enregistrée dans les préférences, donc une ligne
 * cochée apparaît et une ligne décochée disparaît.
 */
data class HomeRail(
    val id: String,
    val title: String,
    val subtitle: String = "",
    val cards: List<RailCard>,
    /** Bouton à droite du titre (« Mélanger 20 films »). */
    val actionLabel: String = ""
)

/** Le film à l'affiche : un film récent, tiré au hasard, avec sa fiche. */
data class HomeFeatured(
    val title: String,
    val plot: String,
    val poster: String? = null,
    val backdrop: String? = null,
    val rating: String = "",
    val year: String = "",
    val badge: String = "À L'AFFICHE",
    val vodItem: VodItem? = null
)

/**
 * État publié à l'écran. [rails] contient toutes les rangées construites ;
 * [hidden] contient les identifiants décochés dans « Personnaliser ».
 */
data class HomeUiState(
    val loading: Boolean = true,
    val extendedReady: Boolean = false,
    val hasSource: Boolean = true,
    val statusMessage: String = "",
    val errorMessage: String = "",
    val featured: HomeFeatured? = null,
    val rails: List<HomeRail> = emptyList(),
    val hidden: Set<String> = emptySet(),
    /** Films et séries du tirage aléatoire affiché à l'écran. */
    val rotatingMovies: List<VodItem> = emptyList(),
    val rotatingSeries: List<VodItem> = emptyList(),
    /** Compteur incrémenté à chaque nouveau tirage : recrée la rangée à l'écran. */
    val movieRotation: Long = 0L,
    val seriesRotation: Long = 0L
) {
    /** Rangées réellement affichées. */
    val visibleRails: List<HomeRail>
        get() = rails.filter { it.id !in hidden && it.cards.isNotEmpty() }
}
