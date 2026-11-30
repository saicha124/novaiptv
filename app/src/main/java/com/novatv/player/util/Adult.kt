package com.novatv.player.util

import java.util.Locale

/**
 * Détection des chaînes et films pour adultes, pour les masquer quand l'option
 * « Masquer les contenus adultes » est active. On se base sur les mots utilisés
 * par les fournisseurs dans le nom des chaînes, groupes, films et catégories.
 */
object Adult {

    private val words = listOf(
        "xxx", "porn", "adult", "adulte", "erotic", "erotique", "erotik",
        "hentai", "brazzers", "onlyfans", "playboy", "penthouse", "hustler",
        "dorcel", "sextape", "hardcore", "redlight", "xrated", "x-rated",
        "interdit aux mineurs", "18 ans et plus"
    )

    fun matches(vararg values: String): Boolean = values.any { matches(it) }

    fun matches(value: String): Boolean {
        if (value.isBlank()) return false
        val text = value.lowercase(Locale.ROOT)
        if (words.any { text.contains(it) }) return true
        return text.contains("18+") || text.contains("+18") || text.contains("18 +")
    }
}
