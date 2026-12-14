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


