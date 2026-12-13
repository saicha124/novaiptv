package com.novatv.player.data

import com.novatv.player.model.VodCategory
import com.novatv.player.model.VodItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Mesure des rangées Comédie et Drame, avec les mêmes règles que l'accueil :
 * cache local d'abord, puis jusqu'à 8 catégories du portail qui portent le
 * genre. Le rapport dit aussi pourquoi des films sont écartés : non français,
 * doublons de titre, ou sans le genre.
 * Sert à l'écran « Diagnostic des rails de genre ».
 */
object GenreProbe {

    /** Films gardés au plus par rangée. */
    const val KEEP = 20

    /** Catégories du portail lues au plus, comme à l'accueil. */
    const val CATEGORY_LIMIT = 30

    /** Catégories du même genre lues au plus pour remplir une rangée. */
    const val CATEGORY_TRIES = 8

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

    /** Ce que la rangée d'un genre garde, du cache et du portail jusqu'à l'écran. */
    data class Genre(
        val name: String,
        /** Catégories du portail qui portent le genre et sont lues. */
        val categories: Int,
        /** Films du cache qui portent le genre. */
        val cacheGenre: Int,
        /** Films lus dans ces catégories du portail. */
        val portalRead: Int,
        /** Films candidats, cache et portail réunis. */
        val read: Int,
        /** Titres français uniques. */
        val french: Int,
        /** Films gardés par la rangée. */
        val kept: Int,
        /** Vrai quand aucun film n'est français : la rangée garde tout le catalogue. */
        val fallback: Boolean,
        /** Films écartés parce qu'ils ne sont pas français. */
        val nonFrench: Int,
        /** Films écartés parce que leur titre est déjà pris. */
        val duplicates: Int,
        /** Films du cache qui ne portent pas le genre. */
        val noGenre: Int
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

    /** Clé de titre, comme la rangée qui retire les doublons. */
    private fun titleKey(item: VodItem): String = item.name.orEmpty().trim().lowercase()

    /**
     * Lit le cache local, puis les catégories du portail, genres d'abord, et
     * mesure chaque genre. [onStep] reçoit l'avancement.
     */
    suspend fun report(repo: Repo, onStep: (String) -> Unit = {}): Report {
        val categories = try {
            repo.vodCategories(VodItem.KIND_MOVIE)
        } catch (error: Throwable) {
            if (error is java.util.concurrent.CancellationException) throw error
            return Report(emptyList(), emptyList(), 0, error.message ?: "lecture impossible")
        }.filter { it.id != "*" && it.name.isNotBlank() }

        // Le cache local est la première source de la rangée : il est lu avant
        // les catégories du portail, sans attendre le réseau.
        onStep("Lecture du cache local…")
        val cache = try {
            withContext(Dispatchers.IO) { repo.cachedVod(VodItem.KIND_MOVIE) }
        } catch (error: Throwable) {
            if (error is java.util.concurrent.CancellationException) throw error
            emptyList()
        }.filter { it.kind == VodItem.KIND_MOVIE }
            .distinctBy { titleKey(it) }

        // Les catégories qui portent un genre passent en premier, comme à
        // l'accueil : elles sont donc sûres d'être lues.
        val genreFirst = categories.filter { cat -> GENRES.any { (_, words) -> matches(words, cat.name) } }
        val ordered = genreFirst + categories.filter { it !in genreFirst }
        val limit = minOf(ordered.size, CATEGORY_LIMIT)

        val lines = ArrayList<Line>()
        val loaded = ArrayList<Pair<VodCategory, List<VodItem>>>()
        var count = 0
        for (category in ordered) {
            if (count >= limit) break
            onStep("Lecture ${count + 1}/$limit : ${category.name}")
            val items = try {
                repo.moviesOfCategory(category)
            } catch (error: Throwable) {
                if (error is java.util.concurrent.CancellationException) throw error
                emptyList()
            }.filter { it.kind == VodItem.KIND_MOVIE }
                .distinctBy { titleKey(it) }
            count++
            loaded.add(category to items)
            val french = items.filter { FrenchFilter.isFrench(it) }
            val matched = GENRES.filter { (_, words) -> matches(words, category.name) }
                .map { it.first }
            lines.add(Line(category.name, items.size, french.size, matched))
        }

        val genres = GENRES.map { (name, words) ->
            // Cache : films qui portent le genre dans leur nom ou leur catégorie.
            val local = cache.filter { matches(words, "${it.name.orEmpty()} ${it.category.orEmpty()}") }
            // Portail : les 8 premières catégories du même genre, dans l'ordre
            // de lecture. La catégorie prouve le genre, donc ses films prennent
            // son nom de catégorie.
            val portalCats = loaded
                .filter { (category, _) -> matches(words, category.name) }
                .take(CATEGORY_TRIES)
            val portalItems = portalCats.flatMap { (category, items) ->
                items.map { it.copy(category = category.name) }
            }
            val candidates = local + portalItems
            val distinct = candidates.distinctBy { titleKey(it) }
            val duplicates = candidates.size - distinct.size
            val frenchItems = distinct.filter { FrenchFilter.isFrench(it) }
            val fallback = frenchItems.isEmpty() && distinct.isNotEmpty()
            Genre(
                name = name,
                categories = portalCats.size,
                cacheGenre = local.size,
                portalRead = portalItems.size,
                read = candidates.size,
                french = frenchItems.size,
                kept = minOf(KEEP, if (fallback) distinct.size else frenchItems.size),
                fallback = fallback,
                nonFrench = distinct.size - frenchItems.size,
                duplicates = duplicates,
                noGenre = cache.size - local.size
            )
        }
        onStep("")
        return Report(lines, genres, categories.size)
    }
}
