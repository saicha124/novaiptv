package com.novatv.player.discovery

import com.google.gson.JsonParser
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

class TraktClient(
    private val clientId: String,
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(45, TimeUnit.SECONDS)
        .build()
) {
    companion object {
        const val BASE = "https://api.trakt.tv"

        fun parse(body: String, kind: String, category: String): List<DiscoveryMedia> {
            val arr = runCatching { JsonParser.parseString(body).asJsonArray }.getOrNull() ?: return emptyList()
            val out = ArrayList<DiscoveryMedia>()
            for (el in arr) {
                val o = el.asJsonObject
                val obj = o.get("movie") ?: o.get("show") ?: continue
                val jo = obj.asJsonObject
                val title = jo.get("title")?.asString?.trim().orEmpty()
                if (title.isBlank()) continue
                val year = jo.get("year")?.let { if (it.isJsonNull) null else it.asInt }?.toString().orEmpty()
                val ids = jo.getAsJsonObject("ids")
                val rating = o.get("rating")?.asDouble ?: 0.0
                out.add(
                    DiscoveryMedia(
                        id = ids?.get("tmdb")?.asInt ?: ids?.get("trakt")?.asInt ?: 0,
                        kind = kind,
                        title = title,
                        originalTitle = title,
                        overview = "",
                        posterUrl = "",
                        backdropUrl = "",
                        rating = rating,
                        releaseDate = year,
                        genreIds = emptyList(),
                        popularity = 0.0,
                        category = category
                    )
                )
            }
            return out
        }
    }

    fun hasKey(): Boolean = clientId.isNotBlank()

    fun fetchMovies(): Map<String, List<DiscoveryMedia>> {
        if (!hasKey()) return emptyMap()
        val trending = fetch("/movies/trending?limit=10", VodItemKind.MOVIE, "Top 10 Films de la semaine")
        val popular = fetch("/movies/popular?limit=20", VodItemKind.MOVIE, "Films populaires")
        return linkedMapOf(
            "Top 10 Films de la semaine" to trending,
            "Films tendances aujourd'hui" to trending,
            "Films populaires" to popular,
            "Meilleurs films" to popular,
            "Nouveautés cinéma" to popular
        )
    }

    fun fetchSeries(): Map<String, List<DiscoveryMedia>> {
        if (!hasKey()) return emptyMap()
        val trending = fetch("/shows/trending?limit=10", VodItemKind.SERIES, "Top 10 Séries de la semaine")
        val popular = fetch("/shows/popular?limit=20", VodItemKind.SERIES, "Séries populaires")
        return linkedMapOf(
            "Top 10 Séries de la semaine" to trending,
            "Séries tendances aujourd'hui" to trending,
            "Séries populaires" to popular,
            "Meilleures séries" to popular,
            "Séries actuellement diffusées" to popular
        )
    }

    private object VodItemKind {
        const val MOVIE = com.novatv.player.model.VodItem.KIND_MOVIE
        const val SERIES = com.novatv.player.model.VodItem.KIND_SERIES
    }

    private fun fetch(path: String, kind: String, category: String): List<DiscoveryMedia> {
        val url = "$BASE$path"
        return runCatching {
            val request = Request.Builder()
                .url(url)
                .header("Content-Type", "application/json")
                .header("trakt-api-version", "2")
                .header("trakt-api-key", clientId)
                .build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use emptyList()
                val body = response.body?.string().orEmpty()
                if (body.isBlank()) return@use emptyList()
                parse(body, kind, category)
            }
        }.getOrDefault(emptyList())
    }
}
