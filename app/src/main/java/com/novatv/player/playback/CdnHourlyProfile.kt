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

    /** Capacités réseau mémorisées par hôte (multi-socket utile, micro-burst accepté). */
    data class HostCap(
        val workers: Int = 1,
        val multiOk: Boolean = true,
        val burstOk: Boolean = true
    )

    companion object {
        private const val MAX_ENTRIES = 64
        private const val EMA_ALPHA = 0.30
        private const val LIGHT_QUALITY_THRESHOLD_MBPS = 2.5
        private const val CAP_PREFIX = "sock!"

        fun key(host: String, hour: Int): String =
            "${host.trim().lowercase(Locale.ROOT)}|${hour.coerceIn(0, 23)}"

        private fun hostKey(host: String): String = host.trim().lowercase(Locale.ROOT)
    }

    private val entries = LinkedHashMap<String, Entry>()
    private val hostCaps = LinkedHashMap<String, HostCap>()

    init {
        if (raw.isNotBlank()) {
            raw.split(';').forEach { token ->
                val eq = token.indexOf('=')
                if (eq <= 0) return@forEach
                val k = token.substring(0, eq).trim()
                val vals = token.substring(eq + 1).split(',')
                if (k.startsWith(CAP_PREFIX)) {
                    val host = k.removePrefix(CAP_PREFIX).trim()
                    if (host.isNotBlank()) {
                        val workers = vals.getOrNull(0)?.toIntOrNull()?.coerceIn(1, 3) ?: 1
                        val multiOk = (vals.getOrNull(1)?.toIntOrNull() ?: 1) != 0
                        val burstOk = (vals.getOrNull(2)?.toIntOrNull() ?: 1) != 0
                        hostCaps[host] = HostCap(workers, multiOk, burstOk)
                    }
                    return@forEach
                }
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

    /** Capacités connues pour un hôte, ou null s'il n'a jamais été testé. */
    @Synchronized
    fun hostCap(host: String): HostCap? {
        if (host.isBlank()) return null
        return hostCaps[hostKey(host)]
    }

    /** Vrai si le multi-socket a échoué ou n'a rien apporté pour cet hôte. */
    @Synchronized
    fun hostPrefersSingleSocket(host: String): Boolean =
        hostCap(host)?.multiOk == false

    /** Vrai si le micro-burst (Connection: close répété) est accepté par cet hôte. */
    @Synchronized
    fun hostAcceptsBurst(host: String): Boolean =
        hostCap(host)?.burstOk != false

    /** Mémorise le résultat réel du striping multi-socket pour un hôte. */
    @Synchronized
    fun recordSocketOutcome(host: String, workers: Int, beneficial: Boolean) {
        if (host.isBlank()) return
        val k = hostKey(host)
        val prev = hostCaps.remove(k) ?: HostCap()
        val next = if (beneficial && workers > 1) {
            HostCap(workers.coerceIn(1, 3), multiOk = true, burstOk = prev.burstOk)
        } else if (workers > 1) {
            HostCap(1, multiOk = false, burstOk = prev.burstOk)
        } else {
            prev
        }
        hostCaps[k] = next
        trimCaps()
    }

    /** Mémorise qu'un hôte refuse les connexions courtes du micro-burst. */
    @Synchronized
    fun recordBurstRejected(host: String) {
        if (host.isBlank()) return
        val k = hostKey(host)
        val prev = hostCaps.remove(k) ?: HostCap()
        hostCaps[k] = prev.copy(burstOk = false)
        trimCaps()
    }

    /** Mémorise qu'un hôte accepte les micro-bursts. */
    @Synchronized
    fun recordBurstAccepted(host: String) {
        if (host.isBlank()) return
        val k = hostKey(host)
        val prev = hostCaps.remove(k) ?: HostCap()
        hostCaps[k] = prev.copy(burstOk = true)
        trimCaps()
    }

    private fun trimCaps() {
        while (hostCaps.size > MAX_ENTRIES) {
            val eldest = hostCaps.keys.firstOrNull() ?: break
            hostCaps.remove(eldest)
        }
    }

    @Synchronized
    fun serialize(): String {
        val tokens = mutableListOf<String>()
        entries.forEach { (k, v) ->
            tokens.add("$k=${(v.emaMbps * 100.0).roundToInt() / 100.0},${v.samples}")
        }
        hostCaps.forEach { (host, cap) ->
            tokens.add(
                "$CAP_PREFIX$host=${cap.workers},${if (cap.multiOk) 1 else 0},${if (cap.burstOk) 1 else 0}"
            )
        }
        return tokens.joinToString(";")
    }
}
