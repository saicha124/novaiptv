package com.novatv.player.playback

import java.util.Calendar
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Mesure du débit réel et décisions de tampon (guide §5).
 *
 * La vitesse est lissée par une moyenne mobile exponentielle (EWMA) : une
 * pointe d'une seconde ne fait pas croire à un débit stable, et une chute
 * franche n'est pas ignorée. Le score de stabilité dit si le débit est régulier
 * ou en dents de scie.
 *
 * Le débit vidéo requis est estimé dans cet ordre : taille du fichier divisée
 * par la durée, puis métadonnées du codec, puis résolution et codec.
 */
class AdaptiveBufferManager {

    companion object {
        /** Lissage EWMA du débit (~15-20 s). */
        private const val ALPHA = 0.25
        /** Lissage de la variance. */
        private const val BETA = 0.20
        /** Fenêtre de mesure du débit. */
        private const val WINDOW_MS = 1000L
        /** Silence toléré avant de baisser la vitesse mesurée. */
        private const val GRACE_MS = 3000L
    }

    @Volatile
    var smoothedDownloadSpeedBps: Double = 0.0
        private set

    @Volatile
    var speedVarianceBps: Double = 0.0
        private set

    @Volatile
    var effectiveVideoBitrateBps: Double = 0.0
        private set

    @Volatile
    var lastByteAtMs: Long = 0L
        private set

    private var windowBytes = 0L
    private var windowStart = 0L
    private var lastDecayAt = 0L
    private var calibrated = false

    /** Nouveau média : on repart de zéro avec l'estimation du codec. */
    fun reset(bitrateBps: Double = 0.0, nowMs: Long = System.currentTimeMillis()) {
        smoothedDownloadSpeedBps = 0.0
        speedVarianceBps = 0.0
        effectiveVideoBitrateBps = bitrateBps
        windowBytes = 0L
        windowStart = nowMs
        lastDecayAt = nowMs
        lastByteAtMs = 0L
        calibrated = bitrateBps > 0.0
    }

    /** Chaque bloc reçu du réseau passe ici (octets lus par le proxy). */
    fun recordBytesDownloaded(bytes: Long, nowMs: Long = System.currentTimeMillis()) {
        if (bytes <= 0L) return
        // Silence de plus de 3 s : pause volontaire (tampon plein). La fenêtre
        // repart, mais la vitesse lissée n'est pas effacée.
        if (lastByteAtMs > 0L && nowMs - lastByteAtMs > GRACE_MS) {
            windowBytes = 0L
            windowStart = nowMs
        }
        lastByteAtMs = nowMs
        if (windowStart == 0L) windowStart = nowMs
        windowBytes += bytes
        val elapsed = nowMs - windowStart
        if (elapsed < WINDOW_MS) return
        val instBps = windowBytes * 1000.0 / elapsed
        val diff = instBps - smoothedDownloadSpeedBps
        speedVarianceBps = BETA * diff * diff + (1.0 - BETA) * speedVarianceBps
        smoothedDownloadSpeedBps = ALPHA * instBps + (1.0 - ALPHA) * smoothedDownloadSpeedBps
        windowBytes = 0L
        windowStart = nowMs
        // Décroissance sur silence réseau : une vitesse élevée d'il y a
        // 10 secondes ne doit pas faire croire que le réseau tient encore.
        val silence = nowMs - lastByteAtMs
        if (silence > GRACE_MS) {
            val factor = exp(-0.5 * ((silence - GRACE_MS) / 1000.0))
            smoothedDownloadSpeedBps *= factor
            lastDecayAt = nowMs
        }
    }

    /** Vitesse lissée, en Mo/s (octets par seconde). */
    fun downloadBytesPerSecond(): Double = smoothedDownloadSpeedBps

    fun downloadMbps(): Double = smoothedDownloadSpeedBps * 8.0 / 1_000_000.0

    fun videoMbps(): Double = effectiveVideoBitrateBps * 8.0 / 1_000_000.0

    /** Score de stabilité de 0,1 (dents de scie) à 1,0 (débit régulier). */
    fun stabilityScore(): Double {
        val speed = smoothedDownloadSpeedBps
        if (speed <= 1.0) return 0.1
        val sigma = sqrt(speedVarianceBps)
        return (1.0 - sigma / speed).coerceIn(0.1, 1.0)
    }

    /** Débit vidéo estimé : taille du fichier divisée par la durée. */
    fun updateBitrateFromLength(totalBytes: Long, durationSec: Double) {
        if (totalBytes <= 0L || durationSec <= 0.0) return
        val bps = totalBytes * 8.0 / durationSec
        if (bps in 300_000.0..80_000_000.0) {
            effectiveVideoBitrateBps = bps
            calibrated = true
        }
    }

