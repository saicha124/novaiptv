package com.novatv.player.data

import com.novatv.player.model.VodItem

/**
 * Mesure des rangées Comédie et Drame, catégorie du portail par catégorie :
 * combien de films sont lus, combien sont français, combien restent gardés.
 * Sert à l'écran « Diagnostic des rails de genre ».
 */
object GenreProbe {

    /** Films gardés au plus par rangée. */
    const val KEEP = 20

    /** Catégories du portail lues au plus, comme à l'accueil. */
    const val CATEGORY_LIMIT = 30

    /** Mots-clés du genre Comédie. */
    val COMEDY_WORDS = listOf(
        "comédie", "comedie", "comed", "comedy", "humour", "humor",
        "كوميديا", "كوميدي", "كوميد", "ضحك"
    )

    /** Mots-clés du genre Drame. */
    val DRAMA_WORDS = listOf(
        "drame", "drama", "dram", "dramatique", "دراما", "درامي"
    )

    /** Genres mesurés, dans l'ordre d'affichage. */
    val GENRES = listOf("Comédie" to COMEDY_WORDS, "Drame" to DRAMA_WORDS)

    /** Une catégorie du portail et ce qu'elle donne aux genres mesurés. */
    data class Line(
        val name: String,
        val total: Int,
        val french: Int,
        val matched: List<String>
    )

    /** Ce que la rangée d'un genre garde, du portail jusqu'à l'écran. */
    data class Genre(
        val name: String,
        val categories: Int,
        val read: Int,
        val french: Int,
        val unique: Int,
        val kept: Int,
        val fallback: Boolean
    ) {
        /** Vrai si la rangée reste sous les 20 films. */
        val short: Boolean get() = kept < KEEP
    }

    /** Résultat complet d'une mesure. */
    data class Report(
        val lines: List<Line>,
        val genres: List<Genre>,
        val categoryCount: Int,
        val error: String = ""
    )

    /** Signes ajoutés aux lettres accentuées, retirés pour comparer les noms. */
    private val DIACRITICS = Regex("\\p{M}+")

    /** Texte sans accents ni majuscules : « Comedie » vaut « Comédie ». */
    fun foldAccents(text: String): String =
        java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFD)
            .replace(DIACRITICS, "")
            .lowercase()

    /** Vrai si le texte porte un des mots-clés du genre. */
    fun matches(words: List<String>, text: String): Boolean {
        val lower = foldAccents(text)
        return words.any { lower.contains(foldAccents(it)) }
    }

    /**
     * Lit les catégories du portail, genres d'abord, et compte pour chaque
     * catégorie les films lus et les films français. [onStep] reçoit l'avancement.
     */
    suspend fun report(repo: Repo, onStep: (String) -> Unit = {}): Report {
        val categories = try {
            repo.vodCategories(VodItem.KIND_MOVIE)
        } catch (error: Throwable) {
            if (error is java.util.concurrent.CancellationException) throw error
            return Report(emptyList(), emptyList(), 0, error.message ?: "lecture impossible")
        }.filter { it.id != "*" && it.name.isNotBlank() }

        // Les catégories qui portent un genre passent en premier, comme à
        // l'accueil : elles sont donc sûres d'être lues.
        val genreFirst = categories.filter { cat -> GENRES.any { (_, words) -> matches(words, cat.name) } }
        val ordered = genreFirst + categories.filter { it !in genreFirst }
        val limit = minOf(ordered.size, CATEGORY_LIMIT)

        val lines = ArrayList<Line>()
        val uniqueNames = GENRES.associateTo(LinkedHashMap()) { it.first to LinkedHashSet<String>() }
        val uniqueAll = GENRES.associateTo(LinkedHashMap()) { it.first to LinkedHashSet<String>() }
        val matchedCats = GENRES.associateTo(LinkedHashMap()) { it.first to 0 }
        val readSums = GENRES.associateTo(LinkedHashMap()) { it.first to 0 }
        val frenchSums = GENRES.associateTo(LinkedHashMap()) { it.first to 0 }

        var loaded = 0
        for (category in ordered) {
            if (loaded >= limit) break
            onStep("Lecture ${loaded + 1}/$limit : ${category.name}")
            val items = try {
                repo.moviesOfCategory(category)
            } catch (error: Throwable) {
                if (error is java.util.concurrent.CancellationException) throw error
                emptyList()
            }.filter { it.kind == VodItem.KIND_MOVIE }
                .distinctBy { it.name.orEmpty().trim().lowercase() }
            loaded++

            val french = items.filter { FrenchFilter.isFrench(it) }
            val matched = GENRES.filter { (_, words) -> matches(words, category.name) }
                .map { it.first }
            lines.add(Line(category.name, items.size, french.size, matched))

            for (name in matched) {
                matchedCats[name] = (matchedCats[name] ?: 0) + 1
                readSums[name] = (readSums[name] ?: 0) + items.size
                frenchSums[name] = (frenchSums[name] ?: 0) + french.size
                french.forEach { uniqueNames.getValue(name).add(it.name.orEmpty().trim().lowercase()) }
                items.forEach { uniqueAll.getValue(name).add(it.name.orEmpty().trim().lowercase()) }
            }
        }

        val genres = GENRES.map { (name, _) ->
            val unique = uniqueNames.getValue(name).size
            val uniqueTotal = uniqueAll.getValue(name).size
            // Le rail garde les films français ; si aucun n'est français, il
            // garde le catalogue de la catégorie (repli sans filtre).
            val fallback = unique == 0 && uniqueTotal > 0
            Genre(
                name = name,
                categories = matchedCats[name] ?: 0,
                read = readSums[name] ?: 0,
                french = frenchSums[name] ?: 0,
                unique = unique,
                kept = minOf(KEEP, if (fallback) uniqueTotal else unique),
                fallback = fallback
            )
        }
        onStep("")
        return Report(lines, genres, categories.size)
    }
}
