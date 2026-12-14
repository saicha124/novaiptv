package com.novatv.player.ui.home

import com.novatv.player.model.VodItem
import com.novatv.player.util.ImageUrls
import org.junit.Test
import java.util.Locale
import kotlin.math.min

/**
 * Mesure le temps de construction des rangées de l'accueil sur un catalogue
 * synthétique de la taille d'un gros abonnement. Aucun appareil Android n'est
 * nécessaire : ce test mesure le travail du processeur, pas la lecture disque.
 */
class HomeRailLoadTest {

    private val filmCount = 20_000
    private val seriesCount = 5_000
    private val genres = listOf("Action", "Comédie", "Thriller", "Animation", "Science", "Drame", "Horreur", "Romance")
    private val plots = HashMap<String, String>()

    private fun catalog(): Pair<List<VodItem>, List<VodItem>> {
        for (i in 0 until 400) plots["m$i"] = "Résumé du film numéro $i, une histoire complète."
        val movies = (0 until filmCount).map { i ->
            VodItem(
                id = "m$i",
                name = "|FR| ${genres[i % genres.size]} Film $i 4K (${2000 + i % 25})",
                poster = "images/poster$i.jpg",
                category = "Films | ${genres[i % genres.size]}",
                kind = VodItem.KIND_MOVIE,
                rating = "${(i % 90) / 10}.${i % 10}",
                year = "${2000 + i % 25}"
            )
        }
        val series = (0 until seriesCount).map { i ->
            VodItem(
                id = "s$i",
                name = "VF Série $i HD",
                poster = "http://cdn.example.com/s$i.jpg",
                category = "Séries",
                kind = VodItem.KIND_SERIES,
                rating = "${(i % 90) / 10}.${i % 10}",
                year = "${2000 + i % 25}"
            )
        }
        return movies to series
    }

    private fun bestOf(runs: Int, block: () -> Unit): Long =
        (1..runs).minOf {
            val start = System.nanoTime()
            block()
            (System.nanoTime() - start) / 1_000_000
        }

    /** Ancien chemin : une normalisation par titre et par rangée, cartes une par une. */
    private fun oldBuild(movies: List<VodItem>, series: List<VodItem>, seed: Long): Int {
        fun normalize(name: String): String {
            var s = name.lowercase(Locale.ROOT)
            s = s.replace(Regex("\\[fr\\]|\\(19\\d{2}\\)|\\(20\\d{2}\\)"), " ")
            s = s.replace(Regex("4k|uhd|fhd|1080p|720p|hd|sd|hevc|h265|hdr|atmos|bluray|truefrench|multi|vf|vostfr"), " ")
            s = s.replace(Regex("[^a-z0-9 ]"), " ")
            return s.replace(Regex("\\s+"), " ").trim()
        }

        fun dedup(items: List<VodItem>): List<VodItem> {
            val groups = LinkedHashMap<String, MutableList<VodItem>>()
            for (v in items) groups.getOrPut(normalize(v.name)) { mutableListOf() }.add(v)
            val out = ArrayList<VodItem>()
            for ((_, group) in groups) {
                out.add(group.maxByOrNull { if (it.name.contains("720") || it.name.contains("hd")) 5 else 2 } ?: group[0])
            }
            return out
        }

        fun card(item: VodItem) = RailCard(
            item.name,
            subtitle = plots[item.id].orEmpty().ifBlank { item.year ?: item.category ?: "Description non disponible" },
            imageUrl = ImageUrls.absolute(item.poster.orEmpty(), "http://portal.example.com").takeIf { it.isNotBlank() },
            vodItem = item
        )

        val films = dedup(movies)
        val seriesFr = dedup(series)
        var rails = 0
        var cards = 0
        val newest = films.take(30)
        cards += newest.take(20).map { card(it) }.size
        rails++
        val top = films.sortedByDescending { it.rating?.toDoubleOrNull() ?: 0.0 }.take(20)
        cards += top.map { card(it) }.size
        rails++
        cards += seriesFr.sortedByDescending { it.rating?.toDoubleOrNull() ?: 0.0 }.take(20).map { card(it) }.size
        rails++
        cards += films.shuffled(java.util.Random(seed)).take(20).map { card(it) }.size
        rails++
        for (g in genres) {
            val picks = films.filter { (it.category ?: "").contains(g, ignoreCase = true) || it.name.contains(g, ignoreCase = true) }
            val deduped = dedup(picks).take(20)
            if (deduped.size >= 2) {
                cards += deduped.shuffled(java.util.Random(seed xor g.lowercase().hashCode().toLong())).take(20).map { card(it) }.size
                rails++
            }
        }
        return cards
    }

