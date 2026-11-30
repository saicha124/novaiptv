package com.novatv.player.data

import android.content.Context
import android.net.Uri
import com.novatv.player.model.Channel
import com.novatv.player.util.ImageUrls
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File

object M3u {

    private val attrRegex = Regex("([A-Za-z0-9_-]+)=\"([^\"]*)\"")

    fun download(client: OkHttpClient, url: String): String {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) error("HTTP ${response.code}")
            return response.body?.string() ?: error("Réponse vide")
        }
    }

    fun downloadTo(client: OkHttpClient, url: String, target: File) {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) error("HTTP ${response.code}")
            val body = response.body ?: error("Réponse vide")
            target.outputStream().use { output -> body.byteStream().copyTo(output) }
        }
    }

    /** Lit une playlist locale (fichier ou URI SAF) ou distante. */
    fun read(context: Context, client: OkHttpClient, location: String): String {
        val trimmed = location.trim()
        if (trimmed.startsWith("content://") || trimmed.startsWith("file://")) {
            val uri = Uri.parse(trimmed)
            return context.contentResolver.openInputStream(uri)?.use { input ->
                input.bufferedReader().readText()
            } ?: error("Fichier illisible")
        }
        if (!trimmed.contains("://")) {
            val file = File(trimmed)
            if (file.exists()) return file.readText()
        }
        return download(client, trimmed)
    }

    /** Copie un guide local (URI SAF) ou distant vers un fichier de travail. */
    fun readTo(context: Context, client: OkHttpClient, location: String, target: File) {
        val trimmed = location.trim()
        if (trimmed.startsWith("content://") || trimmed.startsWith("file://")) {
            val uri = Uri.parse(trimmed)
            context.contentResolver.openInputStream(uri)?.use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            } ?: error("Fichier illisible")
            return
        }
        downloadTo(client, trimmed, target)
    }

    fun idFor(url: String): String = Integer.toHexString(url.hashCode()) + url.length

    /** [base] est l'adresse de la playlist, pour compléter les logos relatifs. */
    fun parse(text: String, base: String = ""): List<Channel> {
        val imageBase = base.trim().takeIf {
            it.startsWith("http://", true) || it.startsWith("https://", true)
        }.orEmpty()
        val result = LinkedHashMap<String, Channel>()
        var group = ""
        var pendingName = ""
        var pendingLogo = ""
        var pendingTvgId = ""
        var pendingGroup = ""
        var pendingCatchup = ""
        var pendingCatchupDays = 0
        var hasPending = false

        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim().removePrefix("\uFEFF").trim()
            if (line.isEmpty()) continue

            if (line.startsWith("#EXTM3U", ignoreCase = true)) continue

            if (line.startsWith("#EXTINF", ignoreCase = true)) {
                val attrs = attrRegex.findAll(line).associate { match ->
                    match.groupValues[1].lowercase() to match.groupValues[2]
                }
                val comma = line.indexOf(',')
                var name = if (comma >= 0) line.substring(comma + 1).trim() else ""
                if (name.isEmpty()) name = attrs["tvg-name"].orEmpty()
                if (name.isEmpty()) name = "Chaîne"

                pendingName = name
                pendingLogo = ImageUrls.absolute(
                    attrs["tvg-logo"].orEmpty().ifEmpty { attrs["logo"].orEmpty() },
                    imageBase
                )
                pendingTvgId = attrs["tvg-id"].orEmpty().ifEmpty { attrs["channel-id"].orEmpty() }
                pendingGroup = attrs["group-title"].orEmpty().trim()

                val source = attrs["catchup-source"].orEmpty()
                    .ifEmpty { attrs["catchup_source"].orEmpty() }
                    .ifEmpty { attrs["timeshift"].orEmpty() }
                val mode = attrs["catchup"].orEmpty()
                val days = attrs["catchup-days"]?.toIntOrNull()
                    ?: attrs["catchup_days"]?.toIntOrNull()
                    ?: attrs["tv_archive_duration"]?.toIntOrNull()
                    ?: 0
                val declared = mode.isNotBlank() && !mode.equals("none", true) &&
                    !mode.equals("false", true)
                pendingCatchup = source
                pendingCatchupDays = when {
                    declared -> days.coerceAtLeast(1)
                    else -> 0
                }
                hasPending = true
                continue
            }

            if (line.startsWith("#EXTGRP:", ignoreCase = true)) {
                group = line.substringAfter(':').trim()
                if (hasPending && pendingGroup.isEmpty()) pendingGroup = group
                continue
            }

            if (line.startsWith("#")) continue

            val url = line
            val channelGroup = pendingGroup.ifBlank { group.ifBlank { "Non classé" } }
            val channel = if (hasPending) {
                Channel(
                    id = idFor(url),
                    name = pendingName,
                    url = url,
                    logo = pendingLogo,
                    group = channelGroup,
                    tvgId = pendingTvgId,
                    catchupSource = pendingCatchup,
                    catchupDays = pendingCatchupDays
                )
            } else {
                Channel(
                    id = idFor(url),
                    name = guessName(url),
                    url = url,
                    group = channelGroup
                )
            }
            result[url] = channel
            hasPending = false
            pendingName = ""
            pendingLogo = ""
            pendingTvgId = ""
            pendingGroup = ""
            pendingCatchup = ""
            pendingCatchupDays = 0
        }

        var number = 1
        return result.values.map { it.copy(number = number++) }
    }

    fun guessName(url: String): String {
        val cleaned = url.substringBefore('?').trimEnd('/')
        val last = cleaned.substringAfterLast('/')
        return last.ifBlank { "Chaîne" }
    }

    const val USER_AGENT = "VLC/3.0.20 LibVLC/3.0.20"
}
