package com.novatv.player.data

import com.novatv.player.model.Channel
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Construit une URL de replay (catch-up) à partir des attributs M3U
 * (`catchup`, `catchup-source`, `catchup-days`) ou de l'archive Xtream / Stalker.
 */
object Catchup {

    // L'accolade fermante doit être échappée : sur Android 8/9, l'ancienne
    // forme `([^}]*)}` levait PatternSyntaxException au chargement de la classe
    // et faisait planter l'écran Replay (ExceptionInInitializerError).
    private val formatStart = Regex("\\$\\{\\(b\\)([^}]*)\\}")
    private val formatStop = Regex("\\$\\{\\(e\\)([^}]*)\\}")

    fun available(channel: Channel): Boolean =
        channel.catchupSource.isNotBlank() || channel.catchupDays > 0

    fun url(store: Store, channel: Channel, start: Long, stop: Long): String? {
        if (channel.catchupSource.isNotBlank()) {
            return expand(channel.catchupSource, start, stop)
        }
        if (channel.catchupDays <= 0) return null

        if (store.sourceMode == Store.MODE_XTREAM && channel.xtreamId.isNotBlank()) {
            val base = store.xtreamHost.trim().trimEnd('/')
            if (base.isEmpty()) return null
            val user = enc(store.xtreamUser)
            val pass = enc(store.xtreamPass)
            val duration = ((stop - start) / 60_000L).coerceAtLeast(1L)
            val date = SimpleDateFormat("yyyy-MM-dd:HH-mm", Locale.US).format(Date(start))
            val ext = channel.xtreamExt.ifBlank { "m3u8" }
            return "$base/timeshift/$user/$pass/$duration/$date/${channel.xtreamId}.$ext"
        }

        if (store.sourceMode == Store.MODE_STALKER && channel.xtreamId.isNotBlank()) {
            val root = Stalker.rootOf(store.stalkerUrl)
            val mac = store.effectiveMac
            val duration = ((stop - start) / 60_000L).coerceAtLeast(1L)
            return "$root/play/timeshift.php?mac=$mac&stream=${channel.xtreamId}" +
                "&start=${start / 1000L}&duration=$duration&extension=m3u8"
        }
        return null
    }

    /** Remplace les marqueurs des modèles M3U. */
    fun expand(template: String, start: Long, stop: Long): String {
        var out = template.trim()
        out = formatStart.replace(out) { match -> format(match.groupValues[1], start) }
        out = formatStop.replace(out) { match -> format(match.groupValues[1], stop) }

        val startUtc = SimpleDateFormat("yyyyMMddHHmmss", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date(start))
        val stopUtc = SimpleDateFormat("yyyyMMddHHmmss", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date(stop))
        val startEpoch = (start / 1000L).toString()
        val stopEpoch = (stop / 1000L).toString()
        val duration = ((stop - start) / 60_000L).coerceAtLeast(1L).toString()

        val replacements = linkedMapOf(
            "\${start}" to startUtc,
            "\${end}" to stopUtc,
            "\${utc}" to startEpoch,
            "\${utcend}" to stopEpoch,
            "\${lutc}" to startEpoch,
            "\${endutc}" to stopEpoch,
            "\${duration}" to duration,
            "\${timestamp}" to startEpoch,
            "{start}" to startUtc,
            "{end}" to stopUtc,
            "{utc}" to startEpoch,
            "{utcend}" to stopEpoch,
            "{lutc}" to startEpoch,
            "{duration}" to duration,
            "{timestamp}" to startEpoch
        )
        replacements.forEach { (marker, value) -> out = out.replace(marker, value) }
        return out
    }

    private fun format(pattern: String, time: Long): String {
        if (pattern.isBlank()) return (time / 1000L).toString()
        return runCatching {
            SimpleDateFormat(pattern, Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }.format(Date(time))
        }.getOrDefault((time / 1000L).toString())
    }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")
}
