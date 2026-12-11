package com.novatv.player.data

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.novatv.player.model.Channel
import com.novatv.player.model.VodDetails
import com.novatv.player.model.VodEpisode
import com.novatv.player.model.VodItem
import com.novatv.player.model.VodSeason
import com.novatv.player.util.ImageUrls
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder

object Xtream {

    fun channels(client: OkHttpClient, host: String, user: String, password: String): List<Channel> {
        val base = base(host)
        val api = api(host, user, password)

        val categories = HashMap<String, String>()
        runCatching {
            val array = JsonParser.parseString(get(client, "$api&action=get_live_categories")).asJsonArray
            array.forEach { element ->
                val obj = element.asJsonObject
                categories[obj.str("category_id")] = obj.str("category_name")
            }
        }

        val array = JsonParser.parseString(get(client, "$api&action=get_live_streams")).asJsonArray
        if (array.size() == 0) error("Aucune chaîne sur ce compte Xtream")

        val output = ArrayList<Channel>(array.size())
        var number = 1
        array.forEach { element ->
            val obj = element.asJsonObject
            val streamId = obj.str("stream_id")
            if (streamId.isEmpty()) return@forEach
            val name = obj.str("name").ifBlank { "Chaîne $streamId" }
            val group = categories[obj.str("category_id")] ?: "Non classé"
            val url = "$base/live/${enc(user)}/${enc(password)}/$streamId.m3u8"
            val archiveDays = obj.num("tv_archive_duration").toInt()
            val archive = obj.flag("tv_archive") || archiveDays > 0
            output.add(
                Channel(
                    id = M3u.idFor(url),
                    name = name,
                    url = url,
                    logo = image(host, obj.str("stream_icon")),
                    group = group,
                    tvgId = obj.str("epg_channel_id"),
                    number = number++,
                    catchupDays = if (archive) archiveDays.coerceAtLeast(1) else 0,
                    xtreamId = streamId,
                    xtreamExt = "m3u8"
                )
            )
        }
        return output
    }

    fun epgUrl(host: String, user: String, password: String): String {
        val base = base(host)
        return "$base/xmltv.php?username=${enc(user)}&password=${enc(password)}"
    }

    fun vod(client: OkHttpClient, host: String, user: String, password: String): List<VodItem> {
        val base = base(host)
        val api = api(host, user, password)
        val categories = HashMap<String, String>()
        runCatching {
            JsonParser.parseString(get(client, "$api&action=get_vod_categories")).asJsonArray
                .forEach { element ->
                    val obj = element.asJsonObject
                    categories[obj.str("category_id")] = obj.str("category_name")
                }
        }
        val array = JsonParser.parseString(get(client, "$api&action=get_vod_streams")).asJsonArray
        val output = ArrayList<VodItem>(array.size())
        array.forEach { element ->
            val obj = element.asJsonObject
            val id = obj.str("stream_id")
            if (id.isEmpty()) return@forEach
            output.add(
                VodItem(
                    id = id,
                    name = obj.str("name").ifBlank { "Film $id" },
                    poster = image(host, obj.str("stream_icon")),
                    category = categories[obj.str("category_id")] ?: "Films",
                    kind = VodItem.KIND_MOVIE,
                    rating = obj.str("rating"),
                    year = obj.str("year"),
                    ext = obj.str("container_extension").ifBlank { "mp4" },
                    url = "$base/movie/${enc(user)}/${enc(password)}/$id." +
                        obj.str("container_extension").ifBlank { "mp4" }
                )
            )
        }
        return output
    }

    fun series(client: OkHttpClient, host: String, user: String, password: String): List<VodItem> {
        val api = api(host, user, password)
        val categories = HashMap<String, String>()
        runCatching {
            JsonParser.parseString(get(client, "$api&action=get_series_categories")).asJsonArray
                .forEach { element ->
                    val obj = element.asJsonObject
                    categories[obj.str("category_id")] = obj.str("category_name")
                }
        }
        val array = JsonParser.parseString(get(client, "$api&action=get_series")).asJsonArray
        val output = ArrayList<VodItem>(array.size())
        array.forEach { element ->
            val obj = element.asJsonObject
            val id = obj.str("series_id")
            if (id.isEmpty()) return@forEach
            output.add(
                VodItem(
                    id = id,
                    name = obj.str("name").ifBlank { "Série $id" },
                    poster = image(host, obj.str("cover")),
                    category = categories[obj.str("category_id")] ?: "Séries",
                    kind = VodItem.KIND_SERIES,
                    rating = obj.str("rating"),
                    year = obj.str("releaseDate").ifBlank { obj.str("release_date") }
                )
            )
        }
        return output
    }

