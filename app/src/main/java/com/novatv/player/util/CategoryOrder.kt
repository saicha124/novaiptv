package com.novatv.player.util

import java.text.Normalizer
import java.util.Locale

/**
 * Ordre des catégories demandé : françaises d'abord, puis belges, arabes,
 * anglaises, et enfin toutes les autres. Le classement se fait sur des mots-clés
 * du titre, pour fonctionner quel que soit le libellé du fournisseur.
 */
object CategoryOrder {

    private val FRENCH = listOf("fr", "fra", "france", "francais", "francophone", "vf", "vostfr")
    private val BELGIAN =
        listOf("be", "bel", "belge", "belgique", "belgium", "belgische", "flamand", "wallonie")
    private val ARABIC = listOf(
        "ar", "ara", "arab", "arabe", "arabic", "arabie", "maroc", "marocain",
        "algerie", "algerien", "tunisie", "tunisien", "egypte", "egyptien"
    )
    private val ENGLISH = listOf(
        "en", "eng", "english", "anglais", "uk", "us", "usa", "united", "royaume",
        "etats", "british", "americain", "american"
    )

    private val SEPARATORS = Regex("[^a-z0-9]+")

    /** Précompilé : évite de recompiler cette regex pour chaque catégorie/chaîne. */
    private val MN_MARKS = Regex("\\p{Mn}+")

    /** Catégories écrites en arabe (`أفلام عربية`), sans mot-clé latin. */
    private val ARABIC_SCRIPT = Regex("[\u0600-\u06FF]")

    /** Cache du rang par nom de groupe : les noms se répètent, inutile de recalculer. */
    private val rankCache = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /** 0 = français, 1 = belge, 2 = arabe, 3 = anglais, 4 = autres. */
    fun rank(name: String): Int = rankCache.getOrPut(name) {
        if (ARABIC_SCRIPT.containsMatchIn(name)) return@getOrPut 2
        val tokens = tokens(name)
        if (tokens.isEmpty()) return@getOrPut 4
        when {
            matches(tokens, FRENCH) -> 0
            matches(tokens, BELGIAN) -> 1
            matches(tokens, ARABIC) -> 2
            matches(tokens, ENGLISH) -> 3
            else -> 4
        }
    }

    /** Tri stable : langue d'abord, puis ordre alphabétique à l'intérieur de chaque groupe. */
    fun <T> sort(list: List<T>, name: (T) -> String): List<T> = list.sortedWith(
        compareBy({ rank(name(it)) }, { normalizeName(name(it)) })
    )

    private fun tokens(name: String): List<String> {
        val plain = Normalizer.normalize(name.lowercase(Locale.ROOT), Normalizer.Form.NFD)
            .replace(MN_MARKS, "")
        return SEPARATORS.split(plain).filter { it.isNotBlank() }
    }

    /**
     * Un code à deux lettres (`fr`, `be`, `ar`, `en`) doit être un mot entier ;
     * les mots-clés plus longs acceptent les variantes (`belgique`, `belgische`…).
     */
    private fun matches(tokens: List<String>, keys: List<String>): Boolean = tokens.any { token ->
        keys.any { key -> if (key.length <= 2) token == key else token.startsWith(key) }
    }
}
