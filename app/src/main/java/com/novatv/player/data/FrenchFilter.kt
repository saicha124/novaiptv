package com.novatv.player.data

import com.novatv.player.model.VodItem

/**
 * Règle « film français » partagée par l'accueil et l'écran de diagnostic.
 * Un titre est français s'il porte une marque française (VF, FR…), si le
 * portail donne la langue française, ou si son titre est en lettres latines
 * sans code d'origine étranger.
 */
object FrenchFilter {

    /** Marqueur de langue française en mot entier : VF, VOSTFR, FRENCH, FRANÇAIS, FR. */
    val FRENCH_MARK = Regex("(?i)(?<!\\p{L})(vf|vff|vostfr|french|fran[cç]ais|fr)(?!\\p{L})")

    /** Code d'origine du portail entre crochets, barres ou parenthèses : [TN], |FR|, (DZ). */
    val ORIGIN_TAG = Regex("(?i)[\\[(|]([a-z]{2})[\\])|]")

    /** Écritures non latines : un titre sans marque française vient d'ailleurs. */
    val NON_LATIN = Regex(
        "[\\u0590-\\u05FF\\u0600-\\u06FF\\u0750-\\u077F\\u0400-\\u04FF" +
            "\\u0900-\\u097F\\u0E00-\\u0E7F\\u3040-\\u30FF\\u4E00-\\u9FFF\\uAC00-\\uD7AF]"
    )

    /** Code d'origine qui n'est pas la France (Tunisie, Algérie, Maroc, Égypte…). */
    val FOREIGN_CODES = setOf(
        "tn", "dz", "ma", "eg", "sy", "lb", "jo", "iq", "sa", "ae", "kw", "qa", "bh",
        "om", "ye", "ps", "tr", "en", "us", "uk", "gb", "es", "it", "de", "pt", "nl",
        "be", "ch", "ru", "pl", "ro", "gr", "in", "pk", "bd", "ir", "af", "cn", "hk",
        "tw", "jp", "kr", "th", "vn", "id", "my", "ph", "mx", "br", "cl", "co", "pe",
        "ve", "au", "ca", "se", "no", "dk", "fi", "cz", "hu", "bg", "hr", "rs", "si",
        "sk", "ua", "lt", "lv", "ee", "is", "ie", "za", "ng", "ke", "sn", "ci", "cm",
        "ht", "al", "mk", "ba", "me", "by", "kz", "uz", "az", "ge", "am", "ar"
    )

    /** Langues françaises déjà rencontrées dans le champ langue du portail. */
    val FRENCH_LANGS = setOf("fr", "vf", "vff", "vostfr", "french", "français", "francais")

    /** Code d'origine affiché par le portail (« [TN] », « |FR| »), en minuscules. */
    fun originCode(item: VodItem): String =
        (ORIGIN_TAG.find(item.name.orEmpty())
            ?: ORIGIN_TAG.find(item.category.orEmpty()))
            ?.groupValues
            ?.getOrNull(1)
            ?.lowercase()
            .orEmpty()

    /** Vrai si le film est en français. */
    fun isFrench(item: VodItem): Boolean {
        val name = item.name.orEmpty()
        val category = item.category.orEmpty()
        val lang = item.language.orEmpty().trim().lowercase()
        if (FRENCH_MARK.containsMatchIn(name)) return true
        if (FRENCH_MARK.containsMatchIn(category)) return true
        if (lang in FRENCH_LANGS) return true
        if (lang.isNotBlank() && !lang.startsWith("fr") && !lang.contains("fran")) return false
        // Code d'origine étranger ([TN], |DZ|…) : le titre est exclu, même s'il
        // est écrit en lettres latines (le code dit l'origine du film).
        val origin = originCode(item)
        if (origin.isNotBlank() && origin != "fr" && origin in FOREIGN_CODES) return false
        // Titre en lettres latines : français (le code de pays dit l'origine,
        // pas la langue).
        if (!NON_LATIN.containsMatchIn(name)) return true
        // Titre en écriture non latine : pas français.
        return false
    }
}