    /** Estimation par résolution et codec, quand le fichier ne dit rien. */
    fun updateBitrateFromFormat(width: Int, height: Int, hevc: Boolean) {
        if (width <= 0 || height <= 0) return
        val scope = width.toDouble() / height.toDouble() >= 2.1
        val mbps = when {
            width >= 3000 || height >= 2000 -> if (hevc) 10.0 else 16.0
            width >= 1700 -> when {
                hevc && scope -> 2.2
                hevc -> 3.2
                scope -> 3.2
                else -> 5.0
            }
            width >= 1200 -> if (hevc) 1.6 else 2.5
            else -> if (hevc) 1.0 else 1.5
        }
        if (effectiveVideoBitrateBps <= 0.0) {
            effectiveVideoBitrateBps = mbps * 1_000_000.0
        }
    }

    /** Ratio débit disponible / débit du flux (1,0 = juste à temps). */
    fun ratio(): Double {
        val video = effectiveVideoBitrateBps
        if (video <= 0.0) return if (smoothedDownloadSpeedBps > 0.0) 1.0 else 0.0
        return smoothedDownloadSpeedBps / video
    }

    /** Vrai quand le réseau ne couvre pas le flux. */
    fun isBandwidthDeficit(): Boolean {
        if (effectiveVideoBitrateBps <= 0.0) return false
        if (smoothedDownloadSpeedBps <= 0.0) return true
        return ratio() < 0.95
    }

    /** Vrai quand le réseau ne couvre pas 85 % du flux (seuil du guide). */
    fun isCriticalDeficit(): Boolean = ratio() < 0.85

    /**
     * Calibration basse : si le tampon grandit malgré un débit mesuré inférieur
     * à l'estimation, c'est que le flux demande moins. On abaisse l'estimation,
     * jamais au-dessous de 800 kbit/s. On ne l'abaisse jamais quand le tampon
     * diminue (sinon on croit à tort que le flux est léger).
     */
    fun calibrateFromBuffer(bufferGrowing: Boolean) {
        if (!bufferGrowing) return
        val video = effectiveVideoBitrateBps
        if (video <= 800_000.0) return
        val speed = smoothedDownloadSpeedBps
        if (speed <= 0.0 || speed >= video) return
        effectiveVideoBitrateBps = max(800_000.0, speed * 1.10)
    }

    /** Tampon « sain » visé en VOD selon le ratio de débit (guide §5.3). */
    fun healthyBufferSec(isLive: Boolean): Double {
        if (isLive) return 25.0
        // Non calibré : on reste sur la cible normale.
        if (effectiveVideoBitrateBps <= 0.0) return 40.0
        val r = ratio()
        return when {
            r < 0.50 -> 100.0
            r < 0.70 -> 80.0
            r < 0.95 -> 60.0
            else -> 40.0
        }
    }

    /**
     * Secondes avant la fin du tampon, en tenant compte de la vitesse de
     * lecture. Quand le débit est suffisant, l'infini n'a pas de sens ici :
     * on renvoie une valeur très grande bornée.
     */
    fun timeToStarvationSec(bufferedSec: Double, playbackSpeed: Float): Double {
        if (bufferedSec <= 0.0) return 0.0
        val need = effectiveVideoBitrateBps * playbackSpeed
        val speed = smoothedDownloadSpeedBps
        if (need <= 0.0) return Double.MAX_VALUE
        if (speed >= need) {
            // Le tampon grandit : pas de coupure prévisible.
            val gain = speed - need
            return bufferedSec * gain / gain.coerceAtLeast(1.0) * 10.0
        }
        return bufferedSec * need / (need - speed)
    }

    /** Silence réseau depuis le dernier octet reçu. */
    fun silenceMs(nowMs: Long = System.currentTimeMillis()): Long =
        if (lastByteAtMs <= 0L) 0L else max(0L, nowMs - lastByteAtMs)

    /**
     * Heures chargées : 18 h - 23 h 59, la plage où les fournisseurs d'accès
     * et les serveurs brident le plus les flux.
     */
    fun isPeakHours(): Boolean {
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        return hour in 18..23
    }

    /** Marge restante, de 0 à 1+ : 1,0 = débit juste suffisant. */
    fun marginRatio(): Double {
        val video = effectiveVideoBitrateBps
        if (video <= 0.0) return 1.0
        return min(3.0, smoothedDownloadSpeedBps / video)
    }
}
