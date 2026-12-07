package com.novatv.player.discovery

import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

class TVmazeClient(
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(45, TimeUnit.SECONDS)
        .build()
) {
    companion object {
        const val BASE = "https://api.tvmaze.com"

        fun parse(body: String): List<DiscoveryMedia> {
            val arr = runCatching { com.google.gson.JsonParser.parseString(body).asJsonArray }.getOrNull() ?: return emptyList()
            val out = ArrayList<DiscoveryMedia>()
            for (el in arr) {
                val o = el.asJsonObject
                val id = o.get("id")?.asInt ?: continue
                val title = o.get("name")?.asString?.trim().orEmpty()
                if (title.isBlank()) continue
                val ratingObj = o.get("rating")?.let { if (it.isJsonNull) null else it.asJsonObject }
                val rating = ratingObj?.get("average")?.let { if (it.isJsonNull) null else it.asDouble } ?: 0.0
                val premiered = o.get("premiered")?.let { if (it.isJsonNull) null else it.asString }?.trim().orEmpty()
                val imageEl = o.get("image")
                val image = if (imageEl == null || imageEl.isJsonNull) null else imageEl.asJsonObject
                val poster = image?.get("medium")?.let { if (it.isJsonNull) null else it.asString }?.trim().orEmpty()
                val backdrop = image?.get("original")?.let { if (it.isJsonNull) null else it.asString }?.trim().orEmpty()
                val summary = o.get("summary")?.let { if (it.isJsonNull) null else it.asString }?.replace(Regex("<[^>]+>"), "")?.trim().orEmpty()
                out.add(
                    DiscoveryMedia(
                        id = id,
                        kind = com.novatv.player.model.VodItem.KIND_SERIES,
                        title = title,
                        originalTitle = title,
                        overview = summary,
                        posterUrl = poster,
                        backdropUrl = backdrop,
                        rating = rating,
                        releaseDate = premiered,
                        genreIds = emptyList(),
                        popularity = rating,
                        category = ""
                    )
                )
            }
            out.sortByDescending { it.rating }
            return out.take(30)
        }
    }

    fun fetchSeries(): Map<String, List<DiscoveryMedia>> {
        val shows = fetchShows()
        val out = LinkedHashMap<String, List<DiscoveryMedia>>()
        val cats = listOf(
            "Top 10 Séries de la semaine",
            "Séries tendances aujourd'hui",
            "Séries populaires",
            "Meilleures séries",
            "Séries actuellement diffusées"
        )
        for (c in cats) out[c] = shows
        return out
    }

    private fun fetchShows(): List<DiscoveryMedia> {
        return runCatching {
            val request = Request.Builder().url("$BASE/shows?page=0").header("Accept", "application/json").build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use emptyList()
                val body = response.body?.string().orEmpty()
                if (body.isBlank()) return@use emptyList()
                parse(body)
            }
        }.getOrDefault(emptyList())
    }
}
