package com.novatv.player.playback

import java.util.Locale
import kotlin.math.roundToInt

/**
 * Apprentissage local du débit réel par hôte CDN et par tranche horaire (0..23 h).
 *
 * Permet d'anticiper le bridage soirée (18h–00h) dès la première seconde :
 * taille Micro-Burst initiale, retard de pré-charge recommandé et préférence
 * HD/SD/HEVC sur les CDN connus pour plafonner à une heure donnée.
 */
class CdnHourlyProfile(raw: String = "") {

    data class Entry(
        val emaMbps: Double,
        val samples: Int
    )

    companion object {
        private const val MAX_ENTRIES = 64
        private const val EMA_ALPHA = 0.30
        private const val LIGHT_QUALITY_THRESHOLD_MBPS = 2.5

        fun key(host: String, hour: Int): String =
            "${host.trim().lowercase(Locale.ROOT)}|${hour.coerceIn(0, 23)}"
    }

    private val entries = LinkedHashMap<String, Entry>()

    init {
        if (raw.isNotBlank()) {
            raw.split(';').forEach { token ->
                val eq = token.indexOf('=')
                if (eq <= 0) return@forEach
                val k = token.substring(0, eq).trim()
                val vals = token.substring(eq + 1).split(',')
                val mbps = vals.getOrNull(0)?.toDoubleOrNull() ?: return@forEach
                val count = vals.getOrNull(1)?.toIntOrNull() ?: 1
                if (k.contains('|') && mbps > 0.0 && count > 0) {
                    entries[k] = Entry(mbps, count)
                }
            }
        }
    }

    @Synchronized
    fun record(host: String, hour: Int, mbps: Double) {
        if (host.isBlank() || mbps <= 0.05 || mbps > 500.0) return
        val k = key(host, hour)
        val prev = entries.remove(k)
        val next = if (prev == null) {
            Entry(mbps, 1)
        } else {
            Entry(prev.emaMbps * (1.0 - EMA_ALPHA) + mbps * EMA_ALPHA, (prev.samples + 1).coerceAtMost(500))
        }
        entries[k] = next
        while (entries.size > MAX_ENTRIES) {
            val eldest = entries.keys.firstOrNull() ?: break
            entries.remove(eldest)
        }
    }

    @Synchronized
    fun estimateMbps(host: String, hour: Int): Double? {
        if (host.isBlank()) return null
        return entries[key(host, hour)]?.takeIf { it.samples >= 1 }?.emaMbps
    }

    /** Vrai si le CDN est historiquement trop lent pour du FHD à cette heure. */
    fun shouldPreferLightQuality(host: String, hour: Int): Boolean {
        val est = estimateMbps(host, hour) ?: return false
        return est < LIGHT_QUALITY_THRESHOLD_MBPS
    }

    /** Taille Micro-Burst recommandée dès le premier octet. */
    fun recommendedBurstBytes(host: String, hour: Int): Long {
        val est = estimateMbps(host, hour) ?: return BurstSizeCalibrator.DEFAULT_BYTES
        return when {
            est < 1.2 -> 1L * 1024L * 1024L
            est < 2.8 -> 2L * 1024L * 1024L
            est < 6.0 -> 4L * 1024L * 1024L
            else -> 8L * 1024L * 1024L
        }
    }

    /** Retard de pré-charge recommandé (en secondes, 10..90). */
    fun recommendedStartDelaySec(host: String, hour: Int): Int? {
        val est = estimateMbps(host, hour) ?: return null
        return when {
            est < 1.2 -> 90
            est < 2.5 -> 60
            est < 4.5 -> 40
            est < 7.0 -> 20
            else -> 10
        }
    }

    @Synchronized
    fun serialize(): String = entries.entries.joinToString(";") { (k, v) ->
        "$k=${(v.emaMbps * 100.0).roundToInt() / 100.0},${v.samples}"
    }
}
