package com.novatv.player.data

import android.util.Xml
import com.novatv.player.model.Program
import com.novatv.player.util.normalizeName
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.FileInputStream
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

object Xmltv {

    /** Résultat du parsing : programmes par clé + alias par chaîne. */
    data class EpgResult(
        val programs: Map<String, List<Program>>,
        val aliases: Map<String, List<String>> = emptyMap()
    )

    fun parse(file: File): EpgResult {
        val byChannel = HashMap<String, MutableList<Program>>()
        val aliases = HashMap<String, MutableList<String>>()

        val parser = Xml.newPullParser()
        runCatching { parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false) }

        open(file).use { input ->
            parser.setInput(input, null)

            var currentChannelId = ""
            var type = parser.eventType

            while (type != XmlPullParser.END_DOCUMENT) {
                if (type == XmlPullParser.START_TAG) {
                    when (parser.name) {
                        "channel" -> {
                            currentChannelId = parser.getAttributeValue(null, "id").orEmpty()
                        }
                        "display-name" -> {
                            val text = parser.nextText().trim()
                            if (currentChannelId.isNotEmpty() && text.isNotEmpty()) {
                                aliases.getOrPut(currentChannelId) { mutableListOf() }.add(text)
                            }
                        }
                        "programme" -> {
                            val channelId = parser.getAttributeValue(null, "channel").orEmpty()
                            val start = parseTime(parser.getAttributeValue(null, "start"))
                            val stop = parseTime(parser.getAttributeValue(null, "stop"))

                            var title = ""
                            var desc = ""
                            var category = ""

                            var event = parser.next()
                            while (!(event == XmlPullParser.END_TAG && parser.name == "programme") &&
                                event != XmlPullParser.END_DOCUMENT
                            ) {
                                if (event == XmlPullParser.START_TAG) {
                                    when (parser.name) {
                                        "title" -> if (title.isEmpty()) title = parser.nextText().trim()
                                        "desc" -> if (desc.isEmpty()) desc = parser.nextText().trim()
                                        "category" -> if (category.isEmpty()) category = parser.nextText().trim()
                                    }
                                }
                                event = parser.next()
                            }

                            if (channelId.isNotEmpty() && stop > start && title.isNotEmpty()) {
                                byChannel.getOrPut(channelId) { mutableListOf() }
                                    .add(Program(start, stop, title, desc, category))
                            }
                        }
                    }
                }
                type = parser.next()
            }
        }

        val output = HashMap<String, List<Program>>()
        for ((channelId, programs) in byChannel) {
            val sorted = programs.sortedBy { it.start }
            output[channelId.lowercase(Locale.ROOT)] = sorted
            aliases[channelId]?.forEach { name ->
                val key = normalizeName(name)
                if (key.isNotEmpty() && !output.containsKey(key)) output[key] = sorted
            }
        }
        return EpgResult(output, aliases.mapValues { it.value.toList() })
    }

    /** Ouvre le guide, compressé (.xml.gz) ou non : les sources publiques sont souvent gzippées. */
    private fun open(file: File): java.io.InputStream {
        val buffered = java.io.BufferedInputStream(FileInputStream(file))
        buffered.mark(2)
        val first = buffered.read()
        val second = buffered.read()
        buffered.reset()
        return if (first == 0x1f && second == 0x8b) {
            java.util.zip.GZIPInputStream(buffered)
        } else {
            buffered
        }
    }

    private fun parseTime(raw: String?): Long {
        if (raw.isNullOrBlank()) return 0L
        val value = raw.trim()
        val digits = value.takeWhile { it.isDigit() }
        if (digits.length < 14) return 0L

        val formatter = SimpleDateFormat("yyyyMMddHHmmss", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val base = try {
            formatter.parse(digits.substring(0, 14))?.time ?: 0L
        } catch (error: Exception) {
            0L
        }
        if (base == 0L) return 0L

        val rest = value.substring(digits.length).replace(" ", "")
        var offsetMinutes = 0
        if (Regex("[+-]\\d{4}").matches(rest)) {
            val sign = if (rest[0] == '-') -1 else 1
            offsetMinutes = sign * (rest.substring(1, 3).toInt() * 60 + rest.substring(3, 5).toInt())
        }
        return base - offsetMinutes * 60_000L
    }
}
