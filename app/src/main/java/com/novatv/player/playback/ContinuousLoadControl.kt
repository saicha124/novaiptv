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
    private val targetBytes: Long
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
                targetBufferBytes.toLong()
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

    /** Tampon utile en millisecondes, pour l'affichage. */
    fun effectiveBufferedMs(bufferedDurationUs: Long): Long =
        effectiveBufferedUs(bufferedDurationUs) / 1000L

    override fun shouldContinueLoading(
        playbackPositionUs: Long,
        bufferedDurationUs: Long,
        playbackSpeed: Float
    ): Boolean {
        val bufferedUs = effectiveBufferedUs(bufferedDurationUs)
        val minUs = 45_000_000L
        // 1. Pré-tamponnage initial : ne jamais bloquer.
        if (bufferedUs < minUs) return true
        val allocated = allocatedBytes()
        val ceiling = if (isLiveStream) targetBytes else (targetBytes * 1.10).toLong()

        if (isLiveStream) {
            // 2. Pause Live : on ne laisse pas la mémoire grossir sans fin.
            if (isPaused && bufferedUs >= 15_000_000L) return false
            // 4. Maintien de la socket : relance avant le minimum.
            val refill = maxOf(45_000_000L, 150_000_000L - 6_000_000L)
            if (bufferedUs <= refill) {
                if (allocated >= ceiling) {
                    (getAllocator()).trim()
                    return false
                }
                return true
            }
            return false
        }

        // 2. Pause VOD : le film continue de se remplir, jamais coupé à 15 s.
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
        val maxUs = 240_000_000L
        val refill = maxOf(45_000_000L, maxUs - 10_000_000L)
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
            return true
        }
        val bufferedUs = effectiveBufferedUs(bufferedDurationUs)
        val now = System.currentTimeMillis()
        if (waitingSinceMs == 0L) waitingSinceMs = now
        val waited = now - waitingSinceMs

        if (rebuffering) {
            val stableWait = if (isLiveStream) LIVE_REBUFFER_STABLE_MS else VOD_REBUFFER_STABLE_MS
            // Escalade VOD : 20 s, 25 s, puis 35 s de réserve avant de repartir.
            val targetSec = when {
                rebufferCount <= 1 -> 20
                rebufferCount == 2 -> 25
                else -> 35
            }
            val targetUs = targetSec * 1_000_000L
            if (bufferedUs >= targetUs) return true
            if (waited > stableWait && bufferedUs >= 15_000_000L) return true
            // Soupapes : mieux vaut une image saccadée qu'un écran figé.
            if (waited >= 60_000L) return bufferedUs >= 5_000_000L
            if (waited >= 45_000L) return bufferedUs >= 10_000_000L
            if (waited >= 25_000L) return bufferedUs >= 15_000_000L
            return false
        }

        // Démarrage initial : 70 % de la cible, 10 s au moins.
        if (!isLiveStream) {
            val target = 15_000_000L
            val enough = (target * 7 / 10).coerceAtLeast(10_000_000L)
            if (bufferedUs >= enough) return true
            if (waited >= 12_000L && bufferedUs >= 6_000_000L) return true
            if (waited >= 25_000L && bufferedUs >= 3_000_000L) return true
            if (bufferedUs > lastBufferedUs) lastBufferedUs = bufferedUs
            return false
        }
        // Direct : départ dès la première réserve utile.
        return bufferedUs >= 6_000_000L || waited >= 12_000L
    }
}
