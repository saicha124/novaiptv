package com.novatv.player.discovery

import com.novatv.player.model.VodItem

/**
 * Un média TMDB (film ou série), tel que renvoyé par l'API, après
 * normalisation des champs utiles à l'interface et au rapprochement IPTV.
 */
data class DiscoveryMedia(
    val id: Int,
    val kind: String,            // VodItem.KIND_MOVIE / KIND_SERIES
    val title: String,
    val originalTitle: String,
    val overview: String,
    val posterUrl: String,
    val backdropUrl: String,
    val rating: Double,
    val releaseDate: String,     // YYYY-MM-DD (ou vide)
    val genreIds: List<Int>,
    val popularity: Double,
    val category: String         // libellé de la rubrique
) {
    val year: String get() = releaseDate.take(4)

    /** Titre le plus pertinent pour le rapprochement avec le catalogue IPTV. */
    val matchTitle: String get() = if (title.isNotBlank()) title else originalTitle
}

/**
 * Résultat affiché dans un rail : un média TMDB associé (ou non) à un
 * contenu du catalogue IPTV. On n'invente jamais d'URL de lecture : le
 * contenu IPTV correspondant est recherché dans le pool existant.
 */
data class DiscoveryEntry(
    val media: DiscoveryMedia,
    val vod: VodItem?            // null si aucune correspondance IPTV
) {
    val hasPlayable: Boolean get() = vod != null
}

/**
 * Configuration des sources de données. Permet de changer de source sans
 * toucher au reste du module.
 */
enum class DiscoverySource(val label: String) {
    TMDB("TMDB"),
    TRAKT("Trakt"),
    TVMAZE("TVmaze")
}

/**
 * Catégories demandées, dans l'ordre d'affichage.
 */
object DiscoveryCategories {
    val MOVIE = listOf(
        "Top 10 Films de la semaine",
        "Films tendances aujourd'hui",
        "Films populaires",
        "Meilleurs films",
        "Nouveautés cinéma"
    )
    val SERIES = listOf(
        "Top 10 Séries de la semaine",
        "Séries tendances aujourd'hui",
        "Séries populaires",
        "Meilleures séries",
        "Séries actuellement diffusées"
    )
}
