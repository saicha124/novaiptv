package com.novatv.player.playback

import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.DefaultAllocator

/**
 * Contrôleur de tampon du lecteur (guide §4).
 *
 * Il garde la mémoire vive bornée (60 Mo sur une box à moins de 300 Mo de tas,
 * 120 Mo ailleurs) et laisse le tampon profond sur le disque, tenu par le cache
 * Popcorn. Trois règles comptent :
 *
 * - le pré-tamponnage initial n'est jamais bloqué ;
 * - en pause VOD, le film continue de se mettre en cache au lieu de s'arrêter
 *   à 15 s ;
 * - en direct, la socket est relancée dès que le tampon descend à
 *   `max - 6 s`, pour que le serveur ne la ferme jamais (délai d'envoi 30 s).
 */
@UnstableApi
class ContinuousLoadControl private constructor(
    allocator: DefaultAllocator,
    minBufferMs: Int,
    maxBufferMs: Int,
    bufferForPlaybackMs: Int,
    bufferForPlaybackAfterRebufferMs: Int,
    targetBufferBytes: Int,
    prioritizeTimeOverSizeThresholds: Boolean,
    backBufferMs: Int,

    /** Vrai pour un direct, faux pour un film ou une série. */
    @Volatile var isLiveStream: Boolean,
    /** Vrai si le lecteur est en pause. */
    @Volatile var isPaused: Boolean,
    /** Durée continue réellement disponible sur le disque (cache Popcorn). */
    @Volatile var contiguousDiskMs: Long,
    /** Taille du tampon du lecteur, en octets, pour le calcul des seuils. */
    private val targetBytes: Long,
    /** Seuils configurés (en microsecondes), au lieu de constantes figées. */
    private val minBufferUsCfg: Long,
    private val maxBufferUsCfg: Long,
    private val startupBufferUsCfg: Long,
    private val rebufferBufferUsCfg: Long
) : DefaultLoadControl(
    allocator,
    minBufferMs,
    maxBufferMs,
    bufferForPlaybackMs,
    bufferForPlaybackAfterRebufferMs,
    targetBufferBytes,
    prioritizeTimeOverSizeThresholds,
    backBufferMs,
    false
) {

    companion object {
        /** Démarrage demandé par la touche OK pendant l'attente. */
        private const val FORCE_GRACE_MS = 5_000L
        /** Attente maximale de stabilisation après une coupure. */
        private const val VOD_REBUFFER_STABLE_MS = 3_000L
        private const val LIVE_REBUFFER_STABLE_MS = 2_000L

        /** Fabrique du contrôleur avec les réglages du guide. */
        fun create(
            minBufferMs: Int,
            maxBufferMs: Int,
            bufferForPlaybackMs: Int,
            bufferForPlaybackAfterRebufferMs: Int,
            targetBufferBytes: Int,
            backBufferMs: Int,
            isLiveStream: Boolean
        ): ContinuousLoadControl {
            // 64 Ko par allocation, comme le contrôleur par défaut d'ExoPlayer.
            val allocator = DefaultAllocator(true, 64 * 1024)
            return ContinuousLoadControl(
                allocator,
                minBufferMs,
                maxBufferMs,
                bufferForPlaybackMs,
                bufferForPlaybackAfterRebufferMs,
                targetBufferBytes,
                true,
                backBufferMs,
                isLiveStream,
                false,
                0L,
                targetBufferBytes.toLong(),
                minBufferMs.coerceAtLeast(1_000) * 1_000L,
                maxBufferMs.coerceAtLeast(minBufferMs).coerceAtLeast(5_000) * 1_000L,
                bufferForPlaybackMs.coerceAtLeast(500) * 1_000L,
                bufferForPlaybackAfterRebufferMs.coerceAtLeast(1_000) * 1_000L
            )
        }
    }

    /** Démarrage forcé par l'utilisateur (touche OK pendant l'attente). */
    @Volatile
    private var userForcedPlayback = false
    @Volatile
    private var forcedAtMs = 0L

    /** Nombre de coupures vues par le lecteur, pour l'escalade VOD. */
    @Volatile
    var rebufferCount: Int = 0

    /** Début de l'attente en cours (buffering ou reprise). */
    @Volatile
    private var waitingSinceMs = 0L

    /** Vrai si le tampon a progressé depuis la dernière mesure. */
    private var lastBufferedUs = 0L

    /** L'utilisateur demande à voir l'image tout de suite. */
    fun forceStartPlayback() {
        userForcedPlayback = true
        forcedAtMs = System.currentTimeMillis()
    }

    /** Coupure détectée par le lecteur : sert au démarrage après rebuffer. */
    fun onRebufferObserved() {
        rebufferCount = (rebufferCount + 1).coerceAtMost(50)
        waitingSinceMs = System.currentTimeMillis()
    }

    /**
     * Tampon réellement utile. Une sonde de fin de fichier (MKV Cues, MP4 moov)
     * fait croire à ExoPlayer qu'il a 60 s d'avance alors que la mémoire ne
     * contient que 1 Mo : on retombe alors sur l'avance continue du disque.
     */
    /** Octets actuellement occupés en mémoire par le lecteur. */
    private fun allocatedBytes(): Long =
        ((getAllocator() as? DefaultAllocator)?.totalBytesAllocated ?: 0).toLong()

    fun effectiveBufferedUs(bufferedDurationUs: Long): Long {
        if (isLiveStream) return bufferedDurationUs
        val allocated = allocatedBytes()
        val cuesAnomaly =
            (bufferedDurationUs > 60_000_000L && allocated < 4L * 1024L * 1024L) ||
                (bufferedDurationUs > 120_000_000L && allocated < 12L * 1024L * 1024L)
        if (cuesAnomaly) return contiguousDiskMs * 1000L
        if (contiguousDiskMs > 0L) {
            return maxOf(bufferedDurationUs, contiguousDiskMs * 1000L)
        }
        return bufferedDurationUs
    }

    override fun shouldContinueLoading(
        playbackPositionUs: Long,
        bufferedDurationUs: Long,
        playbackSpeed: Float
    ): Boolean {
        val bufferedUs = effectiveBufferedUs(bufferedDurationUs)
        val minUs = minBufferUsCfg
        val maxUs = maxBufferUsCfg
        // 1. Pré-tamponnage initial : ne jamais bloquer.
        if (bufferedUs < minUs) return true
        val allocated = allocatedBytes()
        val ceiling = if (isLiveStream) targetBytes else (targetBytes * 1.10).toLong()

        if (isLiveStream) {
            // 2. Pause Live : on laisse une réserve confortable sans saturer la RAM.
            if (isPaused && bufferedUs >= maxOf(minUs, 30_000_000L)) return false
            // 4. Maintien de la socket : relance avant que le tampon ne tombe sous le max.
            val refill = maxOf(minUs, maxUs - 6_000_000L)
            if (bufferedUs <= refill) {
                if (allocated >= ceiling) {
                    (getAllocator()).trim()
                    return false
                }
                return true
            }
            return false
        }

        // 2. Pause VOD : le film continue de se remplir jusqu'au plafond RAM, jamais coupé à 15 s.
        if (isPaused) {
            if (allocated >= ceiling) {
                (getAllocator()).trim()
                return false
            }
            return true
        }
        // 3. Plafond mémoire absolu (anti-OOM sur box TV).
        if (allocated >= ceiling && bufferedUs >= minUs) {
            (getAllocator()).trim()
            return false
        }
        // 5. Hystérésis VOD : reprise à max - 10 s.
        val refill = maxOf(minUs, maxUs - 10_000_000L)
        return bufferedUs <= refill
    }

    override fun shouldStartPlayback(
        timeline: Timeline,
        mediaPeriodId: MediaSource.MediaPeriodId,
        bufferedDurationUs: Long,
        playbackSpeed: Float,
        rebuffering: Boolean,
        targetLiveOffsetUs: Long
    ): Boolean {
        // Touche OK : l'image arrive tout de suite, le cache continue après.
        if (userForcedPlayback && System.currentTimeMillis() - forcedAtMs < FORCE_GRACE_MS) {
            userForcedPlayback = false
            waitingSinceMs = 0L
            return true
        }
        val bufferedUs = effectiveBufferedUs(bufferedDurationUs)
        val now = System.currentTimeMillis()
        if (waitingSinceMs == 0L) waitingSinceMs = now
        val waited = now - waitingSinceMs

        if (rebuffering) {
            val stableWait = if (isLiveStream) LIVE_REBUFFER_STABLE_MS else VOD_REBUFFER_STABLE_MS
            // Escalade VOD/Live : on augmente progressivement la réserve avant de repartir
            // afin de casser les micro-coupures en chaîne en heures chargées (18h-00h).
            val baseSec = (rebufferBufferUsCfg / 1_000_000L).toInt().coerceAtLeast(6)
            val targetSec = if (isLiveStream) {
                when {
                    rebufferCount <= 1 -> baseSec.coerceAtLeast(6)
                    rebufferCount == 2 -> maxOf(baseSec, 10)
                    else -> maxOf(baseSec, 15)
                }
            } else {
                when {
                    rebufferCount <= 1 -> maxOf(baseSec, 12)
                    rebufferCount == 2 -> maxOf(baseSec, 20)
                    else -> maxOf(baseSec, 30)
                }
            }
            val targetUs = targetSec * 1_000_000L
            if (bufferedUs >= targetUs) { waitingSinceMs = 0L; return true }
            if (waited > stableWait && bufferedUs >= maxOf(startupBufferUsCfg, 6_000_000L)) {
                waitingSinceMs = 0L
                return true
            }
            // Soupapes : mieux vaut une image lente qu'un écran noir figé.
            if (waited >= 45_000L && bufferedUs >= 3_000_000L) { waitingSinceMs = 0L; return true }
            if (waited >= 25_000L && bufferedUs >= 6_000_000L) { waitingSinceMs = 0L; return true }
            if (waited >= 15_000L && bufferedUs >= 10_000_000L) { waitingSinceMs = 0L; return true }
            return false
        }

        // Démarrage initial : respecte startupBufferMs configuré (rapide mais sûr).
        if (!isLiveStream) {
            val enough = startupBufferUsCfg.coerceIn(3_000_000L, 15_000_000L)
            if (bufferedUs >= enough) { waitingSinceMs = 0L; return true }
            if (waited >= 10_000L && bufferedUs >= 3_000_000L) { waitingSinceMs = 0L; return true }
            if (waited >= 20_000L && bufferedUs >= 1_500_000L) { waitingSinceMs = 0L; return true }
            if (bufferedUs > lastBufferedUs) lastBufferedUs = bufferedUs
            return false
        }
        // Direct : départ dès la première réserve utile.
        val liveStart = startupBufferUsCfg.coerceIn(2_500_000L, 8_000_000L)
        if (bufferedUs >= liveStart || waited >= 10_000L) {
            waitingSinceMs = 0L
            return true
        }
        return false
    }
}
