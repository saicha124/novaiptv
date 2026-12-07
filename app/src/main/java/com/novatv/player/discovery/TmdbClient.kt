package com.novatv.player.discovery

import com.google.gson.JsonParser
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

class TmdbClient(
    private val apiKey: String,
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(45, TimeUnit.SECONDS)
        .build()
) {
    companion object {
        const val BASE = "https://api.themoviedb.org/3"
        const val IMG_POSTER = "https://image.tmdb.org/t/p/w500"
        const val IMG_BACKDROP = "https://image.tmdb.org/t/p/w1280"

        val MOVIE_ENDPOINTS = listOf(
            "/trending/movie/week" to "Top 10 Films de la semaine",
            "/trending/movie/day" to "Films tendances aujourd'hui",
            "/movie/popular" to "Films populaires",
            "/movie/top_rated" to "Meilleurs films",
            "/movie/now_playing" to "Nouveautés cinéma"
        )

        val TV_ENDPOINTS = listOf(
            "/trending/tv/week" to "Top 10 Séries de la semaine",
            "/trending/tv/day" to "Séries tendances aujourd'hui",
            "/tv/popular" to "Séries populaires",
            "/tv/top_rated" to "Meilleures séries",
            "/tv/on_the_air" to "Séries actuellement diffusées"
        )

        fun parse(body: String, kind: String, category: String): List<DiscoveryMedia> {
            val root = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull() ?: return emptyList()
            val results = root.getAsJsonArray("results") ?: return emptyList()
            val out = ArrayList<DiscoveryMedia>(results.size())
            for (el in results) {
                val o = el.asJsonObject
                val id = o.get("id")?.asInt ?: continue
                val title = (o.get("title") ?: o.get("name"))?.asString?.trim().orEmpty()
                if (title.isBlank()) continue
                val original = (o.get("original_title") ?: o.get("original_name"))?.asString?.trim().orEmpty()
                val overview = o.get("overview")?.asString?.trim().orEmpty()
                val posterPath = o.get("poster_path")?.let { if (it.isJsonNull) null else it.asString }?.trim().orEmpty()
                val backdropPath = o.get("backdrop_path")?.let { if (it.isJsonNull) null else it.asString }?.trim().orEmpty()
                val rating = o.get("vote_average")?.asDouble ?: 0.0
                val date = (o.get("release_date") ?: o.get("first_air_date"))?.let { if (it.isJsonNull) null else it.asString }?.trim().orEmpty()
                val popularity = o.get("popularity")?.asDouble ?: 0.0
                val genreIds = (o.getAsJsonArray("genre_ids") ?: com.google.gson.JsonArray()).mapNotNull { it.asInt }
                out.add(
                    DiscoveryMedia(
                        id = id,
                        kind = kind,
                        title = title,
                        originalTitle = original,
                        overview = overview,
                        posterUrl = if (posterPath.isNotBlank()) "$IMG_POSTER$posterPath" else "",
                        backdropUrl = if (backdropPath.isNotBlank()) "$IMG_BACKDROP$backdropPath" else "",
                        rating = rating,
                        releaseDate = date,
                        genreIds = genreIds,
                        popularity = popularity,
                        category = category
                    )
                )
            }
            return out
        }
    }

    fun hasKey(): Boolean = apiKey.isNotBlank()

    fun fetch(endpoint: String, category: String, kind: String, page: Int = 1): List<DiscoveryMedia> {
        if (!hasKey()) return emptyList()
        val url = "$BASE$endpoint?api_key=$apiKey&language=fr-FR&page=$page"
        return runCatching {
            val request = Request.Builder().url(url).header("Accept", "application/json").build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use emptyList()
                val body = response.body?.string().orEmpty()
                if (body.isBlank()) return@use emptyList()
                parse(body, kind, category)
            }
        }.getOrDefault(emptyList())
    }

    fun fetchAll(endpoints: List<Pair<String, String>>, kind: String): Map<String, List<DiscoveryMedia>> {
        val out = LinkedHashMap<String, List<DiscoveryMedia>>()
        for ((endpoint, category) in endpoints) {
            out[category] = fetch(endpoint, category, kind, 1)
            try { Thread.sleep(80L) } catch (_: InterruptedException) {}
        }
        return out
    }
}