    /** Nouveau chemin : index unique, puis rangées sur l'index. */
    private fun newBuild(movies: List<VodItem>, series: List<VodItem>, seed: Long): Int {
        val input = HomeInputs(
            films = movies,
            series = series,
            plots = plots,
            imageBase = "http://portal.example.com"
        )
        val prepared = HomeRailBuilder.prepare(input)
        val core = HomeRailBuilder.core(prepared, seed)
        val genreRails = HomeRailBuilder.genres(prepared, seed)
        return core.rails.size + genreRails.size
    }

    /**
     * Mesure l'etape qui domine l'ouverture : lire et analyser le fichier JSON
     * du catalogue. C'est le travail evite quand la liste est deja en memoire.
     */
    @Test
    fun measureCatalogFileParse() {
        val (movies, _) = catalog()
        val gson = com.google.gson.Gson()
        val json = gson.toJson(movies)
        val type = com.google.gson.reflect.TypeToken.getParameterized(
            List::class.java,
            com.novatv.player.model.VodItem::class.java
        ).type
        val file = java.io.File.createTempFile("catalogue", ".json")
        file.writeText(json)
        gson.fromJson<List<com.novatv.player.model.VodItem>>(json, type)
        val parseMs = bestOf(3) {
            gson.fromJson<List<com.novatv.player.model.VodItem>>(json, type)
        }
        val diskMs = bestOf(3) {
            gson.fromJson<List<com.novatv.player.model.VodItem>>(file.readText(), type)
        }
        file.delete()
        println("fichier catalogue: ${json.length / 1024} Ko pour $filmCount films")
        println("analyse JSON seule (remplacee par la memoire): $parseMs ms")
        println("lecture disque + analyse (remplacee par la memoire): $diskMs ms")
        assert(parseMs >= 0)
    }

    @Test
    fun measureRailBuild() {
        val (movies, series) = catalog()
        val seed = 12_345L
        // Chauffage : la JVM compile le chemin mesuré avant les relevés.
        oldBuild(movies, series, seed)
        newBuild(movies, series, seed)

        val oldMs = bestOf(3) { oldBuild(movies, series, seed) }
        val newMs = bestOf(3) { newBuild(movies, series, seed) }
        val preparedMs = bestOf(3) {
            HomeRailBuilder.prepare(HomeInputs(films = movies, series = series, plots = plots))
        }
        val genresMs = bestOf(3) {
            val p = HomeRailBuilder.prepare(HomeInputs(films = movies, series = series, plots = plots))
            HomeRailBuilder.core(p, seed)
            HomeRailBuilder.genres(p, seed)
        }

        val gain = if (oldMs > 0) (oldMs - newMs) * 100 / oldMs else 0
        println("catalogue: $filmCount films, $seriesCount séries")
        println("ancien chemin: $oldMs ms")
        println("nouveau chemin: $newMs ms (dont genres)")
        println("index seul: $preparedMs ms · cartes et genres: $genresMs ms")
        println("gain: $gain %")

        val prepared = HomeRailBuilder.prepare(
            HomeInputs(films = movies, series = series, plots = plots, imageBase = "http://p.example.com")
        )
        val rails = HomeRailBuilder.core(prepared, seed).rails + HomeRailBuilder.genres(prepared, seed)
        assert(rails.isNotEmpty()) { "aucune rangée" }
        assert(HomeRailBuilder.genres(prepared, seed).size == genres.size) { "genres manquants" }
        assert(genresMs >= 0)
        assert(rails.isNotEmpty())
        assert(oldBuild(movies, series, seed) > 0)
    }
}