    fun vodInfo(
        client: OkHttpClient,
        host: String,
        user: String,
        password: String,
        vodId: String
    ): VodDetails {
        val base = base(host)
        val raw = get(client, "${api(host, user, password)}&action=get_vod_info&vod_id=$vodId")
        val root = JsonParser.parseString(raw).asJsonObject
        val info = root.obj("info") ?: JsonObject()
        val movie = root.obj("movie_data") ?: JsonObject()
        val ext = movie.str("container_extension").ifBlank { "mp4" }
        val streamId = movie.str("stream_id").ifBlank { vodId }
        return VodDetails(
            plot = info.str("plot").ifBlank { info.str("description") }
                .ifBlank { info.str("overview") }.ifBlank { movie.str("plot") }
                .ifBlank { movie.str("description") },
            cast = info.str("cast").ifBlank { info.str("actors") },
            director = info.str("director"),
            genre = info.str("genre"),
            released = info.str("releasedate").ifBlank { info.str("release_date") },
            duration = info.str("duration").ifBlank { info.str("episode_run_time") },
            backdrop = image(host, info.str("backdrop_path").ifBlank { info.str("movie_image") }),
            trailer = info.str("youtube_trailer"),
            rating = info.str("rating").ifBlank { info.str("rating_imdb") },
            url = "$base/movie/${enc(user)}/${enc(password)}/$streamId.$ext"
        )
    }

    fun seriesInfo(
        client: OkHttpClient,
        host: String,
        user: String,
        password: String,
        seriesId: String
    ): VodDetails {
        val base = base(host)
        val raw = get(client, "${api(host, user, password)}&action=get_series_info&series_id=$seriesId")
        val root = JsonParser.parseString(raw).asJsonObject
        val info = root.obj("info") ?: JsonObject()
        val seasons = ArrayList<VodSeason>()
        val episodesJson = root.obj("episodes")
        if (episodesJson != null) {
            val keys = episodesJson.keySet().sortedBy { it.toIntOrNull() ?: 0 }
            keys.forEach { key ->
                val seasonNumber = key.toIntOrNull() ?: 0
                val list = episodesJson.arr(key)?.objects() ?: emptyList()
                val episodes = list.mapIndexed { index, obj ->
                    val epInfo = obj.obj("info") ?: JsonObject()
                    val id = obj.str("id")
                    val ext = obj.str("container_extension").ifBlank { "mp4" }
                    VodEpisode(
                        id = id,
                        title = obj.str("title").ifBlank { "Épisode ${index + 1}" },
                        season = seasonNumber,
                        number = obj.num("episode_num").toInt().takeIf { it > 0 } ?: (index + 1),
                        url = "$base/series/${enc(user)}/${enc(password)}/$id.$ext",
                        plot = epInfo.str("plot"),
                        duration = epInfo.str("duration").ifBlank { epInfo.str("duration_secs") },
                        image = image(host, epInfo.str("movie_image"))
                    )
                }
                if (episodes.isNotEmpty()) seasons.add(VodSeason(seasonNumber, episodes))
            }
        }
        return VodDetails(
            plot = info.str("plot").ifBlank { info.str("description") }
                .ifBlank { info.str("overview") },
            cast = info.str("cast"),
            director = info.str("director"),
            genre = info.str("genre"),
            released = info.str("releaseDate").ifBlank { info.str("releasedate") },
            duration = info.str("duration"),
            backdrop = image(host, info.str("backdrop_path").ifBlank { info.str("cover") }),
            trailer = info.str("youtube_trailer"),
            rating = info.str("rating"),
            seasons = seasons
        )
    }

    /** Complète une affiche relative à partir du serveur Xtream. */
    private fun image(host: String, value: String): String =
        ImageUrls.absolute(value, runCatching { base(host) }.getOrNull())

    private fun base(host: String): String {
        val value = host.trim().trimEnd('/')
        if (value.isEmpty()) error("Serveur Xtream manquant")
        return if (value.startsWith("http")) value else "http://$value"
    }

    private fun api(host: String, user: String, password: String): String =
        "${base(host)}/player_api.php?username=${enc(user)}&password=${enc(password)}"

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun get(client: OkHttpClient, url: String): String {
        val request = Request.Builder().url(url).header("User-Agent", M3u.USER_AGENT).build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) error("HTTP ${response.code}")
            return response.body?.string() ?: error("Réponse vide")
        }
    }
}
