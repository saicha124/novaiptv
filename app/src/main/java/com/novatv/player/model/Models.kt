package com.novatv.player.model

import java.io.Serializable

data class Channel(
    val id: String,
    val name: String,
    val url: String,
    val logo: String = "",
    val group: String = "Non classé",
    val tvgId: String = "",
    val number: Int = 0,
    val catchupSource: String = "",
    val catchupDays: Int = 0,
    val xtreamId: String = "",
    val xtreamExt: String = "m3u8",
    val cmd: String = ""
) : Serializable

data class Program(
    val start: Long,
    val stop: Long,
    val title: String,
    val desc: String = "",
    val category: String = ""
) : Serializable

data class GroupItem(
    val key: String,
    val title: String,
    val kind: Kind,
    val count: Int = 0
) {
    enum class Kind { FAVORITES, RECENTS, ALL, GROUP }
}

data class VodCategory(
    val id: String,
    val name: String,
    val count: Int = 0
)

data class VodItem(
    val id: String,
    val name: String,
    val poster: String? = null,
    val category: String? = null,
    val kind: String? = null,
    val rating: String? = null,
    val year: String? = null,
    val language: String? = null,
    val ext: String? = null,
    val url: String? = null,
    val cmd: String? = null,
    /** IPTV qui a fourni ce titre : favoris et « Reprendre » restent par source. */
    val sourceId: String? = null
) : Serializable {
    companion object {
        const val KIND_MOVIE = "movie"
        const val KIND_SERIES = "series"
    }
}

data class VodEpisode(
    val id: String,
    val title: String,
    val season: Int,
    val number: Int,
    val url: String,
    val plot: String = "",
    val duration: String = "",
    val image: String = "",
    /** Commande du portail à résoudre au moment de la lecture (Stalker). */
    val cmd: String = ""
) : Serializable

data class VodSeason(
    val number: Int,
    val episodes: List<VodEpisode>
) : Serializable

data class VodDetails(
    val plot: String = "",
    /** Origine du résumé (portail, IMDb, Wikipédia), vide si aucune. */
    val plotSource: String = "",
    val cast: String = "",
    val director: String = "",
    val genre: String = "",
    val released: String = "",
    val duration: String = "",
    val backdrop: String = "",
    val trailer: String = "",
    val rating: String = "",
    val seasons: List<VodSeason> = emptyList(),
    val url: String = ""
) : Serializable

data class Recording(
    val path: String,
    val name: String,
    val start: Long,
    val size: Long
) : Serializable