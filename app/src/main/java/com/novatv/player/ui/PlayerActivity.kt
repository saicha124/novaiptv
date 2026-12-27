package com.novatv.player.ui

import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.drawable.Icon
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Rational
import android.util.TypedValue
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceView
import android.view.View
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.view.WindowManager
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.datasource.HttpDataSource
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.recyclerview.widget.LinearLayoutManager
import coil.load
import com.novatv.player.App
import com.novatv.player.R
import com.novatv.player.data.Catchup
import com.novatv.player.data.Repo
import com.novatv.player.data.Store
import com.novatv.player.databinding.ActivityPlayerBinding
import com.novatv.player.model.Channel
import com.novatv.player.model.Program
import com.novatv.player.rec.RecordingService
import com.novatv.player.ui.adapter.ChannelAdapter
import com.novatv.player.ui.adapter.ChannelRow
import com.novatv.player.util.AudioRenderersFactory
import com.novatv.player.util.DecoderSelector
import com.novatv.player.util.LiveDvr
import com.novatv.player.util.MediaHttp
import com.novatv.player.util.OfflineDownloads
import com.novatv.player.util.Parental
import com.novatv.player.util.ProviderHealth
import com.novatv.player.util.SpeedProbe
import com.novatv.player.util.TimingLog
import com.novatv.player.util.VodCache
import com.novatv.player.util.formatClock
import com.novatv.player.util.formatDuration
import com.novatv.player.util.formatTime
import com.novatv.player.util.normalizeName
import com.novatv.player.util.openExternalPlayer
import com.novatv.player.util.progressOf
import com.novatv.player.playback.ErrorCategory
import com.novatv.player.playback.LiveController
import com.novatv.player.playback.MediaType
import com.novatv.player.playback.NetworkMonitor
import com.novatv.player.playback.ContinuousLoadControl
import com.novatv.player.playback.EveningShield
import com.novatv.player.playback.PlaybackRecoveryEngine
import com.novatv.player.playback.PlaybackSession
import com.novatv.player.playback.PopcornProxy
import com.novatv.player.playback.StreamDiagnostics
import com.novatv.player.playback.VodController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URL
import java.util.Locale
import kotlin.math.abs

class PlayerActivity : AppCompatActivity() {

    private val playbackEngine = PlaybackRecoveryEngine()
    private val liveController = LiveController(playbackEngine.config)
    private val vodController = VodController(playbackEngine.config)
    private var lastErrorCategory: ErrorCategory = ErrorCategory.UNKNOWN
    private lateinit var networkMonitor: NetworkMonitor
    private var playbackSession: PlaybackSession? = null
    /** Contrôleur de tampon du guide (mémoire bornée, reprise, pause VOD). */
    private var continuousLoad: ContinuousLoadControl? = null
    /** Bouclier 18 h - 00 h : paliers de vitesse 0,94x à 0,60x. */
    private val eveningShield = EveningShield()

    private val evalRunnable = object : Runnable {
        override fun run() {
            val p = player ?: return
            val bufSec = ((p.bufferedPosition - p.currentPosition).coerceAtLeast(0L)) / 1000.0
            val bitrate = p.videoFormat?.bitrate?.toDouble() ?: 0.0
            val hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
            val recent = networkMonitor.recentRebuffer()
            networkMonitor.setRecentRebuffer(false)
            val state = playbackEngine.classifyNetwork(
                bitrate, bufSec, networkMonitor.consecutiveFailures(), recent
            )
            val mt = playbackSession?.mediaType ?: MediaType.LIVE
            val hasAlt = player?.currentTracks?.groups?.any { g ->
                g.type == androidx.media3.common.C.TRACK_TYPE_VIDEO && g.length > 1
            } == true ||
                (player?.currentTracks?.groups?.count { it.type == androidx.media3.common.C.TRACK_TYPE_VIDEO } ?: 0) > 1
            val decision = playbackEngine.decisions.decide(
                playbackEngine.throughput.smoothedBps(), bitrate, bufSec, state, hasAlt, mt
            )
            playbackEngine.diagnostics.record(
                "decision", "${decision.name} state=$state buf=${bufSec}s tp=${playbackEngine.throughput.smoothedBps()}"
            )
            // Politique soir : priorité à la session active (pas de préchargement).
            if (playbackEngine.isEveningHour(hour)) {
                playbackEngine.diagnostics.record("evening", "active")
            }
            handler.postDelayed(this, playbackEngine.config.evalIntervalMs)
        }
    }

    companion object {
        /** Vrai pendant la lecture : l'accueil et le catalogue restent en veille. */
        @Volatile var playbackActive: Boolean = false
        const val EXTRA_CHANNEL_ID = "channel_id"
        const val EXTRA_LIST_KEY = "list_key"
        const val EXTRA_URL = "direct_url"
        const val EXTRA_TITLE = "direct_title"
        const val EXTRA_NEXT_URL = "next_url"
        const val EXTRA_NEXT_TITLE = "next_title"
        const val EXTRA_VOD_ID = "vod_id"
        const val EXTRA_POSTER = "vod_poster"
        const val EXTRA_START_MS = "start_ms"
        const val EXTRA_EPISODE_CMD = "episode_cmd"
        const val EXTRA_EPISODE_NUMBER = "episode_number"
        const val EXTRA_SERIES_ID = "series_id"
        const val EXTRA_NEXT_ID = "next_id"
        const val EXTRA_NEXT_CMD = "next_cmd"
        const val EXTRA_NEXT_NUMBER = "next_number"
        const val EXTRA_OFFLINE_CACHE = "offline_cache"
        /** Bouquet de la chaîne regardée, renvoyé à l'écran TV au retour. */
        const val EXTRA_PLAYED_GROUP = "played_group"
        private const val OVERLAY_TIMEOUT = 7000L
        /** Sans nouvelle image pendant ce délai, le flux est considéré figé. */
        private const val STALL_MS = 15_000L
        private const val WATCH_MS = 5_000L
        /** Marge après le retard demandé avant de renoncer au tampon local. */
        private const val DVR_START_MARGIN_MS = 45_000L
        /** Avance minimale avant de mettre la lecture en pause pour recharger. */
        private const val REFILL_FLOOR_MS = 4_000L
        /** Réserve d'octets estimée par seconde de vidéo (~9 Mbit/s). */
        private const val BYTES_PER_SECOND = 1_100_000L
        /** Attente maximale avant la première image, même avec 120 s choisis. */
        private const val START_RESERVE_SEC = 30
        /** Sauvegarde de position VOD toutes les 15 s. */
        private const val POSITION_SAVE_MS = 8_000L

        /** Après les relances rapprochées épuisées : tentatives espacées. */
        private const val SLOW_RETRY_DELAY_MS = 20_000L
        private const val SLOW_RETRY_MAX = 6
        /** Retard maximal repris après une coupure du direct (garde le tampon). */
        private const val LIVE_RETARD_MAX_MS = 120_000L
        /** Retard maximal proposé au départ (réglage : 0 à 90 s + marge DVR). */
        private const val START_RETARD_MAX_MS = 105_000L
        /** Sans nouvelle avance pendant ce délai, la lecture démarre sans attendre. */
        private const val START_LEAD_STALL_MS = 6_000L
        private const val ACTION_PIP_PLAY = "com.novatv.player.PIP_PLAY_PAUSE"
        private const val ACTION_PIP_REW = "com.novatv.player.PIP_REWIND"
    }

    private lateinit var binding: ActivityPlayerBinding
    private val repo: Repo by lazy { (application as App).repo }
    private val handler = Handler(Looper.getMainLooper())

    private var player: ExoPlayer? = null
    private var list: List<Channel> = emptyList()
    private var drawerAll: List<Channel> = emptyList()
    private var index = 0
    private var current: Channel? = null
    private var listKey = "all"
    private var playToken = 0

    private var overlayVisible = false
    private var quickVisible = false
    private var drawerVisible = false
    private var drawerRecents = false
    private var numberBuffer = ""
    private var directMode = false
    private var builtVideoMode = ""
    private var builtAudioMode = ""
    private var catchupProgram: Program? = null
    private var subtitlesEnabled = true
    private var videoFrameRate = 0f
    private var appliedFrameRate = -1f
    private var estimatedBitsPerSec = 0L

    private var watchStart = 0L
    private var watchChannelId: String? = null

    /** Barre de progression manipulée au doigt : on ne l'écrase pas pendant le glissement. */
    private var progressTracking = false

    /** Lecture en mini-player (PiP) : la chaîne doit continuer à jouer. */
    private var pipMode = false

    /**
     * Nouvelles tentatives après un refus de lecture (401/403/405) : lien frais,
     * puis autre jeu d'en-têtes, entre deux limites raisonnables.
     */
    private var authAttempts = 0
    private var currentUrl = ""

    /** Relances automatiques après coupure (réglages « Reconnexion auto »). */
    private var reconnectAttempts = 0
    // Circuit breaker : échecs consécutifs par hôte et suspension temporaire.
    private val hostFailureCount = HashMap<String, Int>()
    private val hostSuspendedUntil = HashMap<String, Long>()

    /** Chien de garde anti-gel (position inchangée). */
    private var stallLastPosition = 0L
    private var stallLastMove = 0L
    private var stallHold = false
    /** Une relance est en cours (lien frais en cours de demande) : pas de doublon. */
    private var reconnectInFlight = false
    /** Incrémenté à chaque playUrl : une relance plus ancienne ne relance pas. */
    private var playGeneration = 0
    private var trackSelector: DefaultTrackSelector? = null
    private var freezeCount = 0
    /** Repli qualité déjà appliqué pendant ce buffering prolongé. */
    private var qualityFallbackDone = false
    /** Instant où le buffering a commencé, pour relancer si ça dure trop. */
    private var bufferingStart = 0L


    /** Garde-fou de réserve : pause brève pour recharger au lieu de se figer. */
    private var refillHold = false
    private var refillSince = 0L
    private var refillLastBuffered = 0L
    private var refillSpeed = 1f
    /** Délai avant de réarmer le garde-fou, pour ne pas boucler pause/reprise. */
    private var refillCooldownUntil = 0L
    /** Dernier instant où la réserve a réellement progressé pendant la pause. */
    private var refillStillSince = 0L
    /** Plus grande avance atteinte par le flux : mesure sa fenêtre réelle. */
    private var windowAheadMax = 0L
    /** Direct à fenêtre courte : la pause de reconstitution est inutile. */
    private var guardDisabled = false
    private var shortWindow = false
    private var shortWindowLogged = false
    /** Dernier ajustement de vitesse en fenêtre courte (anti-oscillation). */
    private var lastShortSpeedAt = 0L

    /** Journal de lecture : titre en cours, début et dernière mesure périodique. */
    private var streamLabel = ""
    private var playStartedAt = 0L
    /** Instant de la première image : la fenêtre se mesure à partir de là. */
    private var firstFrameAt = 0L
    private var lastStreamLog = 0L
    private var firstFrameLogged = false
    /** Dernière image réellement décodée, capturée à la première image rendue. */
    private var capturedFirstFrame: Bitmap? = null
    /** Ouverture de l'écran de lecture : départ de la mesure lancement → première image. */
    private var playerOpenedAt = 0L
    /** Croissance de la réserve : un échantillon toutes les 2 s les 30 premières
     *  secondes, puis toutes les 10 s, puis un bilan à 60 s. */
    private var bufferTraceDone = false
    private var bufferTraceMax = 0
    private var nextBufferSampleAt = 0L
    /** Fin d'affichage du badge réseau : dix secondes après un démarrage ou un
     *  changement de réseau, il disparaît au lieu de rester sur l'image. */
    private var netBadgeUntil = 0L
    /** Coupures après la première image : nombre et temps total passé en tampon. */
    private var rebufferCount = 0
    private var rebufferSince = 0L
    private var rebufferTotalMs = 0L
    /** Reprises immédiates du même lien avant les relances espacées. */
    private var sameUrlRetries = 0

    /** Options retenues à la création du lecteur (recréé si la qualité change). */
    private var cacheablePlayback = false
    private var downloadedPlayback = false
    /** Vrai si la lecture en cours est un film/série (VOD), pour adapter le tampon. */
    private var isVodPlayback = false

    /** Écoute du réseau : relance dès qu'une connexion revient. */
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    /** Lien de l'épisode suivant résolu juste avant la fin, pour enchaîner sans attente. */
    private var nextPrepared = false

    /** URL source actuellement bufferisée par le DVR local. */
    private var dvrSourceUrl = ""
    /** URL locale du tampon DVR (http://127.0.0.1:port/). */
    private var dvrLocalUrl = ""
    /** Instant du début du préchargement du direct via le tampon DVR (40 s). */
    private var dvrBufferingStart = 0L
    /** Retard effectif du tampon DVR en cours (secondes), pour l'affichage. */
    private var dvrDelaySec = 0
    /**
     * Flux qui ont échoué en tampon local (refus 401/403, aucune image en 60 s).
     * Ils restent en lecture directe jusqu'à la fermeture du lecteur : les
     * retenter ferait rebasculer le direct en boucle.
     */
    private val dvrFailedUrls = HashSet<String>()

    /** Sauvegarde périodique de la position VOD. */
    private val savePositionRunnable = object : Runnable {
        override fun run() {
            saveVodPosition()
            handler.postDelayed(this, POSITION_SAVE_MS)
        }
    }

    /**
     * Chien de garde anti-gel : une lecture peut se figer sans erreur (lien du
     * portail arrivé à expiration) ; on surveille l'avancée et on relance avec un
     * lien frais, en reprenant à la position mémorisée.
     */
    private val stallWatchdog = object : Runnable {
        override fun run() {
            val exo = player
            if (exo == null) {
                handler.postDelayed(this, WATCH_MS)
                return
            }
            if (!exo.playWhenReady) {
                stallLastMove = System.currentTimeMillis()
                handler.postDelayed(this, WATCH_MS)
                return
            }
            // Pendant le buffering initial, la position reste à 0 : on ne doit
            // pas déclencher de relance tant que le flux n'a pas commencé.
            if (exo.playbackState == Player.STATE_BUFFERING) {
                val nowBuf = System.currentTimeMillis()
                if (bufferingStart == 0L) bufferingStart = nowBuf
                // L'horloge anti-gel ne repart que si la position avance : un
                // lecteur qui alterne chargement/lecture sans avancer doit être
                // relancé, sinon l'image reste figée indéfiniment.
                if (exo.currentPosition != stallLastPosition) {
                    stallLastPosition = exo.currentPosition
                    stallLastMove = nowBuf
                }
                // Le tampon DVR local remplit ses 40 s avant de servir la première
                // image : pendant ce remplissage le buffering est normal, on ne
                // doit pas relancer (sinon le remplissage ne finit jamais).
                val dvrActive = dvrLocalUrl.isNotBlank()
                val dvrFilling = dvrActive && !firstFrameLogged
                // Le tampon local a besoin de tout le retard demandé (60 s ou
                // plus) avant la première image : le délai d'attente suit donc
                // le retard choisi, sinon un tampon de 60 s était abandonné
                // juste avant de pouvoir démarrer.
                val dvrFirstFrameMs = dvrFirstFrameTimeoutMs()
                if (dvrFilling && dvrBufferingStart > 0L &&
                    nowBuf - dvrBufferingStart >= dvrFirstFrameMs
                ) {
                    val src = dvrSourceUrl
                    // Premier silence du tampon : on le relance une fois avec
                    // la même chaîne, pour ne pas perdre le retard tout de suite.
                    if (!dvrRetryDone && src.isNotBlank()) {
                        dvrRetryDone = true
                        TimingLog.log(
                            "dvr: aucune image après ${dvrFirstFrameMs / 1000}s" +
                                " · nouvel essai du tampon · «$streamLabel»"
                        )
                        dvrBufferingStart = nowBuf
                        handler.post { playUrl(src) }
                        handler.postDelayed(this, WATCH_MS)
                        return
                    }
                    if (src.isNotBlank()) {
                        TimingLog.log(
                            "dvr: aucune image après ${dvrFirstFrameMs / 1000}s" +
                                " · bascule sur la lecture directe · «$streamLabel»"
                        )
                        LiveDvr.stop()
                        dvrFailedUrls.add(src)
                        dvrSourceUrl = ""
                        dvrLocalUrl = ""
                        dvrBufferingStart = 0L
                dvrDelaySec = 0
                        binding.bufferingImage.visibility = View.GONE
                        handler.post { playUrl(src) }
                        handler.postDelayed(this, WATCH_MS)
                        return
                    }
                }
                // Pendant l'attente de départ d'un film, on ne relance pas.
                val preloadHold = startLeadHold
                // Si le buffering dure trop longtemps (lien mort, 401 en boucle),
                // on relance avec un lien frais au lieu de laisser le cercle tourner.
                // Avec le tampon local, l'amont se reconnecte tout seul : on lui
                // laisse beaucoup plus de temps, sinon une relance jette le
                // tampon et relance la chaîne en boucle (retard impossible).
                val popcornFlowing = directMode && PopcornProxy.isRunning() &&
                    !PopcornProxy.buffer.isStalled(6_000L)
                val stuck = firstFrameLogged && nowBuf - stallLastMove >=
                    when {
                        dvrActive -> 60_000L
                        popcornFlowing -> 40_000L
                        else -> STALL_MS
                    }
                val bufferingTooLong = nowBuf - bufferingStart >=
                    when {
                        dvrActive -> dvrFirstFrameMs + 30_000L
                        popcornFlowing -> 45_000L
                        else -> 30_000L
                    }
                if (!dvrFilling && !preloadHold && !stallHold &&
                    (bufferingTooLong || stuck)
                ) {
                    stallHold = true
                    bufferingStart = 0L
                    // Réseau faible persistant sur le direct multi-pistes : bascule 480p.
                    // Inutile sur un fichier MKV/MP4 VOD monopiste (évite le faux repli).
                    if (!directMode && !qualityFallbackDone) {
                        qualityFallbackDone = true
                        runCatching {
                            trackSelector?.setParameters(
                                trackSelector!!.buildUponParameters()
                                    .setMaxVideoBitrate(1_500_000)
                                    .setMaxVideoSize(854, 480)
                                    .build()
                            )
                        }
                        TimingLog.log(
                            "lecture: buffering prolongé · repli 480p/1,5 Mbit/s · «$streamLabel»"
                        )
                    }
                    if (dvrActive) {
                        // Avant de renoncer au DVR sur une chaîne FHD/4K qui sature,
                        // tente une variante HD/SD du même nom dans la playlist.
                        if (tryLowerQualityChannelFallback()) {
                            handler.postDelayed(this, WATCH_MS)
                            return
                        }
                        // Le tampon local ne donne plus d'image : le relancer en
                        // boucle ne sert à rien, on repasse une fois en direct.
                        val src = dvrSourceUrl
                        TimingLog.log(
                            "dvr: aucune image depuis ${if (stuck) 60 else 90}s" +
                                " · bascule sur la lecture directe · «$streamLabel»"
                        )
                        LiveDvr.stop()
                        if (src.isNotBlank()) dvrFailedUrls.add(src)
                        dvrSourceUrl = ""
                        dvrLocalUrl = ""
                        dvrBufferingStart = 0L
                dvrDelaySec = 0
                        binding.bufferingImage.visibility = View.GONE
                        if (src.isNotBlank()) handler.post { playUrl(src) }
                        handler.postDelayed(this, WATCH_MS)
                        return
                    }
                    TimingLog.log(
                        "lecture: buffering de 20 s sans image · «$streamLabel»" +
                            " · pos=${(exo.currentPosition) / 1000}s · relance"
                    )
                    handler.post(reconnectNow)
                }
                handler.postDelayed(this, WATCH_MS)
                return
            }
            bufferingStart = 0L
            val pos = exo.currentPosition
            val now = System.currentTimeMillis()
            // Pendant le remplissage du tampon DVR (40 s) ou l'attente de départ
            // d'un film, on ne déclenche jamais de relance.
            if ((dvrLocalUrl.isNotBlank() && !firstFrameLogged) || startLeadHold) {
                stallLastPosition = pos
                stallLastMove = now
                handler.postDelayed(this, WATCH_MS)
                return
            }
            if (pos != stallLastPosition) {
                stallLastPosition = pos
                stallLastMove = now
                stallHold = false
                handler.postDelayed(this, WATCH_MS)
                return
            }
            if (now - stallLastMove >= STALL_MS && !stallHold) {
                // Film/série : on reprend à la position connue. Direct : le
                // retard est noté par markLiveCut() et repris au redémarrage.
                saveVodPosition()
                if (directMode) pendingSeek = reconnectPosition() else pendingSeek = 0L
                stallHold = true
                stallLastMove = now
                freezeCount++
                if (freezeCount >= 2) {
                    trackSelector?.setParameters(
                        trackSelector!!.buildUponParameters()
                            .setMaxVideoBitrate(2_000_000)
                            .setMaxVideoSize(1280, 720)
                            .build()
                    )
                    TimingLog.log(
                        "lecture: gel répété ($freezeCount) · bascule 720p/2 Mbit/s · «$streamLabel»"
                    )
                }
                TimingLog.log(
                    "lecture: image figée depuis ${STALL_MS / 1000}s · «$streamLabel»" +
                        " · pos=${exo.currentPosition / 1000}s · ${streamConfigLabel()}"
                )
                scheduleReconnect("Image figée")
            }
            handler.postDelayed(this, WATCH_MS)
        }
    }

    private val reconnectNow = Runnable {
        // Une seule relance à la fois : plusieurs demandes de lien frais en
        // parallèle invalidaient le lien que la précédente venait d'obtenir
        // et le lecteur tournait en boucle sans jamais démarrer.
        if (reconnectInFlight) return@Runnable
        reconnectInFlight = true
        markLiveCut()
        // Reprise à la position uniquement pour les films/séries : une coupure
        // ou un lien de portail expiré ne doit pas renvoyer le film au début.
        if (directMode) {
            saveVodPosition()
            pendingSeek = reconnectPosition()
        } else {
            pendingSeek = 0L
        }
        // Un titre téléchargé se lit depuis le cache : pas de lien portail à
        // redemander, même après un gel apparent.
        if (OfflineDownloads.isDownloaded(this@PlayerActivity, vodId)) {
            reconnectInFlight = false
            playUrl(currentUrl, resume = true)
            return@Runnable
        }
        stallHold = false
        stallLastMove = System.currentTimeMillis()
        binding.errorText.visibility = View.GONE
        binding.buffering.visibility = View.VISIBLE
        val attempt = reconnectAttempts
        val gen = playGeneration
        lifecycleScope.launch {
            try {
                // Un lien de portail expire : on en redemande un frais avant de rejouer.
                if (repo.store.sourceMode == Store.MODE_STALKER && attempt >= 2) {
                    repo.renewStalkerSession()
                }
                val channel = current
                val film = directMode && episodeNumber <= 0
                val fresh = when {
                    episodeNumber > 0 ->
                        repo.resolveEpisode(episodeCmd, episodeNumber)
                    film -> if (episodeCmd.isNotBlank()) repo.resolveVod(episodeCmd)
                        else repo.resolveVodById(vodId)
                    channel != null -> repo.streamUrl(channel)
                    else -> ""
                }
                // Une lecture plus récente a démarré entre-temps : ne pas écraser.
                if (gen != playGeneration) return@launch
                if (directMode && dvrSourceUrl.isNotBlank()) dvrFailedUrls.add(dvrSourceUrl)
                playUrl(fresh.ifBlank { currentUrl }, resume = directMode)
            } finally {
                reconnectInFlight = false
            }
        }
    }

    /** Une lecture saine d'une minute remet les compteurs de relances à zéro. */
    private val reconnectHealthy = Runnable {
        freezeCount = 0
        qualityFallbackDone = false
        reconnectAttempts = 0
        slowRetries = 0
        rangeResetUrl = ""
        sameUrlRetries = 0
        failoverAttempts = 0
        authAttempts = 0
        popcornAuthRetries = 0
        popcornRecovering = false
        hostFailureCount.clear()
        networkMonitor.resetFailures()
        playbackEngine.decisions.resetHysteresis()
    }

    /**
     * Renouvelle proactivement la session Stalker pendant la lecture d'un film,
     * pour que le jeton ne soit pas expiré au moment de redemander un lien
     * frais (401). Toutes les 90 s, seulement en mode film.
     */
    private val proactiveRenew = object : Runnable {
        override fun run() {
            if (directMode && repo.store.sourceMode == Store.MODE_STALKER) {
                lifecycleScope.launch { runCatching { repo.renewStalkerSession() } }
            }
            handler.postDelayed(this, 90_000L)
        }
    }
    private var seekThumb: android.graphics.drawable.Drawable? = null

    private var nextUrl: String = ""
    private var nextTitle: String = ""

    /** Commande Stalker de l'épisode lu, pour redemander un lien après un 401. */
    @Volatile private var episodeCmd = ""
    @Volatile private var episodeNumber = 0
    @Volatile private var seriesId = ""
    private var nextId = ""
    private var nextCmd = ""
    private var nextNumber = 0

    /** Titre VOD en cours, pour mémoriser la position de reprise. */
    @Volatile private var vodId = ""
    /** Affiche du film ou de la série, montrée pendant le préchargement. */
    private var vodPoster = ""
    private var pendingSeek = 0L
    /** Position de lecture saine la plus avancée, pour ne jamais repartir de 0. */
    private var lastGoodPosition = 0L
    /** Direct : instant de la coupure, pour reprendre au même endroit. */
    private var liveCutAt = 0L
    /** Retard (ms) à appliquer au prochain démarrage du direct, puis remis à zéro. */
    private var liveResumeDelayMs = 0L
    /** Direct : un retour en arrière est à faire sur la prochaine image prête. */
    private var liveRetardPending = false
    /** Direct : le retard obtenu est à mesurer sur la prochaine image prête. */
    private var retardMeasurePending = false
    /** Film/série : attente de l'avance de départ avant la première image. */
    private var startLeadHold = false
    private var startLeadSince = 0L
    /** Plus grande avance vue pendant l'attente de départ, et début du palier. */
    private var startLeadLastAheadMs = 0L
    private var startLeadStallSince = 0L
    /** Adresse d'origine du film, gardée pour le repli hors du cache Popcorn. */
    private var popcornSourceUrl = ""
    private var popcornOfflinePlayback = false
    private var offlineEndToastShown = false
    /** Vrai quand la lecture est déjà repassée sur l'adresse d'origine. */
    private var popcornFallbackDone = false
    /** Vrai pendant une re-résolution du cache Popcorn sur 401. */
    private var popcornRecovering = false
    /** Tentatives de re-résolution du cache Popcorn sur 401. */
    private var popcornAuthRetries = 0
    /** Horodatage d'émission de l'URL Popcorn (vérification proactive avant grand seek). */
    private var popcornUrlIssuedAtMs = 0L
    /** Préparation « Préparer pour ce soir » lancée depuis le lecteur. */
    private var eveningPrepRunning = false
    /** Piste audio choisie à la main : le choix automatique s'arrête. */
    private var audioPickedByUser = false
    /** Piste audio retenue par le choix automatique, pour ce flux. */
    private var autoAudioKey = ""
    /**
     * L'attente de départ a déjà eu lieu pour ce titre : une reconnexion ne la
     * refait pas, sinon chaque tentative ajoute jusqu'à 15 s d'attente.
     */
    private var startLeadDone = false
    /**
     * Film/série : octets à précharger dans le cache disque avant la première
     * image (0 quand le préchargement n'est pas en cours).
     */
    @Volatile
    private var startLeadBytesTarget = 0L
    /** Bilan de session : nombre de relances et instant du dernier bilan. */
    private var reconnectTotal = 0
    private var summaryAt = 0L
    /** Tampon local relancé une fois avant la bascule en lecture directe. */
    private var dvrRetryDone = false
    /** Définition la plus légère déjà choisie pour ce flux (mode soirée). */
    private var lightTrackApplied = false

    /** Bascule automatique de source : 3 essais maximum par lecture. */
    private var failoverAttempts = 0
    /** Tentatives espacées faites après l'épuisement des relances rapprochées. */
    private var slowRetries = 0
    /** Adresse dont la copie en cache a déjà été jetée après une erreur 416. */
    private var rangeResetUrl = ""
    /** Le débit a déjà été testé pour ce lancement (évite une mesure en boucle). */
    private var speedProbed = false
    /** Reprise après rallumage de l'écran/HDMI. */
    private var screenWasPlaying = false
    /** Hôtes déjà signalés comme instables, pour ne pas répéter l'alerte. */
    private val warnedHosts = HashSet<String>()
    private var appliedSubtitleLang = ""
    private var pipReceiver: BroadcastReceiver? = null
    /** Dialogue « Retard au départ » ouvert, à fermer si l'activité se met en pause. */
    private var retardDialog: AlertDialog? = null
    private var bufferDialog: AlertDialog? = null

    /** Sélecteur de sous-titre externe (.srt depuis Download ou une clé USB). */
    private val subtitlePicker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) attachExternalSubtitle(uri)
    }

    private lateinit var drawerAdapter: ChannelAdapter
    private val resizeModes = intArrayOf(
        AspectRatioFrameLayout.RESIZE_MODE_FIT,
        AspectRatioFrameLayout.RESIZE_MODE_ZOOM,
        AspectRatioFrameLayout.RESIZE_MODE_FILL,
        AspectRatioFrameLayout.RESIZE_MODE_FIXED_WIDTH
    )
    private val resizeLabels = arrayOf("Ajusté", "Zoom", "Remplir", "Étiré (4:3)")
    private var resizeIndex = 0

    private val ticker = object : Runnable {
        override fun run() {
            binding.clock.text = formatClock(System.currentTimeMillis())
            if (directMode) {
                // Position saine la plus avancée : elle sert de point de reprise
                // après une coupure, même si le lecteur retombe à 0 sur erreur.
                val exo = player
                if (exo != null && exo.playbackState == Player.STATE_READY && exo.isPlaying) {
                    lastGoodPosition = maxOf(lastGoodPosition, exo.currentPosition)
                }
                updateDirectProgress()
                maybePrefetchNext()
                updateQuickLabels()
            }
            updateProgramInfo()
            updateMediaInfo()
            updateNetworkBadge()
            updateRecordButton()
            if (quickVisible) updateQuickLabels()
            // Attente de préchargement : barre de réserve, et garde-fou qui met
            // la lecture en pause plutôt que de laisser l'image se figer.
            player?.let { exo ->
                startLead(exo)
                updatePreloadUi(exo)
                updatePopcorn(exo)
                // Réglages du contrôleur de tampon : pause et avance disque.
                continuousLoad?.let { load ->
                    load.isPaused = !exo.isPlaying && exo.playWhenReady
                    load.contiguousDiskMs = if (PopcornProxy.isRunning())
                        PopcornProxy.cachedAheadSeconds() * 1000L else 0L
                }
                bufferSafety(exo)
                trackBufferGrowth(exo)
                playbackSession?.updatePosition(exo.currentPosition)
                playbackSession?.updateState(exo.playbackState)
            }
            // Toutes les 30 s : position, réserve et débit réels, pour dater
            // précisément une coupure dans le journal. L'écriture du journal est
            // faite sur un fil à part, elle ne gêne pas la lecture.
            val nowStream = System.currentTimeMillis()
            if (nowStream - lastStreamLog >= 30_000L) {
                lastStreamLog = nowStream
                logStreamHealth()
            }
            // Toutes les 5 minutes : une ligne de bilan facile à comparer.
            if (nowStream - summaryAt >= 300_000L) {
                summaryAt = nowStream
                logSessionSummary()
            }
            handler.postDelayed(this, 1000L)
        }
    }

    private val hideOverlayRunnable = Runnable {
        val focused = if (quickVisible) isQuickFocused() else isOverlayButtonFocused()
        if (!focused) hideMenus()
    }

    private val hideZapRunnable = Runnable {
        binding.zapBadge.visibility = View.GONE
    }

    private val sleepRunnable = Runnable {
        player?.pause()
        Toast.makeText(this, "Minuteur : mise en veille", Toast.LENGTH_LONG).show()
        finish()
    }

    private val numberAction = Runnable {
        val target = numberBuffer.toIntOrNull()
        val typed = numberBuffer
        numberBuffer = ""
        binding.zapBadge.visibility = View.GONE
        if (target == null) return@Runnable
        val position = list.indexOfFirst { it.number == target }
        if (position >= 0) {
            tune(position)
        } else {
            Toast.makeText(this, "Chaîne $typed introuvable", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        playerOpenedAt = System.currentTimeMillis()
        binding = ActivityPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        networkMonitor = NetworkMonitor(playbackEngine)

        resizeIndex = repo.store.resizeMode.coerceIn(0, resizeModes.size - 1)
        binding.playerView.resizeMode = resizeModes[resizeIndex]

        // Un film ou un épisode profite du cache disque ; le direct n'y touche pas.
        val directUrl = intent.getStringExtra(EXTRA_URL)
        val downloadId = intent.getStringExtra(EXTRA_VOD_ID).orEmpty()
        val cacheable = !directUrl.isNullOrBlank() &&
            (repo.store.vodCache || directUrl.startsWith("popcorn://"))
        val downloaded = !directUrl.isNullOrBlank() &&
            (OfflineDownloads.isDownloaded(this, downloadId) ||
                OfflineDownloads.isDownloadedAny(this, downloadId))
        cacheablePlayback = cacheable
        downloadedPlayback = downloaded
        setupPlayer(cacheable, downloaded, !directUrl.isNullOrBlank())
        watchNetwork()
        setupDrawer()
        setupOverlayButtons()
        setupQuickMenu()
        setupSeekBar()
        registerPlayerReceiver()

        nextUrl = intent.getStringExtra(EXTRA_NEXT_URL).orEmpty()
        nextTitle = intent.getStringExtra(EXTRA_NEXT_TITLE).orEmpty()
        nextCmd = intent.getStringExtra(EXTRA_NEXT_CMD).orEmpty()
        nextNumber = intent.getIntExtra(EXTRA_NEXT_NUMBER, 0)
        nextId = intent.getStringExtra(EXTRA_NEXT_ID).orEmpty()

        if (!directUrl.isNullOrBlank()) {
            directMode = true
            vodId = intent.getStringExtra(EXTRA_VOD_ID).orEmpty()
            vodPoster = intent.getStringExtra(EXTRA_POSTER).orEmpty()
            episodeCmd = intent.getStringExtra(EXTRA_EPISODE_CMD).orEmpty()
            episodeNumber = intent.getIntExtra(EXTRA_EPISODE_NUMBER, 0)
            seriesId = intent.getStringExtra(EXTRA_SERIES_ID).orEmpty()
            pendingSeek = intent.getLongExtra(EXTRA_START_MS, 0L).coerceAtLeast(0L)
            lastGoodPosition = pendingSeek
            enterDirectMode(intent.getStringExtra(EXTRA_TITLE).orEmpty())
            requestStart(directUrl)
        } else {
            val channelId = intent.getStringExtra(EXTRA_CHANNEL_ID)
            listKey = intent.getStringExtra(EXTRA_LIST_KEY) ?: "all"
            list = repo.channelsFor(listKey).ifEmpty { repo.visibleChannels() }
            if (channelId == null || list.isEmpty()) {
                Toast.makeText(this, "Chaîne indisponible", Toast.LENGTH_SHORT).show()
                finish()
                return
            }
            // La liste demandée peut ne pas contenir la chaîne (vignette d'accueil,
            // favoris…) : on retombe sur toutes les chaînes au lieu de jouer la première.
            if (list.none { it.id == channelId } && repo.visibleChannels().isNotEmpty()) {
                list = repo.visibleChannels()
                listKey = "all"
            }
            index = list.indexOfFirst { it.id == channelId }.coerceAtLeast(0)
            tune(index, showZap = true)
        }

        // Chien de garde anti-gel + sauvegarde périodique de position (films/séries).
        handler.postDelayed(stallWatchdog, WATCH_MS)
        if (directMode) handler.postDelayed(savePositionRunnable, POSITION_SAVE_MS)
        // Renouvellement proactif de la session Stalker pour les films.
        if (directMode) handler.postDelayed(proactiveRenew, 90_000L)

        binding.root.requestFocus()
        // Toucher, comme YouTube : un appui affiche ou masque les commandes ;
        // un double appui à gauche ou à droite recule ou avance de 10 s.
        val gestures = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            // onSingleTapConfirmed n'arrive qu'une fois le délai de double appui
            // écoulé : le premier appui d'un double appui n'affiche donc plus le
            // menu avant le saut.
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (directMode) toggleOverlay() else toggleQuick()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (!directMode) return false
                val leftSide = e.x < binding.root.width / 2f
                val step = repo.store.skipSec.coerceIn(3, 120) * 1000L
                seekBy(if (leftSide) -step else step)
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                showOverlay()
            }
        })
        binding.root.setOnTouchListener { _, event -> gestures.onTouchEvent(event) }
        // Aucun menu au démarrage : ils n'apparaissent qu'après OK (menus rapides)
        // ou un appui long (toutes les options).
    }

    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null
    private var wakeLock: android.os.PowerManager.WakeLock? = null
    private var pauseBufferActive = false
    private var bitrateAdviceShown = false
    private var lowBitrateSinceMs = 0L

    private fun acquireStreamLocks() {
        runCatching {
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager
                @Suppress("DEPRECATION")
                val mode = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                    android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm?.createWifiLock(mode, "NovaTV:StreamWifi")?.apply {
                    setReferenceCounted(false)
                }
            }
            if (wifiLock?.isHeld != true) wifiLock?.acquire()
        }
        runCatching {
            if (wakeLock == null) {
                val pm = applicationContext.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
                wakeLock = pm?.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "NovaTV:StreamCpu")?.apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld != true) wakeLock?.acquire(4L * 60L * 60L * 1000L)
        }
    }

    private fun releaseStreamLocks() {
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
    }

    override fun onPause() {
        super.onPause()
        playbackActive = false
        releaseStreamLocks()
        pauseBufferActive = false
        retardDialog?.dismiss()
        retardDialog = null
        bufferDialog?.dismiss()
        bufferDialog = null
        handler.removeCallbacks(ticker)
        handler.removeCallbacks(savePositionRunnable)
        handler.removeCallbacks(stallWatchdog)
        saveVodPosition()
        // En PiP l'activité est mise en pause mais la vidéo doit continuer.
        if (!pipMode && !isInPictureInPictureMode) player?.pause()
        commitWatchTime()
    }

    override fun onResume() {
        super.onResume()
        playbackActive = true
        acquireStreamLocks()
        handler.post(ticker)
        handler.postDelayed(stallWatchdog, WATCH_MS)
        if (directMode) handler.postDelayed(savePositionRunnable, POSITION_SAVE_MS)
        player?.play()
        updateRecordButton()
        startWatchTimer()
        applyVideoFrameRate()
    }

    override fun finish() {
        // Renvoie le bouquet de la chaîne regardée : l'écran TV réaffiche ce bouquet.
        val group = current?.group.orEmpty()
        if (group.isNotBlank()) {
            setResult(RESULT_OK, Intent().putExtra(EXTRA_PLAYED_GROUP, group))
        }
        super.finish()
    }

    override fun onDestroy() {
        playbackActive = false
        releaseStreamLocks()
        pauseBufferActive = false
        logSessionSummary()
        handler.removeCallbacksAndMessages(null)
        networkCallback?.let { callback ->
            runCatching {
                (getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager)
                    ?.unregisterNetworkCallback(callback)
            }
        }
        networkCallback = null
        pipReceiver?.let { receiver -> runCatching { unregisterReceiver(receiver) } }
        pipReceiver = null
        saveVodPosition()
        commitWatchTime()
        LiveDvr.stop()
        handler.removeCallbacks(evalRunnable); player?.release()
        player = null
        PopcornProxy.stop()
        super.onDestroy()
    }

    private fun startWatchTimer() {
        val channel = current ?: return
        if (watchChannelId != channel.id) {
            watchChannelId = channel.id
            watchStart = System.currentTimeMillis()
        }
    }

    private fun commitWatchTime() {
        val id = watchChannelId ?: return
        if (watchStart <= 0L) return
        repo.store.addWatchTime(id, System.currentTimeMillis() - watchStart)
        watchStart = 0L
    }

    private fun setupPlayer(
        cacheable: Boolean = false,
        downloaded: Boolean = false,
        isVod: Boolean = false
    ) {
        isVodPlayback = isVod
        refillHold = false
        refillCooldownUntil = 0L
        refillStillSince = 0L
        windowAheadMax = 0L
        guardDisabled = false
        shortWindow = false
        shortWindowLogged = false
        firstFrameAt = 0L
        // Une seule source de vérité pour la réserve : tout ce qui suit lit
        // `plan` au lieu de recalculer.
        val plan = reservePlan()
        if (plan.memoryLimited) {
            TimingLog.log(
                "lecture: réserve limitée à ${plan.appliedSec}s par le budget mémoire" +
                    " (${plan.budgetBytes / (1024 * 1024)} Mo, tas=${Runtime.getRuntime().maxMemory() / (1024 * 1024)} Mo)"
            )
        }
        // Priorité Continuité : on attend d'avoir de la réserve avant de repartir,
        // ce qui évite les micro-coupures. Priorité Direct : on redémarre au plus
        // vite, quitte à repasser par un court temps de chargement.
        val lowLatency = repo.store.livePriority == "low"
        // Tampon adaptatif selon le type de contenu (guide technique §3) :
        // Live TV : départ 3-6 s, cible 15-25 s, max 25-35 s, rebuffer 2-4 s.
        // Films/séries : départ 8-15 s, cible 25-45 s, max 45-60 s, rebuffer 5-10 s.
        // On borne par la réserve configurée (appliquée au tampon DVR) et par la
        // mémoire disponible, pour ne pas gonfler ExoPlayer au-delà du guide.
        // Profils de tampon issus des contrôleurs Live/VOD (spec §8/§9) : on
        // applique les valeurs du contrôleur correspondant au type de média au
        // DefaultLoadControl à la création du lecteur.
        val controllerMinSec = if (isVod) vodController.minBufferSec else liveController.minBufferSec
        val controllerMaxSec = if (isVod) vodController.maxBufferSec else liveController.maxBufferSec
        val controllerStartupSec = if (isVod) vodController.startupBufferSec else liveController.startupBufferSec
        val controllerRebufferSec = if (isVod) vodController.rebufferStartupSec else liveController.rebufferStartupSec
        val controllerMinMs = controllerMinSec * 1000
        val controllerMaxMs = controllerMaxSec * 1000
        val controllerStartupMs = controllerStartupSec * 1000
        val controllerRebufferMs = controllerRebufferSec * 1000
        val reserveMs = plan.appliedSec * 1000
        val targetMs = minOf(controllerMaxMs, reserveMs).coerceAtLeast(controllerMinMs)
        val maxMs = minOf(controllerMaxMs, reserveMs * 2).coerceAtLeast(targetMs)
        val maxBytes = minOf(
            maxMs / 1000 * BYTES_PER_SECOND,
            plan.budgetBytes
        ).coerceAtLeast(4 * 1024 * 1024)
        // Contrôleur de tampon du guide : même réglages, plus trois règles
        // (pré-tamponnage jamais bloqué, pause VOD qui continue de remplir,
        // relance avant le minimum en direct).
        val loadControl = ContinuousLoadControl.create(
            minBufferMs = if (lowLatency) minOf(controllerMinMs, if (isVod) 12_000 else 8_000) else controllerMinMs,
            maxBufferMs = if (lowLatency) minOf(targetMs, if (isVod) 30_000 else 25_000) else maxMs,
            bufferForPlaybackMs = controllerStartupMs,
            bufferForPlaybackAfterRebufferMs = controllerRebufferMs,
            targetBufferBytes = maxBytes.toInt(),
            backBufferMs = if (repo.store.lowEndMode) 5_000 else 20_000,
            isLiveStream = !isVod
        )
        continuousLoad = loadControl
        val tracks = DefaultTrackSelector(this)
        trackSelector = tracks
        val (maxWidth, maxHeight) = when (repo.store.videoQuality) {
            Store.QUALITY_1080P -> 1920 to 1080
            Store.QUALITY_720P -> 1280 to 720
            Store.QUALITY_480P -> 854 to 480
            else -> 0 to 0
        }
        // Heures chargées : plafond 720p si la qualité est automatique (origine).
        // Appareil à mémoire limitée : plafond 720p en auto pour soulager le
        // décodage et la bande passante (Mi Box S et équivalents).
        // Ne pas plafonner la qualité en automatique : un film servi dans un
        // seul flux (souvent 1080p) était exclu par le plafond 720p, ce qui
        // empêchait la lecture sur Mi Box (et le soir pour tous les appareils).
        val evening = (repo.store.eveningMode || isEveningHours()) && !repo.store.ecoMode
        val (capWidth, capHeight) = maxWidth to maxHeight
        val paramsBuilder = tracks.buildUponParameters()
        if (capWidth > 0) {
            paramsBuilder.setMaxVideoSize(capWidth, capHeight)
        }
        if (repo.store.hardwareTunneling) {
            paramsBuilder.setTunnelingEnabled(true)
        }
        if (evening && repo.store.preferHevcEvening) {
            paramsBuilder.setPreferredVideoMimeTypes(MimeTypes.VIDEO_H265, MimeTypes.VIDEO_H264)
        }
        tracks.setParameters(paramsBuilder.build())
        builtVideoMode = modeFor(current, audio = false)
        builtAudioMode = modeFor(current, audio = true)
        val renderers = AudioRenderersFactory(this, repo.store.audioPassthrough).apply {
            setEnableDecoderFallback(true)
            // Évite de jeter les premières images pendant le décodage initial en
            // rafale (tampon de 30-55 s sur la Mi Box S) : 10 s de marge.
            setAllowedVideoJoiningTimeMs(10_000L)
            forceEnableMediaCodecAsynchronousQueueing()
            setMediaCodecSelector(DecoderSelector(builtVideoMode, builtAudioMode))
        }
        val exo = ExoPlayer.Builder(this)
            .setRenderersFactory(renderers)
            .setMediaSourceFactory(
                if (downloaded) MediaHttp.offlineMediaSourceFactory(this)
                else MediaHttp.mediaSourceFactory(
                    this,
                    cacheable,
                    liveBuffer = !cacheable
                )
            )
            .setTrackSelector(tracks)
            .setLoadControl(loadControl)
            .build()
        exo.setWakeMode(C.WAKE_MODE_NETWORK)
        // Bouclier du soir : actif même en mode appareil léger (Mi Box S) ;
        // seule la RAM reste bornée. Désactivé uniquement en mode économie.
        val shieldSpeed = if (directMode) {
            eveningShield.configure(
                active = evening,
                rebufferCount = 0,
                vodMode = true
            )
        } else {
            // Direct : vitesse toujours à 1,00× (le tampon DVR absorbe les écarts).
            eveningShield.configure(
                active = evening,
                rebufferCount = 0,
                vodMode = false
            )
            EveningShield.NORMAL_SPEED
        }
        setSpeed(exo, shieldSpeed, "init")
        exo.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build(),
            true
        )
        exo.setVideoChangeFrameRateStrategy(C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF)
        binding.playerView.player = exo
        applySubtitleSize()
        // Mesure du débit réel sur les transferts média (spec §5).
        exo.addAnalyticsListener(object : AnalyticsListener {
            override fun onLoadCompleted(
                eventTime: AnalyticsListener.EventTime,
                loadEventInfo: androidx.media3.exoplayer.source.LoadEventInfo,
                mediaLoadData: androidx.media3.exoplayer.source.MediaLoadData
            ) {
                networkMonitor.recordTransfer(
                    loadEventInfo.bytesLoaded,
                    loadEventInfo.loadDurationMs,
                    0
                )
            }
            override fun onDroppedVideoFrames(
                eventTime: AnalyticsListener.EventTime,
                droppedFrames: Int,
                elapsedMs: Long
            ) {
                if (droppedFrames > 0) {
                    TimingLog.log(
                        "mediacodec: images perdues=$droppedFrames en ${elapsedMs}ms" +
                            " · pos=${(player?.currentPosition ?: 0L) / 1000}s · «$streamLabel»"
                    )
                }
            }
            override fun onVideoDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializationDurationMs: Long
            ) {
                TimingLog.log(
                    "mediacodec: décodeur vidéo=$decoderName · init=${initializationDurationMs}ms" +
                        " · «$streamLabel»"
                )
            }
            override fun onAudioDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializationDurationMs: Long
            ) {
                TimingLog.log(
                    "audio: décodeur=$decoderName · init=${initializationDurationMs}ms" +
                        " · «$streamLabel»"
                )
            }
            override fun onAudioUnderrun(
                eventTime: AnalyticsListener.EventTime,
                bufferSize: Int,
                bufferSizeMs: Long,
                elapsedSinceLastFeedMs: Long
            ) {
                TimingLog.log(
                    "audio: underrun · buffer=$bufferSize octets (${bufferSizeMs}ms)" +
                        " · depuis dernier alimentation=${elapsedSinceLastFeedMs}ms" +
                        " · pos=${(player?.currentPosition ?: 0L) / 1000}s · «$streamLabel»"
                )
            }
        })
        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                // Le chien de garde ne doit pas reconnecter pendant le buffering.
                if (state == Player.STATE_BUFFERING) stallLastMove = System.currentTimeMillis()
                // Coupure après la première image : on date son début puis sa durée.
                if (state == Player.STATE_BUFFERING && firstFrameLogged && rebufferSince == 0L) {
                    rebufferSince = System.currentTimeMillis()
                    networkMonitor.setRecentRebuffer(true)
                    // Coupure réelle : le contrôleur de tampon monte son palier
                    // de reprise (20 s, 25 s, puis 35 s de réserve).
                    continuousLoad?.onRebufferObserved()
                }
                TimingLog.log(
                    "lecture: état=${playerStateName(state)} · «$streamLabel»" +
                        " · pos=${(player?.currentPosition ?: 0L) / 1000}s" +
                        " · ${streamConfigLabel()}"
                )
                // Pendant l'attente de départ, le lecteur est « prêt » mais
                // l'image est retenue : la barre de préchargement doit rester.
                // Film/série : l'affiche reste derrière la barre de
                // progression ; elle disparaît dès la première image.
                binding.buffering.visibility =
                    if (state == Player.STATE_BUFFERING ||
                        (startLeadHold && state == Player.STATE_READY)
                    ) View.VISIBLE else View.GONE
                if (state == Player.STATE_READY) {
                    // Pas de remise à zéro ici : un retour à « prêt » sur des
                    // octets déjà en cache remettait le compteur à zéro et les
                    // refus 401 se rejouaient sans fin. Seule une lecture saine
                    // d'une minute (reconnectHealthy) remet le compteur à zéro.
                    handler.removeCallbacks(evalRunnable)
                    handler.postDelayed(evalRunnable, playbackEngine.config.evalIntervalMs)
                    binding.errorText.visibility = View.GONE
                    handler.removeCallbacks(reconnectHealthy)
                    handler.postDelayed(reconnectHealthy, 60_000L)
                    // Le passage à READY marque la fin du buffering. On ne
                    // réarme l'horloge anti-gel que si l'image avance : un
                    // aller-retour chargement/lecture sans progression ne doit
                    // pas repousser la relance à chaque fois.
                    val readyPos = player?.currentPosition ?: 0L
                    if (readyPos != stallLastPosition) {
                        stallLastPosition = readyPos
                        stallLastMove = System.currentTimeMillis()
                        stallHold = false
                    }
                    bufferingStart = 0L
                    if (rebufferSince > 0L) {
                        val pause = System.currentTimeMillis() - rebufferSince
                        rebufferSince = 0L
                        rebufferCount++
                        rebufferTotalMs += pause
                        playbackSession?.rebufferCount = rebufferCount
                        playbackSession?.rebufferTotalMs = rebufferTotalMs
                        val currentPlayer = player
                        val ahead = if (currentPlayer != null) {
                            (currentPlayer.bufferedPosition - currentPlayer.currentPosition)
                                .coerceAtLeast(0L) / 1000L
                        } else 0L
                        TimingLog.log(
                            "tampon: reprise après ${pause} ms sans image · ${rebufferCount} coupure(s)" +
                                " · total ${rebufferTotalMs / 1000}s · avance=${ahead}s · «$streamLabel»"
                        )
                    }
                }
                if (state == Player.STATE_READY && pendingSeek > 0L) {
                    val target = pendingSeek
                    pendingSeek = 0L
                    player?.seekTo(target)
                    updateDirectProgress()
                }
                // Direct : après une coupure, on revient en arrière au lieu de
                // sauter au bord du direct (le tampon déjà chargé reste utile).
                if (state == Player.STATE_READY && !directMode) {
                    if (liveRetardPending) applyLiveRetard()
                    else if (retardMeasurePending) measureRetard()
                }
                if (state == Player.STATE_ENDED &&
                    nextUrl.isBlank() && nextCmd.isBlank()
                ) {
                    if (popcornOfflinePlayback) showOfflineCacheEnd()
                    endOfflinePlayback()
                    // Direct : le serveur ferme souvent le flux au bout d'une
                    // minute. On redemande un lien tout de suite au lieu de
                    // laisser l'image figée 12 s avant la relance.
                    if (!directMode && catchupProgram == null) {
                        TimingLog.log(
                            "lecture: flux direct terminé · «$streamLabel» · relance immédiate"
                        )
                        scheduleReconnect("Flux direct terminé")
                    }
                }
                if (state == Player.STATE_ENDED &&
                    (nextUrl.isNotBlank() || nextCmd.isNotBlank())
                ) {
                    val follow = nextUrl
                    val followCmd = nextCmd
                    val followNumber = nextNumber
                    val followId = nextId
                    nextUrl = ""
                    nextCmd = ""
                    nextId = ""
                    // Nouvel épisode : la position de reprise repart de zéro.
                    lastGoodPosition = 0L
                    pendingSeek = 0L
                    authAttempts = 0
                    failoverAttempts = 0
                    val label = nextTitle
                    binding.channelName.text = label
                    lifecycleScope.launch {
                        // Le lien de l'épisode suivant n'est demandé qu'ici, au
                        // moment de le jouer : un lien résolu à l'avance serait
                        // périmé (et un appel de trop invaliderait même celui de
                        // l'épisode en cours sur ces stockages).
                        // Lien déjà résolu avant la fin (préchargement) : on
                        // enchaîne tout de suite au lieu de rappeler le portail.
                        val fresh = if (followCmd.isNotBlank() && follow.isBlank()) {
                            repo.resolveEpisode(followCmd, followNumber)
                        } else {
                            ""
                        }
                        episodeCmd = followCmd
                        episodeNumber = followNumber
                        // La position et la reprise suivent l'épisode réellement lu.
                        if (followId.isNotBlank()) {
                            vodId = followId
                            if (seriesId.isNotBlank()) {
                                repo.store.setLastEpisode(seriesId, followId)
                            }
                        }
                        // Nouveau titre : l'attente de départ de 40 s s'applique.
                        startLeadDone = false
                        playUrl(fresh.ifBlank { follow })
                        Toast.makeText(this@PlayerActivity, "Épisode suivant", Toast.LENGTH_SHORT)
                            .show()
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                startLeadHold = false
                // La relance du même titre ne refait pas l'attente de départ.
                startLeadDone = true
                // Lecture hors-ligne du cache : message clair, jamais de repli réseau.
                if (popcornOfflinePlayback) {
                    showOfflineCacheEnd()
                    return
                }
                // Cache Popcorn muet ou en erreur : on repasse sur l'adresse
                // d'origine au lieu d'afficher une erreur. Pas de repli sur une
                // erreur survenue dans les 2 premières secondes : la session
                // vient de démarrer et un simple hoquet ne doit pas jeter le cache.
                val justStarted = System.currentTimeMillis() - playStartedAt < 2_000L
                if (!popcornFallbackDone && !justStarted && popcornSourceUrl.isNotBlank() &&
                    PopcornProxy.isRunning() && !popcornRecovering
                ) {
                    val popStatus = httpStatus(error)
                    val exoPlayer = player ?: return
                    if (isPopcornAuthExpired(popStatus) && popcornAuthRetries < 2) {
                        recoverPopcornAuth(exoPlayer)
                        return
                    }
                    fallbackFromPopcorn(
                        exoPlayer,
                        if (popStatus > 0) "erreur lecteur HTTP $popStatus" else "erreur lecteur"
                    )
                    return
                }
                // Échec du tampon DVR local : on repasse en lecture directe.
                if (dvrLocalUrl.isNotBlank()) {
                    val src = dvrSourceUrl
                    LiveDvr.stop()
                    if (src.isNotBlank()) dvrFailedUrls.add(src)
                    dvrSourceUrl = ""
                    dvrLocalUrl = ""
                    dvrBufferingStart = 0L
                dvrDelaySec = 0
                    binding.bufferingImage.visibility = View.GONE
                    if (src.isNotBlank()) {
                        handler.post { playUrl(src) }
                        return
                    }
                }
                val status = httpStatus(error)
                val (errHost, _) = httpInfo(error)
                TimingLog.log(
                    "lecture: ERREUR «$streamLabel» · ${error.errorCodeName}" +
                        (if (status > 0) " · HTTP $status" else "") +
                        (if (errHost.isNotBlank()) " · hôte=$errHost" else "") +
                        " · ${error.cause?.javaClass?.simpleName ?: "?"}" +
                        (error.cause?.message?.take(160)?.let { " · $it" } ?: "") +
                        " · pos=${(player?.currentPosition ?: 0L) / 1000}s" +
                        " · ${streamConfigLabel()}"
                )
                lastErrorCategory = playbackEngine.onError(status, error.cause)
                // 416 : la copie en cache ne correspond plus au fichier servi.
                if (status == 416 && recoverCacheRange()) return
                if (retryThroughPortal(status)) return
                if (quickSameUrlRetry(status)) return
                if (autoFailover(status)) return
                binding.buffering.visibility = View.GONE
                val (host, _) = httpInfo(error)
                val reason = buildString {
                    append("Lecture impossible\n")
                    append(error.errorCodeName)
                    if (status > 0) append(" · HTTP $status — ${httpMeaning(status)}")
                    if (host.isNotBlank()) append("\nHôte : $host")
                }
                binding.errorText.text = reason
                binding.errorText.visibility = View.VISIBLE
                // Erreur permanente (4xx hors 408/429) : pas de relance en boucle.
                val permanent = status in setOf(400, 404, 410, 416, 451) ||
                    (status in 400..499 && status !in setOf(408, 429))
                if (!permanent) scheduleReconnect(reason)
            }

            override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
                selectAutoAudio()
                updateVideoFrameRate()
                applyPreferredSubtitle()
                applyEveningLightTrack(tracks)
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                updatePipActions()
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int
            ) {
                if (reason != Player.DISCONTINUITY_REASON_SEEK) return
                if (!directMode || !PopcornProxy.isRunning() || popcornRecovering) return
                if (repo.store.sourceMode != Store.MODE_STALKER) return
                val jumpMs = abs(newPosition.positionMs - oldPosition.positionMs)
                val ageMs = System.currentTimeMillis() - popcornUrlIssuedAtMs
                if (jumpMs < 60_000L || ageMs < 180_000L || popcornAuthRetries >= 2) return
                val exoRef = player ?: return
                lifecycleScope.launch(Dispatchers.IO) {
                    val expired = PopcornProxy.probeAuthExpired()
                    if (expired) {
                        withContext(Dispatchers.Main) {
                            if (!popcornRecovering && popcornAuthRetries < 2) {
                                TimingLog.log("popcorn: lien expiré détecté après seek -> renouvellement proactif")
                                recoverPopcornAuth(exoRef)
                            }
                        }
                    }
                }
            }

            override fun onRenderedFirstFrame() {
                applyVideoFrameRate()
                // L'affiche disparaît dès la première image, avant toute capture.
                binding.bufferingImage.visibility = View.GONE
                // Capture de la première image réellement décodée, pour l'utiliser
                // comme image figée lors des prochains préchargements.
                captureRenderedFrame()
                // Fin du préchargement du direct : on cache l'image figée.
                dvrBufferingStart = 0L
                dvrDelaySec = 0
                // L'image arrive : l'horloge anti-gel repart de zéro. Sans cela,
                // l'attente du tampon (10 à 40 s) compte comme un gel et la
                // lecture est relancée juste après la première image.
                stallLastPosition = player?.currentPosition ?: 0L
                stallLastMove = System.currentTimeMillis()
                stallHold = false
                if (firstFrameAt == 0L) firstFrameAt = System.currentTimeMillis()
                if (!firstFrameLogged && playStartedAt > 0L) {
                    firstFrameLogged = true
                    startLeadDone = true
                    val now = System.currentTimeMillis()
                    val video = player?.videoFormat
                    val fromLaunch = TimingLog.sinceLaunch()
                    TimingLog.log(
                        "lecture: première image après ${now - playStartedAt} ms" +
                            " · écran ouvert depuis ${now - playerOpenedAt} ms" +
                            (if (fromLaunch > 0L) " · application lancée depuis ${fromLaunch / 1000}s" else "") +
                            " · «$streamLabel»" +
                            if (video != null && video.width > 0) " · ${video.width}×${video.height}" else ""
                    )
                }
            }
        })
        exo.addAnalyticsListener(object : AnalyticsListener {
            override fun onBandwidthEstimate(
                eventTime: AnalyticsListener.EventTime,
                totalLoadTimeMs: Int,
                totalBytesLoaded: Long,
                bitrateEstimate: Long
            ) {
                if (bitrateEstimate > 0L) estimatedBitsPerSec = bitrateEstimate
            }
        })
        player = exo
    }

    /** Taille des sous-titres choisie dans « Pistes » (petit, normal, grand). */
    private fun applySubtitleSize() {
        val sp = when (repo.store.subtitleSize) {
            0 -> 15f
            2 -> 27f
            else -> 20f
        }
        runCatching {
            binding.playerView.subtitleView?.setFixedTextSize(
                TypedValue.COMPLEX_UNIT_SP,
                sp
            )
        }
    }

    /** Réapplique la langue de sous-titres mémorisée quand les pistes arrivent. */
    private fun applyPreferredSubtitle() {
        val lang = repo.store.subtitleLang
        if (lang.isBlank() || !subtitlesEnabled) return
        val exo = player ?: return
        if (appliedSubtitleLang == lang) return
        val group = exo.currentTracks.groups.firstOrNull { candidate ->
            candidate.type == C.TRACK_TYPE_TEXT &&
                (0 until candidate.length).any { index ->
                    candidate.isTrackSupported(index) &&
                        candidate.getTrackFormat(index).language?.startsWith(lang) == true
                }
        } ?: return
        val index = (0 until group.length).first { candidate ->
            group.isTrackSupported(candidate) &&
                group.getTrackFormat(candidate).language?.startsWith(lang) == true
        }
        appliedSubtitleLang = lang
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, index))
            .build()
    }

    /**
     * Coupure : relance automatique avec un délai qui s'allonge (2, 4, 8, 16 puis
     * 30 s), dans la limite choisie. Le message affiché compte les tentatives ;
     * sans relance possible, il reste à l'écran au lieu de laisser un écran noir.
     */
    private fun scheduleReconnect(reason: String) {
        // Un titre téléchargé se lit sans réseau : pas de relance portail.
        if (OfflineDownloads.isDownloaded(this, vodId)) return
        markLiveCut()
        handler.removeCallbacks(reconnectHealthy)
        val store = repo.store
        if (!store.reconnectAuto || currentUrl.isBlank()) return
        if (reconnectInFlight) return
        reconnectTotal++
        val host = runCatching { URL(currentUrl).host.orEmpty() }.getOrDefault("")
        val now = System.currentTimeMillis()
        val suspendedUntil = hostSuspendedUntil[host] ?: 0L
        if (host.isNotBlank() && now < suspendedUntil) {
            binding.errorText.text = "Serveur temporairement suspendu\nNouvelle tentative dans ${(suspendedUntil - now) / 1000} s"
            binding.buffering.visibility = View.VISIBLE
            handler.removeCallbacks(reconnectNow)
            handler.postDelayed(reconnectNow, suspendedUntil - now)
            return
        }
        // Mode heures chargées (18 h–00 h) : tentatives accrues (pas de plafond)
        // et délai maximal doublé.
        val evening = isEveningHours()
        val limit = if (evening) 0 else store.reconnectAttempts
        if (limit > 0 && reconnectAttempts >= limit) {
            // Relances rapprochées épuisées : on passe en attente espacée au lieu
            // d'abandonner. La lecture reprend seule quand le serveur revient,
            // puis la relance s'arrête après un nombre borné d'essais.
            if (slowRetries >= SLOW_RETRY_MAX) {
                binding.errorText.text = "$reason\nRelances épuisées ($limit) · changez de chaîne"
                binding.buffering.visibility = View.GONE
                return
            }
            slowRetries++
            TimingLog.log(
                "lecture: relances rapprochées épuisées · attente espacée" +
                    " $slowRetries/$SLOW_RETRY_MAX dans ${SLOW_RETRY_DELAY_MS / 1000} s" +
                    " · raison=$reason · «$streamLabel»"
            )
            binding.errorText.text =
                "Connexion interrompue\nReconnexion au serveur dans ${SLOW_RETRY_DELAY_MS / 1000} s"
            binding.buffering.visibility = View.VISIBLE
            handler.removeCallbacks(reconnectNow)
            handler.postDelayed(reconnectNow, SLOW_RETRY_DELAY_MS)
            return
        }
        // Moteur de récupération : ne relance pas pour les catégories non récupérables.
        val nextAttempt = reconnectAttempts + 1
        if (!playbackEngine.recovery.shouldRetry(lastErrorCategory, nextAttempt)) {
            binding.errorText.text = "$reason\nRelance non applicable (${lastErrorCategory.name})"
            binding.buffering.visibility = View.GONE
            return
        }
        reconnectAttempts = nextAttempt
        playbackSession?.recoveryAttempts = reconnectAttempts
        if (host.isNotBlank()) {
            val fails = (hostFailureCount[host] ?: 0) + 1
            hostFailureCount[host] = fails
            if (fails >= 5) {
                hostSuspendedUntil[host] = System.currentTimeMillis() + 60_000L
                hostFailureCount[host] = 0
                TimingLog.log("lecture: circuit breaker · $host suspendu 60 s")
            }
        }
        val maxDelay = if (isEveningHours()) 60_000L else 30_000L
        // Délai issu du moteur de récupération (classifié), conservé dans les bornes existantes.
        val baseDelay = playbackEngine.recovery.nextRetryDelayMs(reconnectAttempts, isEveningHours())
        val delayMs = baseDelay.coerceAtMost(maxDelay + playbackEngine.config.retryJitterMs)
        val total = if (limit > 0) "$reconnectAttempts/$limit" else "$reconnectAttempts"
        TimingLog.log(
            "lecture: relance $total dans ${delayMs / 1000} s · raison=$reason" +
                " · «$streamLabel» · ${streamConfigLabel()}"
        )
        binding.errorText.text =
            "Connexion interrompue\nReconnexion au serveur · tentative $total dans ${delayMs / 1000} s"
        binding.buffering.visibility = View.VISIBLE
        handler.removeCallbacks(reconnectNow)
        handler.postDelayed(reconnectNow, delayMs)
    }

    /**
     * Refus de lecture (401/403/405) : un lien d'épisode est à usage limité, on en
     * redemande donc un frais, puis on change de jeu d'en-têtes si le stockage
     * tient à un cookie/agent particulier. Renvoie true si une tentative est partie.
     */
    private fun retryThroughPortal(status: Int): Boolean {
        // Hors-ligne : inutile (et impossible) de redemander un lien au portail.
        if (OfflineDownloads.isDownloaded(this, vodId)) return false
        val denied = status == 401 || status == 403 || status == 405
        if (!denied || repo.store.sourceMode != Store.MODE_STALKER) return false
        if (authAttempts >= 3) return false
        authAttempts++
        markLiveCut()
        val attempt = authAttempts
        val host = runCatching { URL(currentUrl).host }.getOrNull()
        if (directMode) pendingSeek = reconnectPosition()
        binding.errorText.visibility = View.GONE
        binding.buffering.visibility = View.VISIBLE
        Toast.makeText(this, R.string.portal_retry, Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            if (attempt > 1) repo.nextMediaMode(host)
            if (attempt == 1 || attempt == 3) repo.renewStalkerSession()
            // Lien frais joué sans vérification : la vérification consommerait le
            // temps de validité du lien. L'essai 2 tente la variante sans `series`,
            // que certains middlewares attendent pour un épisode.
            val channel = current
            // Un film n'accepte pas le paramètre `series` : il se redemande
            // sans ce paramètre, sinon le stockage refuse le lien (401).
            val film = directMode && episodeNumber <= 0
            val fresh = when {
                episodeNumber > 0 -> repo.resolveEpisode(
                    episodeCmd,
                    episodeNumber,
                    verify = false,
                    plain = attempt == 2
                )
                film -> if (episodeCmd.isNotBlank()) repo.resolveVod(episodeCmd)
                    else repo.resolveVodById(vodId)
                channel != null -> repo.streamUrl(channel)
                else -> ""
            }
            if (fresh.isBlank() && film) {
                // Pas de cmd exploitable : le refus vient du jeu d'en-têtes.
                repo.nextMediaMode(host)
            }
            val usable = if (fresh.isNotBlank() && isReservedUrl(fresh)) {
                TimingLog.log("lecture: lien frais réservé ignoré · ${fresh.take(60)}")
                ""
            } else fresh
            TimingLog.log(
                "lecture: lien frais " +
                    (if (usable.isNotBlank()) "obtenu" else "indisponible") +
                    " (essai $attempt) · «$streamLabel»"
            )
            if (usable.isBlank() && attempt >= 2) {
                // Deux liens frais invalides de suite : on arrête au lieu de
                // rejouer une adresse morte en boucle.
                binding.buffering.visibility = View.GONE
                binding.errorText.text =
                    "Flux indisponible\nLe portail n'a pas donné de lien valide.\nRessayez plus tard ou changez de source."
                binding.errorText.visibility = View.VISIBLE
                TimingLog.log(
                    "lecture: lien frais indisponible · arrêt des essais ($attempt) · «$streamLabel»"
                )
                return@launch
            }
            playUrl(usable.ifBlank { currentUrl }, resume = directMode)
        }
        return true
    }

    /** Hôte du flux qui a échoué et code HTTP associé, pour diagnostic. */
    private fun httpInfo(error: PlaybackException): Pair<String, Int> {
        var host = ""
        var code = httpStatus(error)
        val cause = error.cause
        if (cause is HttpDataSource.InvalidResponseCodeException) {
            host = cause.dataSpec.uri.host.orEmpty()
            if (code == 0) code = cause.responseCode
        }
        if (host.isBlank()) {
            host = player?.currentMediaItem?.localConfiguration?.uri?.host.orEmpty()
        }
        return host to code
    }

    /** Code HTTP réel de l'erreur de lecture, pour diagnostiquer un refus du portail. */

    private fun httpStatus(error: Throwable): Int {
        var cause: Throwable? = error
        var depth = 0
        while (cause != null && depth < 10) {
            if (cause is HttpDataSource.InvalidResponseCodeException) return cause.responseCode
            cause = cause.cause
            depth++
        }
        return 0
    }

    /**
     * Bandeau technique du lecteur : résolution, débit vidéo, canaux et débit audio.
     * Les valeurs viennent du flux réellement lu (débit estimé si le conteneur
     * n'annonce pas de débit, cas fréquent en direct).
     */
    private fun updateMediaInfo() {
        val exo = player ?: return
        val video = exo.videoFormat
        val audio = exo.audioFormat
        val parts = ArrayList<String>(4)
        if (video != null && video.width > 0 && video.height > 0) {
            parts.add("${video.width}×${video.height}")
        }
        val videoBitrate = video?.bitrate?.takeIf { it > 0 }?.toLong() ?: estimatedBitsPerSec
        if (videoBitrate > 0L) parts.add(formatBitrate(videoBitrate))
        if (audio != null) {
            audioLabel(audio.channelCount).takeIf { it.isNotBlank() }?.let { parts.add(it) }
            if (audio.bitrate > 0) parts.add(formatBitrate(audio.bitrate.toLong()))
        }
        binding.mediaInfo.text = parts.joinToString("  ·  ")
        binding.mediaInfo.visibility = if (parts.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun formatBitrate(bitsPerSec: Long): String =
        if (bitsPerSec >= 1_000_000L) {
            String.format(Locale.FRANCE, "%.2f Mb/s", bitsPerSec / 1_000_000.0)
        } else {
            "${bitsPerSec / 1000L} kb/s"
        }

    private fun audioLabel(channels: Int): String = when (channels) {
        0 -> ""
        1 -> "Mono"
        2 -> "Stéréo"
        6 -> "5.1"
        8 -> "7.1"
        else -> "$channels canaux"
    }

    /** Lit la frequence d'images du flux video et l'applique a la surface. */
    private fun updateVideoFrameRate() {
        val rate = player?.videoFormat?.frameRate ?: 0f
        if (rate > 0f) videoFrameRate = rate
        applyVideoFrameRate()
    }

    /**
     * Demande au compositeur/HDMI la frequence d'images du flux (Surface.setFrameRate,
     * API 30+). Si le reglage est desactive, on revient au mode par defaut (0 Hz).
     */
    private fun applyVideoFrameRate() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val surface = (binding.playerView.videoSurfaceView as? SurfaceView)?.holder?.surface ?: return
        if (!surface.isValid) return
        val target = if (repo.store.autoFrameRate) videoFrameRate else 0f
        if (target == appliedFrameRate) return
        appliedFrameRate = target
        surface.setFrameRate(target, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT)
    }

    /**
     * Choix automatique de la piste audio (guide anti-coupure : DTS → AAC).
     *
     * Une piste DTS, TrueHD ou E-AC3 reste souvent muette sur un téléviseur ou
     * une box. On préfère donc une piste que l'appareil décode simplement
     * (AAC, MP3, Opus, FLAC). À codec égal, la piste française, puis celle qui
     * a le plus de canaux, gagne. Un choix fait à la main dans « Pistes »
     * n'est jamais remplacé.
     */
    private fun selectAutoAudio() {
        if (audioPickedByUser) return
        val exo = player ?: return
        val groups = exo.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        if (groups.isEmpty()) return
        var bestGroup: androidx.media3.common.Tracks.Group? = null
        var bestIndex = -1
        var bestScore = Int.MIN_VALUE
        var bestLabel = ""
        var bestKey = ""
        val preferStereoForBox = (repo.store.lowRamDevice || isEveningHours()) && !repo.store.audioPassthrough
        val channelWeight = when {
            repo.store.selectSurround && !preferStereoForBox -> 20
            preferStereoForBox -> 0
            else -> 2
        }
        for (group in groups) {
            for (index in 0 until group.length) {
                if (!group.isTrackSupported(index)) continue
                val format = group.getTrackFormat(index)
                val mime = format.sampleMimeType.orEmpty().lowercase(java.util.Locale.ROOT)
                val easy = mime.contains("aac") || mime.contains("mp4a") ||
                    mime.contains("mpeg") || mime.contains("opus") ||
                    mime.contains("vorbis") || mime.contains("flac")
                val hard = mime.contains("dts") || mime.contains("truehd") ||
                    mime.contains("ac3") || mime.contains("eac3") || mime.contains("ac-3")
                var score = when {
                    easy -> 200
                    hard -> 0
                    else -> 100
                }
                val language = format.language.orEmpty().lowercase(java.util.Locale.ROOT)
                if (language.startsWith("fr")) score += 30
                score += format.channelCount.coerceAtMost(8) * channelWeight
                if (score > bestScore) {
                    bestScore = score
                    bestGroup = group
                    bestIndex = index
                    bestLabel = buildString {
                        append(if (easy) "codec simple" else if (hard) "codec lourd" else "codec courant")
                        if (format.channelCount > 0) append(" · ${format.channelCount} canaux")
                        if (language.isNotBlank()) append(" · $language")
                    }
                    bestKey = "${group.mediaTrackGroup.id}|$index|${format.sampleMimeType}|$language"
                }
            }
        }
        val group = bestGroup ?: return
        if (bestIndex < 0 || bestKey == autoAudioKey) return
        autoAudioKey = bestKey
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, bestIndex))
            .build()
        TimingLog.log("lecture: piste audio auto · $bestLabel · «$streamLabel»")
    }

    private fun setupDrawer() {
        drawerAdapter = ChannelAdapter(
            onClick = { row ->
                val position = list.indexOfFirst { it.id == row.channel.id }
                if (position >= 0) tune(position)
                closeDrawer()
            },
            onLongClick = { row ->
                ChannelOptions.show(
                    activity = this,
                    repo = repo,
                    channel = row.channel,
                    onWatch = {
                        val position = list.indexOfFirst { it.id == row.channel.id }
                        if (position >= 0) tune(position)
                        closeDrawer()
                    },
                    onChanged = { applyDrawerFilter(binding.drawerSearch.text?.toString().orEmpty()) }
                )
            }
        )
        binding.drawerList.layoutManager = LinearLayoutManager(this)
        binding.drawerList.adapter = drawerAdapter
        binding.drawerSearch.doAfterTextChanged { text ->
            applyDrawerFilter(text?.toString().orEmpty())
        }
    }

    private fun setupOverlayButtons() {
        binding.btnPause.setOnClickListener { togglePause() }
        binding.btnFavorite.setOnClickListener { toggleFavorite() }
        binding.btnRew.setOnClickListener { seekBy(-repo.store.skipSec * 1000L) }
        binding.btnFwd.setOnClickListener { seekBy(repo.store.skipSec * 1000L) }
        // Commandes centrales du film ou de l'épisode (façon YouTube).
        binding.btnCenterRew.setOnClickListener { seekBy(-repo.store.skipSec * 1000L) }
        binding.btnCenterFwd.setOnClickListener { seekBy(repo.store.skipSec * 1000L) }
        binding.btnCenterPlay.setOnClickListener { togglePause() }
        binding.btnChannels.setOnClickListener {
            if (drawerVisible) closeDrawer() else openDrawer()
        }
        binding.btnTracks.setOnClickListener { showTracksDialog() }
        binding.btnSource.setOnClickListener { showQualityDialog() }
        updateRetardLabel(); updateBufferLabel()
        binding.btnRetard.setOnClickListener { showRetardDialog() }
        binding.btnBuffer.setOnClickListener { showBufferDialog() }
        binding.btnFormat.setOnClickListener { cycleResizeMode() }
        binding.btnReplay.setOnClickListener { showReplayDialog() }
        binding.btnRecord.setOnClickListener { toggleRecording() }
        binding.btnGuide.setOnClickListener { openGuide() }
        binding.btnSearchPlayer.setOnClickListener {
            openDrawer()
            binding.drawerSearch.requestFocus()
        }
        binding.btnRecordings.setOnClickListener {
            startActivity(Intent(this, RecordingsActivity::class.java))
        }
        binding.btnMulti.setOnClickListener {
            startActivity(Intent(this, MultiScreenActivity::class.java))
        }
        binding.btnPip.setOnClickListener { enterPip() }
        binding.btnSleep.setOnClickListener { showSleepTimer() }
        binding.btnSubtitles.setOnClickListener { toggleSubtitles() }
        binding.btnOptions.setOnClickListener { showChannelOptions() }
        binding.btnSettingsP.setOnClickListener {
            startActivity(Intent(this, PreferencesActivity::class.java))
        }
    }

    /** Barre rapide de TiviMate : OK en lecture affiche Pause / Direct / Guide / Historique. */
    private fun setupQuickMenu() {
        binding.btnQuickPause.setOnClickListener { togglePause() }
        binding.btnQuickLive.setOnClickListener { playLive() }
        binding.btnQuickGuide.setOnClickListener {
            hideMenus()
            openGuide()
        }
        binding.btnQuickHistory.setOnClickListener {
            hideMenus()
            openDrawer(recents = true)
        }
        binding.btnQuickRetard.setOnClickListener { showRetardDialog() }
        binding.btnQuickBuffer.setOnClickListener { showBufferDialog() }
        binding.btnQuickMore.setOnClickListener {
            hideMenus()
            showOverlay()
            binding.btnOptions.requestFocus()
        }
    }

    /**
     * Barre d'avancement manipulable comme dans YouTube : on peut la faire glisser
     * au doigt pour se déplacer dans un film ou un épisode. En direct, elle ne
     * fait qu'afficher l'avancement du programme.
     */
    private fun setupSeekBar() {
        seekThumb = binding.progress.thumb
        // En direct la barre n'est qu'un indicateur : pas de curseur, pas de
        // geste, pour ne pas laisser croire qu'elle est déplaçable.
        if (!directMode) binding.progress.thumb = null
        binding.progress.setOnTouchListener { _, _ -> !directMode }
        binding.progress.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, value: Int, fromUser: Boolean) {
                if (!fromUser || !directMode) return
                // Pendant le glissement on prévisualise la position ; le saut réel
                // n'a lieu qu'au relâchement, comme dans YouTube.
                val duration = player?.duration ?: 0L
                binding.nowTime.text = if (duration > 0L) {
                    "${formatDuration(value.toLong())} / ${formatDuration(duration)}"
                } else {
                    formatDuration(value.toLong())
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar) {
                if (!directMode) return
                progressTracking = true
                handler.removeCallbacks(hideOverlayRunnable)
            }

            override fun onStopTrackingTouch(seekBar: SeekBar) {
                if (!directMode) return
                player?.seekTo(seekBar.progress.toLong())
                progressTracking = false
                scheduleHideOverlay()
            }
        })
    }

    private fun togglePause() {
        val exo = player ?: return
        if (exo.isPlaying) exo.pause() else exo.play()
        updateQuickLabels()
        scheduleHideOverlay()
    }

    private fun updateQuickLabels() {
        val label = getString(
            if (player?.isPlaying == true) R.string.quick_pause else R.string.quick_resume
        )
        binding.btnQuickPause.text = label
        // Même action dans le menu complet d'un film ou d'un épisode.
        binding.btnPause.text = label
        // Commandes centrales : icône lecture/pause et pas de saut réel.
        val playing = player?.isPlaying == true
        binding.btnCenterPlay.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
        binding.btnCenterPlay.contentDescription = if (playing) "Pause" else "Lecture"
        val step = repo.store.skipSec.coerceIn(3, 120)
        binding.centerRewLabel.text = "$step s"
        binding.centerFwdLabel.text = "$step s"
        binding.btnRew.text = "◀ $step s"
        binding.btnFwd.text = "$step s ▶"
        updateRetardLabel(); updateBufferLabel()
    }

    /** Revenir au direct (quitte le replay en cours). */
    private fun playLive() {
        val channel = current ?: return
        catchupProgram = null
        hideMenus()
        lifecycleScope.launch {
            val url = repo.streamUrl(channel)
            playUrl(url)
            updateProgramInfo()
            binding.channelMeta.text = "${channel.group} · ${index + 1}/${list.size}"
        }
    }

    /** Clé de retard personnalisé (chaîne en direct, film ou série). */
    private fun currentRetardKey(): String =
        if (directMode) vodId else current?.id.orEmpty()

    /** Retard effectif (override de la chaîne/du film, sinon réglage global). */
    private fun effectiveRetardSec(): Int {
        val key = currentRetardKey()
        if (repo.store.hasRetardOverride(key)) return repo.store.retardFor(key)
        val base = repo.store.startRetardSec
        if (repo.store.autoEveningRetard && isEveningHours() && !repo.store.startRetardExplicit) {
            val host = runCatching { java.net.URI(currentUrl).host.orEmpty() }.getOrDefault("")
            val hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
            val learned = com.novatv.player.playback.CdnHourlyProfile(repo.store.cdnHourlyRaw)
                .recommendedStartDelaySec(host, hour) ?: 60
            return maxOf(base, learned, 60)
        }
        return base
    }

    /** Libellé court du tampon de départ choisi, pour le bouton du lecteur. */
    private fun retardLabel(sec: Int): String = when {
        sec <= 0 -> "aucun"
        sec == 60 -> "1 min"
        sec == 90 -> "1m30"
        else -> "$sec s"
    }

    /** Départ réel du direct avec le DVR : tampon choisi + réserve anti-coupure. */
    private fun departReelLabel(sec: Int): String {
        val reserve = LiveDvr.ANTI_CUT_RESERVE_SEC
        return if (sec <= 0) "direct au bord (sans DVR)"
        else "${retardLabel(sec)} + $reserve s DVR"
    }

    /** Met à jour le bouton « Retard » du lecteur (indique ★ si spécifique à la chaîne). */
    private fun updateRetardLabel() {
        val key = currentRetardKey()
        val sec = effectiveRetardSec()
        val star = if (repo.store.hasRetardOverride(key)) " ★" else ""
        val text = if (sec <= 0) "Retard : 0s$star"
        else "Retard : ${retardLabel(sec)}$star"
        binding.btnRetard.text = text
        binding.btnQuickRetard.text = text
    }

    private fun updateBufferLabel() {
        val text = "Buffer : ${bufferSeconds()} s"
        binding.btnBuffer.text = text
        binding.btnQuickBuffer.text = text
    }

    private fun showBufferDialog() {
        val labels = arrayOf("30 s", "60 s", "90 s", "120 s")
        val current = repo.store.bufferLevel.coerceIn(0, 3)
        bufferDialog?.dismiss()
        bufferDialog = AlertDialog.Builder(this)
            .setTitle("Buffer anti-coupure")
            .setSingleChoiceItems(labels, current) { dialog, which ->
                dialog.dismiss()
                bufferDialog = null
                repo.store.bufferLevel = which
                updateBufferLabel()
                TimingLog.log("réglage: buffer anti-coupure = ${labels[which]} (choix dans le lecteur)")
                Toast.makeText(this, "Buffer de ${labels[which]} enregistré · appliqué à la prochaine lecture", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(android.R.string.cancel) { d, _ ->
                d.dismiss()
                bufferDialog = null
            }
            .show()
    }

    /**
     * Choix du retard directement depuis la chaîne, le film ou la série :
     * 0 s, 10 s, 20 s, 30 s, 40 s, 1 min ou 1 min 30. L'utilisateur peut
     * l'appliquer uniquement à cette chaîne/ce titre (★) ou globalement.
     */
    /**
     * Pause-Buffer 1 clic : met la lecture en pause jusqu'à accumuler ~90 s
     * d'avance réelle sur le disque (Mi Box S) puis relance automatiquement.
     */
    private fun startPauseBuffer90s() {
        val exo = player ?: return
        if (pauseBufferActive) {
            pauseBufferActive = false
            exo.playWhenReady = true
            runCatching { exo.play() }
            toastRetard("Pré-charge annulée · lecture reprise")
            return
        }
        pauseBufferActive = true
        exo.playWhenReady = false
        runCatching { exo.pause() }
        binding.buffering.visibility = View.VISIBLE
        binding.preloadBar.visibility = View.VISIBLE
        toastRetard("Remplissage du matelas 90 s…")
        TimingLog.log("lecture: pause-buffer 90s démarré · «$streamLabel»")
        lifecycleScope.launch {
            val startAt = System.currentTimeMillis()
            val targetSec = 90
            while (pauseBufferActive && !isFinishing && !isDestroyed) {
                val diskSec = when {
                    PopcornProxy.isRunning() -> PopcornProxy.cachedAheadSeconds()
                    dvrLocalUrl.isNotBlank() -> (LiveDvr.status()?.aheadSeconds ?: 0.0).toInt()
                    else -> ((exo.bufferedPosition - exo.currentPosition).coerceAtLeast(0L) / 1000L).toInt()
                }
                val elapsed = (System.currentTimeMillis() - startAt) / 1000L
                binding.preloadBar.progress = (diskSec * 100 / targetSec).coerceIn(0, 100)
                binding.preloadText.text = "Matelas soirée : $diskSec / $targetSec s · OK pour lancer"
                if (diskSec >= targetSec || elapsed >= 90L) break
                kotlinx.coroutines.delay(500L)
            }
            if (!pauseBufferActive || isFinishing || isDestroyed) return@launch
            pauseBufferActive = false
            binding.buffering.visibility = View.GONE
            binding.preloadBar.visibility = View.GONE
            exo.playWhenReady = true
            runCatching { exo.play() }
            TimingLog.log("lecture: pause-buffer terminé · reprise · «$streamLabel»")
            toastRetard("Matelas prêt · lecture lancée")
        }
    }

    private fun showRetardDialog() {
        val values = com.novatv.player.data.START_RETARD_CHOICES
        val reserve = LiveDvr.ANTI_CUT_RESERVE_SEC
        val key = currentRetardKey()
        val activeSec = effectiveRetardSec()
        val isCustom = repo.store.hasRetardOverride(key)
        val extraItems = mutableListOf("⏸ Remplir 90 s puis lire (matelas soirée)")
        if (directMode && vodId.isNotBlank() && popcornSourceUrl.isNotBlank()) {
            extraItems.add(
                if (eveningPrepRunning) "✕ Annuler la préparation soirée"
                else "📥 Préparer ce soir (300 Mo)"
            )
        }
        val labels = (values.map { sec ->
            when (sec) {
                0 -> "0 s (direct au bord)"
                10 -> "10 s (+ $reserve s DVR) · rapide"
                20 -> "20 s (+ $reserve s DVR) · équilibré"
                30 -> "30 s (+ $reserve s DVR) · conseillé le soir"
                40 -> "40 s (+ $reserve s DVR) · stable"
                60 -> "1 min (+ $reserve s DVR) · anti-coupure fort"
                90 -> "1 min 30 (+ $reserve s DVR) · ultra anti-coupure"
                else -> "$sec s (+ $reserve s DVR)"
            }
        } + extraItems).toTypedArray()
        val current = values.indexOf(activeSec).coerceAtLeast(0)
        val title = if (directMode) "Retard / Pré-tampon (ce film/série)"
        else "Retard sur cette chaîne${if (isCustom) " (personnalisé ★)" else ""}"
        retardDialog?.dismiss()
        retardDialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setSingleChoiceItems(labels, current) { dialog, which ->
                dialog.dismiss()
                retardDialog = null
                if (which == values.size) {
                    startPauseBuffer90s()
                    return@setSingleChoiceItems
                }
                if (which == values.size + 1) {
                    startEveningPrepFromPlayer()
                    return@setSingleChoiceItems
                }
                val chosen = values[which]
                if (key.isNotBlank()) {
                    repo.store.setRetardFor(key, chosen)
                }
                applyRetardChoice(chosen, saveGlobal = false)
            }
            .setNeutralButton("Appliquer à tout") { dialog, _ ->
                dialog.dismiss()
                retardDialog = null
                val chosen = values[current]
                if (key.isNotBlank()) repo.store.setRetardFor(key, null)
                applyRetardChoice(chosen, saveGlobal = true)
            }
            .setNegativeButton(android.R.string.cancel) { d, _ ->
                d.dismiss()
                retardDialog = null
            }
            .show()
    }

    private fun toastRetard(text: String) =
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    /** Enregistre le retard choisi (local ou global) et l'applique à la lecture en cours. */
    private fun applyRetardChoice(sec: Int, saveGlobal: Boolean = true) {
        try {
            if (saveGlobal) {
                repo.store.startRetardSec = sec
            }
            updateRetardLabel(); updateBufferLabel()
            val scopeLabel = if (saveGlobal) "global" else "chaîne/titre"
            TimingLog.log("réglage: retard ($scopeLabel) = ${sec}s (choix dans le lecteur)")
            val exo = player
            if (exo == null) {
                TimingLog.log("réglage: retard de ${sec}s enregistré · aucun lecteur")
                return
            }
            TimingLog.log(
                "réglage: directMode=$directMode · dvr=${dvrLocalUrl.isNotBlank()}" +
                    " · seekable=${exo.isCurrentMediaItemSeekable} · hls=${LiveDvr.isHls(currentUrl)}" +
                    " · url=${currentUrl.take(32)}"
            )
            if (directMode) {
                // Un film ou une série ne peut pas avancer plus que son tampon :
                // le choix sert au prochain démarrage du titre.
                toastRetard("Départ réel : ${departReelLabel(sec)} · à la prochaine lecture")
                return
            }
            // Direct déjà lu depuis le tampon local : la nouvelle valeur demande un
            // nouveau tampon, on le relance sur la même chaîne.
            val dvrActive = dvrLocalUrl.isNotBlank() && dvrSourceUrl.isNotBlank()
            if (dvrActive) {
                restartDvrWithRetard(sec)
                return
            }
            // Direct sans tampon : pour un retard demandé, on ouvre le tampon en
            // relançant la chaîne. Sans cela le choix resterait sans effet. On
            // tente systématiquement (playUrl décide si le tampon est possible),
            // pour ne jamais laisser un choix sans effet ni sans trace.
            if (sec > 0 && !downloadedPlayback && currentUrl.isNotBlank()) {
                restartDvrWithRetard(sec)
                return
            }
            if (!exo.isCurrentMediaItemSeekable) {
                TimingLog.log(
                    "réglage: retard de ${sec}s non appliqué · direct sans fenêtre ni tampon" +
                        " · «$streamLabel»"
                )
                toastRetard("Tampon enregistré · départ réel : ${departReelLabel(sec)}")
                return
            }
            if (sec <= 0) {
                liveRetardPending = false
                liveResumeDelayMs = 0L
                exo.seekToDefaultPosition()
                TimingLog.log("réglage: direct ramené au bord par le choix « Aucun » · «$streamLabel»")
                toastRetard("Direct au bord, sans retard")
            } else {
                val from = exo.currentPosition
                val target = (from - sec * 1000L).coerceAtLeast(0L)
                exo.seekTo(target)
                showRetardBadge(sec * 1000L)
                TimingLog.log(
                    "réglage: recul de ${sec}s appliqué au direct · pos ${from / 1000}s → " +
                        "${exo.currentPosition / 1000}s · «$streamLabel»"
                )
                toastRetard("Retard de $sec s appliqué")
            }
        } catch (e: Exception) {
            TimingLog.log("réglage: erreur lors de l'application · ${e.javaClass.simpleName} · ${e.message}")
            toastRetard("Tampon enregistré · départ réel : ${departReelLabel(sec)}")
        }
    }

    /** Relance le tampon local du direct avec le retard choisi. */
    private fun restartDvrWithRetard(sec: Int) {
        val channel = current
        lifecycleScope.launch {
            // Un lien de flux peut expirer pendant la lecture, Stalker ou non.
            // On redemande toujours un lien frais sur un thread d'arrière-plan
            // avant d'ouvrir la nouvelle session. En cas d'échec, on annule :
            // rouvrir le tampon avec l'ancien lien donnerait une erreur HTTP 401.
            val src = if (channel != null) {
                var fresh: String? = null
                var lastError: Throwable? = null
                for (attempt in 1..3) {
                    if (current?.id != channel.id) return@launch
                    val refresh = withContext(Dispatchers.IO) {
                        runCatching { repo.streamUrl(channel) }
                    }
                    fresh = refresh.getOrNull()?.takeIf { it.isNotBlank() }
                    if (fresh != null) {
                        if (attempt > 1) {
                            TimingLog.log(
                                "dvr: lien rafraîchi à la tentative $attempt/3"
                            )
                        }
                        break
                    }
                    lastError = refresh.exceptionOrNull()
                    TimingLog.log(
                        "dvr: rafraîchissement du lien échoué · tentative $attempt/3"
                    )
                    if (attempt < 3) delay(700)
                }
                if (current?.id != channel.id) return@launch
                val link = fresh
                if (link == null) {
                    val reason = lastError?.let {
                        "${it.javaClass.simpleName} · ${it.message}"
                    } ?: "lien vide"
                    TimingLog.log(
                        "dvr: échec du rafraîchissement du lien · redémarrage annulé" +
                            " · $reason"
                    )
                    toastRetard("Flux indisponible · relancez la chaîne")
                    return@launch
                }
                link
            } else {
                TimingLog.log(
                    "dvr: échec du rafraîchissement du lien · redémarrage annulé" +
                        " · aucune chaîne active"
                )
                return@launch
            }
            binding.buffering.visibility = View.VISIBLE
            TimingLog.log("dvr: lien de flux rafraîchi avant redémarrage du tampon")
            TimingLog.log(
                "dvr: changement de retard depuis le lecteur · ${sec}s · nouvelle session" +
                    " · tampon actif=${dvrLocalUrl.isNotBlank()}"
            )
            // La chaîne a déjà fonctionné avec ce tampon : on la garde éligible.
            dvrFailedUrls.remove(src)
            val hls = LiveDvr.isHls(src)
            toastRetard(
                if (sec <= 0) {
                    if (hls) "Retard supprimé" else "Retard supprimé · nouveau tampon"
                } else {
                    if (hls) "Retard de $sec s appliqué"
                    else "Tampon ${departReelLabel(sec)} · nouveau tampon"
                }
            )
            // playUrl arrête l'ancien tampon et en ouvre un avec la valeur choisie.
            // Avec « Aucun », il repart en lecture directe, au bord du direct.
            playUrl(src)
        }
    }

    private fun showQuick() {
        if (directMode) {
            showOverlay()
            return
        }
        quickVisible = true
        binding.overlay.visibility = View.GONE
        overlayVisible = false
        binding.quickBar.visibility = View.VISIBLE
        updateQuickLabels()
        binding.btnQuickPause.requestFocus()
        scheduleHideOverlay()
    }

    /** Ferme les menus rapide et complet, puis rend le focus à la vidéo. */
    private fun hideMenus() {
        overlayVisible = false
        quickVisible = false
        binding.overlay.visibility = View.GONE
        binding.quickBar.visibility = View.GONE
        handler.removeCallbacks(hideOverlayRunnable)
        binding.root.requestFocus()
    }

    private fun toggleQuick() {
        if (quickVisible) hideMenus() else showQuick()
    }

    private fun isQuickFocused(): Boolean {
        var view: View? = currentFocus ?: return false
        while (view != null) {
            if (view === binding.quickBar) return true
            view = view.parent as? View
        }
        return false
    }

    /** Décodeur effectif : celui réglé pour la chaîne, sinon le réglage global. */
    private fun modeFor(channel: Channel?, audio: Boolean): String = when {
        channel == null -> if (audio) repo.store.audioDecoder else repo.store.videoDecoder
        audio -> repo.store.audioDecoderFor(channel.id)
        else -> repo.store.videoDecoderFor(channel.id)
    }

    /** Recrée le lecteur si la chaîne impose un autre décodeur que celui en place. */
    private fun syncDecoders() {
        val channel = current ?: return
        if (modeFor(channel, false) == builtVideoMode &&
            modeFor(channel, true) == builtAudioMode
        ) {
            return
        }
        handler.removeCallbacks(evalRunnable); player?.release()
        player = null
        setupPlayer(cacheablePlayback, downloadedPlayback, directMode)
    }

    private fun enterDirectMode(title: String) {
        // Premier démarrage du titre : l'attente de départ de 40 s s'applique.
        startLeadDone = false
        current = null
        binding.channelName.text = title.ifBlank { getString(R.string.play) }
        binding.channelMeta.text = ""
        binding.channelLogo.visibility = View.GONE
        binding.nowTitle.visibility = View.VISIBLE
        binding.nowTitle.text = title
        binding.nowTime.visibility = View.VISIBLE
        binding.progress.visibility = View.VISIBLE
        binding.progress.max = 1000
        binding.progress.progress = 0
        binding.progress.thumb = seekThumb
        binding.nextTitle.visibility = View.GONE
        binding.hint.text = getString(R.string.player_hint_vod)
        binding.btnPause.visibility = View.VISIBLE
        binding.btnRew.visibility = View.VISIBLE
        binding.btnFwd.visibility = View.VISIBLE
        binding.centerControls.visibility = View.VISIBLE
        binding.btnReplay.visibility = View.GONE
        binding.btnRecord.visibility = View.GONE
        binding.btnFavorite.visibility = View.GONE
        binding.btnChannels.visibility = View.GONE
        binding.btnGuide.visibility = View.GONE
        binding.btnSearchPlayer.visibility = View.GONE
        binding.btnOptions.visibility = View.GONE
        binding.btnMulti.visibility = View.GONE
    }

    private fun leaveDirectMode() {
        directMode = false
        binding.hint.text = getString(R.string.player_hint)
        binding.btnPause.visibility = View.GONE
        binding.btnRew.visibility = View.GONE
        binding.btnFwd.visibility = View.GONE
        binding.centerControls.visibility = View.GONE
        binding.channelLogo.visibility = View.VISIBLE
        binding.nowTitle.visibility = View.VISIBLE
        binding.nowTime.visibility = View.VISIBLE
        binding.progress.visibility = View.VISIBLE
        binding.progress.max = 1000
        binding.progress.progress = 0
        binding.progress.thumb = null
        binding.nextTitle.visibility = View.VISIBLE
        binding.btnReplay.visibility = View.VISIBLE
        binding.btnRecord.visibility = View.VISIBLE
        binding.btnFavorite.visibility = View.VISIBLE
        binding.btnChannels.visibility = View.VISIBLE
        binding.btnGuide.visibility = View.VISIBLE
        binding.btnSearchPlayer.visibility = View.VISIBLE
        binding.btnOptions.visibility = View.VISIBLE
        binding.btnMulti.visibility = View.VISIBLE
    }

    /**
     * Démarrage d'un film : propose « Reprendre » ou « Recommencer » quand une
     * position est déjà connue, puis teste le débit si la qualité est auto.
     */
    private fun requestStart(url: String) {
        val resumeAt = maxOf(
            pendingSeek,
            if (vodId.isNotBlank()) repo.store.vodPosition(vodId) else 0L
        )
        if (resumeAt <= 20_000L) {
            pendingSeek = resumeAt.coerceAtLeast(0L)
            startWithProbe(url, pendingSeek)
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Reprendre la lecture ?")
            .setMessage(
                "« ${binding.channelName.text} » a été arrêté à ${formatDuration(resumeAt)}."
            )
            .setPositiveButton("Reprendre") { _, _ ->
                pendingSeek = resumeAt
                startWithProbe(url, resumeAt)
            }
            .setNegativeButton("Recommencer") { _, _ ->
                pendingSeek = 0L
                lastGoodPosition = 0L
                if (vodId.isNotBlank()) repo.store.setVodPosition(vodId, 0L)
                startWithProbe(url, 0L)
            }
            .setCancelable(false)
            .show()
    }

    /**
     * Lancement direct d'un film/série : l'adaptation se fait en temps réel
     * via PopcornProxy + AdaptiveBufferManager + EveningShield, sans sonde
     * préalable qui ouvrirait une connexion supplémentaire ni écraserait le
     * réglage qualité de l'utilisateur en cas de creux passager.
     */
    private fun startWithProbe(url: String, position: Long) {
        pendingSeek = position
        currentUrl = url
        speedProbed = true
        playUrl(url)
    }

    /**
     * Écran éteint / rallumé (ou HDMI-CEC) et commandes du mini-player :
     * la lecture ne repart jamais du début et ne se relance pas deux fois.
     */
    private fun registerPlayerReceiver() {
        val filter = IntentFilter().apply {
            addAction(ACTION_PIP_PLAY)
            addAction(ACTION_PIP_REW)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    ACTION_PIP_PLAY -> togglePause()
                    ACTION_PIP_REW -> seekBy(-10_000L)
                    Intent.ACTION_SCREEN_OFF -> {
                        screenWasPlaying = player?.playWhenReady == true
                        saveVodPosition()
                        player?.pause()
                    }
                    Intent.ACTION_SCREEN_ON -> {
                        if (screenWasPlaying) {
                            screenWasPlaying = false
                            player?.play()
                        }
                    }
                }
            }
        }
        runCatching {
            ContextCompat.registerReceiver(
                this,
                receiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            pipReceiver = receiver
        }
    }

    /** Boutons pause / reculer dans la fenêtre du mini-player. */
    private fun updatePipActions() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (!pipMode && !isInPictureInPictureMode) return
        val playing = player?.isPlaying == true
        val playPause = RemoteAction(
            Icon.createWithResource(
                this,
                if (playing) android.R.drawable.ic_media_pause
                else android.R.drawable.ic_media_play
            ),
            if (playing) "Pause" else "Lecture",
            if (playing) "Mettre en pause" else "Reprendre",
            PendingIntent.getBroadcast(
                this,
                10,
                Intent(ACTION_PIP_PLAY).setPackage(packageName),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        )
        val rewind = RemoteAction(
            Icon.createWithResource(this, android.R.drawable.ic_media_rew),
            "Reculer",
            "Reculer de 10 secondes",
            PendingIntent.getBroadcast(
                this,
                11,
                Intent(ACTION_PIP_REW).setPackage(packageName),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        )
        runCatching {
            setPictureInPictureParams(
                PictureInPictureParams.Builder()
                    .setAspectRatio(Rational(16, 9))
                    .setActions(listOf(rewind, playPause))
                    .build()
            )
        }
    }

    /** Charge un .srt choisi dans Download / une clé USB, sans quitter le film. */
    private fun attachExternalSubtitle(uri: Uri) {
        val exo = player ?: return
        if (currentUrl.isBlank()) return
        val position = exo.currentPosition.coerceAtLeast(0L)
        val playing = exo.isPlaying
        val config = MediaItem.SubtitleConfiguration.Builder(uri)
            .setMimeType(MimeTypes.APPLICATION_SUBRIP)
            .setLanguage(repo.store.subtitleLang.ifBlank { "fr" })
            .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
            .build()
        val item = MediaItem.Builder()
            .setUri(currentUrl)
            .setSubtitleConfigurations(listOf(config))
            .build()
        subtitlesEnabled = true
        appliedSubtitleLang = ""
        exo.setMediaItem(item, position)
        exo.prepare()
        exo.playWhenReady = playing
        Toast.makeText(this, "Sous-titre chargé", Toast.LENGTH_SHORT).show()
        TimingLog.log("lecture: sous-titre externe chargé · «$streamLabel»")
    }

    /**
     * Bascule automatique de source après deux coupures rapprochées : autre jeu
     * d'en-têtes puis lien frais, sans attendre que l'utilisateur ouvre le menu.
     */
    private fun autoFailover(status: Int): Boolean {
        if (!repo.store.autoFailover || downloadedPlayback || currentUrl.isBlank()) return false
        if (failoverAttempts >= 3) return false
        // 401/403/405 : le portail a d'abord ses propres tentatives (lien frais).
        // Une fois celles-ci épuisées, on essaie l'autre jeu d'en-têtes au lieu
        // de laisser le lecteur sur un refus définitif.
        val denied = status == 401 || status == 403 || status == 405
        if (denied && authAttempts < 3) return false
        failoverAttempts++
        markLiveCut()
        val host = uriHost(currentUrl)
        val mode = repo.nextMediaMode(host)
        TimingLog.log(
            "lecture: bascule auto $failoverAttempts/3 (jeu d'en-têtes $mode)" +
                " · hôte=$host · «$streamLabel»"
        )
        pendingSeek = if (directMode) reconnectPosition() else 0L
        handler.removeCallbacks(reconnectNow)
        stallHold = false
        binding.errorText.visibility = View.GONE
        binding.buffering.visibility = View.VISIBLE
        Toast.makeText(this, "Autre source…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val channel = current
            val film = directMode && episodeNumber <= 0
            val fresh = when {
                episodeNumber > 0 ->
                    repo.resolveEpisode(episodeCmd, episodeNumber)
                film -> if (episodeCmd.isNotBlank()) repo.resolveVod(episodeCmd)
                    else repo.resolveVodById(vodId)
                channel != null -> repo.streamUrl(channel)
                else -> ""
            }
            if (directMode && dvrSourceUrl.isNotBlank()) dvrFailedUrls.add(dvrSourceUrl)
            playUrl(fresh.ifBlank { currentUrl }, resume = directMode)
        }
        return true
    }

    /** Prévient si l'hôte du flux cumule les coupures dans le journal. */
    private fun warnIfHostUnstable(url: String) {
        if (downloadedPlayback) return
        val host = uriHost(url)
        if (host.isBlank() || warnedHosts.size >= 6 || warnedHosts.contains(host)) return
        val issues = ProviderHealth.errorsForHost(TimingLog.snapshot(this), host)
        if (issues < 3) return
        warnedHosts.add(host)
        Toast.makeText(
            this,
            "Ce serveur a connu $issues coupures récentes",
            Toast.LENGTH_LONG
        ).show()
    }

    private fun playUrl(url: String, resume: Boolean = false) {
        playGeneration++
        // Une relance déjà programmée par l'ancienne lecture ne doit pas
        // repartir par-dessus celle-ci.
        handler.removeCallbacks(reconnectNow)
        // « popcorn://vod:<id> » : lecture du seul cache « Prêt ce soir », hors-ligne.
        val cacheSentinel = url.startsWith("popcorn://")
        val sourceUrl = if (cacheSentinel) "" else url
        // Lecture directe : ExoPlayer gère le tampon via le LoadControl adaptatif
        // (seuils Live/VOD du guide technique) et bufferSafety() pour la réserve.
        var playbackUrl = sourceUrl
        currentUrl = sourceUrl
        // On change de lecture : on arrête tout tampon DVR en cours pour éviter
        // un proxy orphelin qui continue de télécharger l'ancien flux.
        LiveDvr.stop()
        // Le proxy Popcorn ne sert que les films et séries.
        if (!directMode) PopcornProxy.stop()
        popcornSourceUrl = ""
        popcornOfflinePlayback = false
        offlineEndToastShown = false
        popcornFallbackDone = false
        popcornRecovering = false
        popcornAuthRetries = 0
        audioPickedByUser = false
        autoAudioKey = ""
        dvrSourceUrl = ""
        dvrLocalUrl = ""
        dvrBufferingStart = 0L
                dvrDelaySec = 0
        dvrRetryDone = false
        qualityFallbackDone = false
        bitrateAdviceShown = false
        lowBitrateSinceMs = 0L
        pauseBufferActive = false
        freezeCount = 0
        binding.bufferingImage.visibility = View.GONE
        // Session de lecture pour le moteur (spec §3.A).
        val mt = if (directMode) {
            if (cacheablePlayback) MediaType.VOD else MediaType.LIVE
        } else MediaType.LIVE
        playbackSession = PlaybackSession(mediaType = mt, sourceId = url)
        playbackEngine.decisions.resetHysteresis()
        binding.errorText.visibility = View.GONE
        // Le chien de garde ne doit pas déclencher de relance pendant le
        // buffering initial : on réinitialise son horloge au démarrage.
        stallLastPosition = 0L
        stallLastMove = System.currentTimeMillis()
        stallHold = false
        bufferingStart = 0L
        var resolvedVodId = vodId
        var found = OfflineDownloads.getDownload(this, vodId)
        if (found == null) {
            found = OfflineDownloads.findDownload(this, vodId)
            if (found != null) resolvedVodId = found.request.id
        }
        vodId = resolvedVodId
        val downloaded = found?.request?.toMediaItem()
        // Direct : tampon disque circulaire (LiveDvr), avec coussin renforcé
        // entre 18 h et 00 h (ou en mode soirée).
        // Films/séries : priorité à PopcornProxy (cache par blocs de 1,5 Go,
        // seek/reprise natifs, télémétrie) au lieu de LiveDvr.
        val eveningActive = repo.store.eveningMode || isEveningHours()
        // Bouclier soirée : vitesse de départ adaptée dès la première seconde
        // au débit prévu pour cet hôte (sous 1,2× le bitrate = ralentir plus).
        if (directMode) {
            val startRatio = predictedRatioFor(sourceUrl)
            val adaptiveSpeed = eveningShield.configure(
                active = eveningActive,
                rebufferCount = rebufferCount,
                vodMode = true,
                predictedRatio = startRatio
            )
            player?.let { runCatching { setSpeed(it, adaptiveSpeed, "bouclier soirée") } }
            if (startRatio != null && startRatio < 1.2) {
                TimingLog.log(
                    "lecture: bouclier soirée dès la 1re seconde à ${formatSpeed(adaptiveSpeed)}" +
                        " · débit prévu=${String.format(java.util.Locale.US, "%.1f", startRatio)}× le bitrate" +
                        " · «$streamLabel»"
                )
            }
        }
        val chosenRetard = effectiveRetardSec()
        val liveDvr = !directMode && downloaded == null && !LiveDvr.isHls(url) &&
            url !in dvrFailedUrls
        val filmDvr = directMode && downloaded == null && !LiveDvr.isHls(url) &&
            !repo.store.vodCache && chosenRetard > 0 && url !in dvrFailedUrls
        val dvrDelay = if (liveDvr) maxOf(chosenRetard, 10)
        else if (filmDvr && eveningActive && !repo.store.startRetardExplicit) maxOf(chosenRetard, 20)
        else chosenRetard
        updateRetardLabel()
        if ((filmDvr || liveDvr) && dvrDelay > 0) {
            // Direct : le serveur coupe le flux après ~1 min et refuse l'ancien
            // lien (401). On redemande un lien frais au portail ; le DVR continue
            // d'écrire dans le même anneau, la lecture n'est pas coupée.
            val dvrChannel = if (!directMode) current else null
            val dvrRefresh: (() -> String?)? = if (dvrChannel != null) {
                {
                    var fresh = runCatching {
                        kotlinx.coroutines.runBlocking { repo.streamUrl(dvrChannel) }
                    }.getOrNull().orEmpty()
                    if (fresh.isBlank() || fresh == url) {
                        runCatching {
                            kotlinx.coroutines.runBlocking { repo.renewStalkerSession() }
                        }
                        fresh = runCatching {
                            kotlinx.coroutines.runBlocking { repo.streamUrl(dvrChannel) }
                        }.getOrNull().orEmpty()
                    }
                    fresh.ifBlank { null }
                }
            } else null
            val local = LiveDvr.start(this, url, dvrDelay, directMode, dvrRefresh)
            if (local.isNotBlank()) {
                playbackUrl = local
                dvrSourceUrl = url
                dvrLocalUrl = local
                dvrBufferingStart = System.currentTimeMillis()
                dvrDelaySec = dvrDelay + LiveDvr.ANTI_CUT_RESERVE_SEC
                // Logo / affiche immédiats pendant le préchargement, sans ouvrir
                // de seconde connexion HTTP (MediaMetadataRetriever) qui
                // concurrencerait le flux principal sur les comptes IPTV limités.
                showPreloadLogo()
                TimingLog.log(
                    "dvr: lecture via tampon local · départ ${dvrDelay}s" +
                        " + réserve ${LiveDvr.ANTI_CUT_RESERVE_SEC}s" +
                        (if (eveningActive) " (bouclier soirée)" else "")
                )
            } else {
                dvrFailedUrls.add(url)
            }
        }
        // Cache Popcorn : un proxy local sert le film depuis les blocs du
        // disque, et ExoPlayer ne joint plus le serveur directement. En cas
        // d'échec du proxy, la lecture garde l'adresse d'origine.
        streamLabel = if (directMode) {
            binding.channelName.text?.toString().orEmpty()
        } else {
            current?.name ?: binding.channelName.text?.toString().orEmpty()
        }
        val hlsSource = LiveDvr.isHls(url) || LiveDvr.isHls(playbackUrl)
        if (playbackUrl.isNotBlank()) com.novatv.player.util.PreconnectHelper.warmUrl(playbackUrl)
        val offlineRequested = intent.getBooleanExtra(EXTRA_OFFLINE_CACHE, false)
        if (directMode && downloaded == null && dvrLocalUrl.isBlank() &&
            (repo.store.vodCache || cacheSentinel || offlineRequested) && !hlsSource
        ) {
            val cacheKey = if (vodId.isNotBlank()) "vod:$vodId" else playbackUrl
            val offlineCacheOnly = cacheSentinel || (offlineRequested && !PopcornProxy.hasNetwork())
            // On fige les identifiants du titre au moment du démarrage, pour
            // que la demande de lien frais (depuis un autre thread) utilise les
            // bonnes valeurs même si les champs de l'activité ne sont pas encore
            // visibles ailleurs.
            val capturedCmd = episodeCmd
            val capturedNumber = episodeNumber
            val capturedId = vodId
            val popcornRefresh: (() -> String?)? = if (offlineCacheOnly) null else {
                { freshVodLinkBlocking(capturedCmd, capturedNumber, capturedId) }
            }
            // Le buffer choisi dans les réglages plafonne aussi l'avance disque
            // du cache Popcorn (0 = automatique, pas de plafond supplémentaire).
            PopcornProxy.setDiskAheadCap(bufferSeconds())
            val popcorn = PopcornProxy.start(
                this,
                playbackUrl,
                resume = resume,
                cacheKey = cacheKey,
                titleHint = streamLabel,
                offlineCacheOnly = offlineCacheOnly,
                refreshUrl = popcornRefresh
            )
            if (popcorn != null) {
                popcornSourceUrl = playbackUrl
                popcornOfflinePlayback = offlineCacheOnly
                popcornUrlIssuedAtMs = System.currentTimeMillis()
                popcornFallbackDone = false
                playbackUrl = popcorn.localUrl
                // Le cache est déjà sur le disque : pas d'attente de départ réseau.
                if (offlineCacheOnly) {
                    startLeadDone = true
                    startLeadHold = false
                }
                TimingLog.log(
                    (if (offlineCacheOnly) "lecture: cache Popcorn hors-ligne actif"
                    else "lecture: cache Popcorn actif") +
                        " · «$streamLabel»"
                )
            } else if (offlineCacheOnly) {
                Toast.makeText(
                    this,
                    "Cache indisponible · relancez la préparation",
                    Toast.LENGTH_LONG
                ).show()
                return
            }
        }
        val item = downloaded ?: if (OfflineDownloads.isDownloadedAny(this, vodId)) {
            // Téléchargement annoncé complet mais requête introuvable : on évite
            // de retomber sur une URL de portail potentiellement expirée.
            Toast.makeText(this, "Téléchargement introuvable", Toast.LENGTH_SHORT).show()
            return
        } else {
            MediaItem.Builder().setUri(playbackUrl).build()
        }
        player?.let { exo ->
            streamLabel = if (directMode) {
                binding.channelName.text?.toString().orEmpty()
            } else {
                current?.name ?: binding.channelName.text?.toString().orEmpty()
            }
            playStartedAt = System.currentTimeMillis()
            lastStreamLog = playStartedAt
            firstFrameLogged = false
            firstFrameAt = 0L
            netBadgeUntil = playStartedAt + 10_000L
            bufferTraceDone = false
            bufferTraceMax = 0
            nextBufferSampleAt = playStartedAt
            rebufferCount = 0
            rebufferSince = 0L
            rebufferTotalMs = 0L
            appliedSubtitleLang = ""
            warnIfHostUnstable(url)
            TimingLog.log(
                "lecture: démarrage «$streamLabel» · ${if (directMode) "film/série" else "direct"}" +
                    " · hôte=${uriHost(url)}" +
                    (if (downloaded != null) " · hors-ligne" else "") +
                    " · ${streamConfigLabel()}"
            )
            // Direct : on note le retard à reprendre (temps perdu depuis la
            // coupure) avant de relancer, puis on remet le compteur à zéro.
            if (!directMode && liveCutAt > 0L) {
                // On reprend au retard choisi, et jamais en avant de l'endroit
                // où l'image s'est arrêtée (retard mesuré sur le flux).
                val wall = System.currentTimeMillis() - liveCutAt
                val offset = exo.currentLiveOffset
                val measured = if (offset != C.TIME_UNSET && offset > 0L) offset else 0L
                liveResumeDelayMs = maxOf(wall, measured, startRetardMs())
                    .coerceIn(0L, LIVE_RETARD_MAX_MS)
                liveCutAt = 0L
            } else {
                liveResumeDelayMs = 0L
            }
            // Direct : à chaque départ, on garde le retard choisi (réglage).
            // Un retard de coupure reste appliqué même si le réglage est coupé.
            val startRetard = startRetardMs() > 0L
            liveRetardPending = !directMode && (startRetard || liveResumeDelayMs > 0L)
            retardMeasurePending = false
            // Film/série : au tout début, on charge 40 s d'avance avant de
            // montrer l'image. Cette avance absorbe les coupures du serveur.
            // Une reprise depuis une position sauvegardée ne déclenche pas ce
            // préchargement : le film repart directement à cette position.
            // Au début comme à la reprise, l'avance choisie est chargée avant
            // la première image. Une relance après erreur ne la refait pas.
            // En reprise (pendingSeek > 0), on saute directement à la position
            // sauvegardée au lieu d'attendre 10-20 s à pos=0 puis de subir un 401
            // sur le saut Range tardif.
            val resumeTargetMs = if (directMode && pendingSeek > 0L) pendingSeek else 0L
            // Reprise d'un film avec cache Popcorn disque : le préchargement
            // part de la position de reprise, donc le retard choisi s'applique
            // aussi (il ne dépend pas d'un saut Range tardif sur le serveur).
            val popcornResume = resumeTargetMs > 0L &&
                popcornSourceUrl.isNotBlank() && PopcornProxy.isRunning()
            startLeadHold = (startRetard || prebufferBonusMs() > 0L) && directMode && !startLeadDone &&
                (resumeTargetMs == 0L || popcornResume) &&
                downloaded == null && liveResumeDelayMs == 0L && dvrLocalUrl.isBlank()
            TimingLog.log(
                "lecture: retard de ${startRetardMs() / 1000}s au départ " +
                    (when {
                        resumeTargetMs > 0L && !popcornResume ->
                            "ignoré (reprise directe à ${resumeTargetMs / 1000}s)"
                        startRetard -> "actif"
                        else -> "coupé par le réglage"
                    }) +
                    " · «$streamLabel»"
            )
            startLeadSince = if (startLeadHold) System.currentTimeMillis() else 0L
            startLeadLastAheadMs = 0L
            startLeadStallSince = startLeadSince
            lightTrackApplied = false
            // Film/série avec cache disque : les N secondes d'image descendent
            // d'abord dans le cache, puis le lecteur démarre. La lecture relit
            // ce cache : l'avance est déjà sur le disque et ne dépend plus du
            // remplissage du tampon du lecteur.
            // Un film HLS n'a pas de fichier continu à télécharger : le
            // préchargement par octets ne s'applique pas, on garde l'attente
            // sur le tampon du lecteur.
            val hls = LiveDvr.isHls(url) || LiveDvr.isHls(playbackUrl)
            // Lorsque PopcornProxy est actif, il assure déjà le préchargement
            // séquentiel sur une seule connexion : pas de second téléchargement
            // parallèle (SpeedProbe + VodCache.prefetch) qui saturerait la ligne.
            val popcornActive = popcornSourceUrl.isNotBlank() && PopcornProxy.isRunning()
            val cacheLead = startLeadHold && repo.store.vodCache && !hls &&
                dvrLocalUrl.isBlank() && !popcornActive
            if (cacheLead) {
                holdForRealPreload(exo, item, url)
            } else {
                if (resumeTargetMs > 0L) {
                    pendingSeek = 0L
                    exo.setMediaItem(item, resumeTargetMs)
                } else {
                    exo.setMediaItem(item)
                }
                exo.prepare()
                exo.playWhenReady = !startLeadHold
                if (startLeadHold) {
                    // Film/série : l'affiche reste derrière la barre de progression.
                    binding.buffering.visibility = View.VISIBLE
                    showPreloadLogo()
                    TimingLog.log(
                        "lecture: attente de ${startRetardMs() / 1000}s d'avance" +
                            " avant la première image · «$streamLabel»"
                    )
                }
            }
        }
    }

    /**
     * Prépare vraiment l'avance de départ d'un film ou d'une série : les N
     * secondes d'image choisies sont téléchargées dans le cache disque avant
     * la première image. L'attente s'arrête dès que ces octets sont là, et au
     * plus tard après N secondes. Le préchargement continue ensuite tout seul
     * si la mesure du débit a sous-estimé la taille.
     */
    private fun holdForRealPreload(exo: ExoPlayer, item: MediaItem, url: String) {
        val seconds = startRetardMs() / 1000L
        // Film/série : l'affiche reste derrière le cercle et la barre.
        binding.buffering.visibility = View.VISIBLE
        binding.preloadBar.visibility = View.GONE
        showPreloadLogo()
        startLeadBytesTarget = 0L
        val preloadUrl = url
        // Reprise : l'avance se charge à partir de la position de reprise.
        val fromBytes = if (directMode) pendingSeek.coerceAtLeast(0L) else 0L
        // Le lecteur prépare le flux en même temps que le préchargement : la
        // première image arrive plus tôt quand le cache n'est pas complet.
        exo.setMediaItem(item)
        exo.playWhenReady = false
        runCatching { exo.prepare() }
        // Logo, puis premier plan du flux pendant l'attente.
        lifecycleScope.launch {
            val bmp = withTimeoutOrNull(8000L) {
                withContext(Dispatchers.IO) { extractFirstFrame(preloadUrl) }
            }
            if (bmp != null && !isFinishing && !isDestroyed && startLeadHold) {
                showFrozenFrame(bmp)
            }
        }
        // Le téléchargement du début du film se fait sur son propre fil : il
        // ne bloque pas l'interface et il ne gêne pas la lecture ensuite.
        Thread({
            val target = preloadBytes(preloadUrl, seconds)
            startLeadBytesTarget = target
            VodCache.prefetch(applicationContext, preloadUrl, target, fromBytes)
        }, "novatv-preload").apply { isDaemon = true }.start()
        val waitMs = startLeadWaitMs()
        TimingLog.log(
            "lecture: préchargement réel de ${seconds}s d'image avant la première image" +
                " · «$streamLabel»"
        )
        lifecycleScope.launch {
            val deadline = System.currentTimeMillis() + waitMs
            var lastCached = 0L
            while (startLeadHold && System.currentTimeMillis() < deadline) {
                val target = startLeadBytesTarget
                val cached = VodCache.cachedBytes(applicationContext, preloadUrl, fromBytes)
                if (target > 0L && cached >= target) break
                // Portail muet, lien refusé ou débit de mesure inconnu (cible à
                // 0) : inutile d'attendre N secondes devant un écran noir. Au
                // bout de 6 s sans un seul octet, la lecture démarre.
                if (cached == 0L && lastCached == 0L &&
                    System.currentTimeMillis() - startLeadSince > 6_000L
                ) {
                    TimingLog.log("lecture: préchargement muet, départ direct · «$streamLabel»")
                    break
                }
                lastCached = cached
                kotlinx.coroutines.delay(250L)
            }
            if (isFinishing || isDestroyed || !startLeadHold) return@launch
            val cached = VodCache.cachedBytes(applicationContext, preloadUrl, fromBytes)
            val target = startLeadBytesTarget
            startLeadHold = false
            startLeadBytesTarget = 0L
            bufferingStart = 0L
            stallLastMove = System.currentTimeMillis()
            binding.buffering.visibility = View.GONE
            binding.bufferingImage.visibility = View.GONE
            binding.preloadBar.visibility = View.GONE
            exo.playWhenReady = true
            runCatching { exo.play() }
            // Badge : l'avance réellement obtenue, pas seulement la consigne.
            handler.postDelayed({ showLeadBadge(exo) }, 1_200L)
            TimingLog.log(
                "lecture: départ avec ${cached / (1024 * 1024)} Mo préchargés" +
                    " · ${(System.currentTimeMillis() - startLeadSince) / 1000}s d'attente" +
                    (if (target > 0L && cached < target) " · avance incomplète, réseau lent" else "") +
                    " · «$streamLabel»"
            )
        }
    }

    /**
     * Octets à télécharger pour environ [seconds] secondes d'image. Le débit
     * est mesuré sur le flux lui-même ; à défaut, 3,5 Mb/s sont supposés.
     */
    private fun preloadBytes(url: String, seconds: Long): Long {
        if (seconds <= 0L) return 0L
        val host = runCatching { URL(url).host.orEmpty() }.getOrDefault("")
        // Débit déjà mesuré pour cet hôte : pas d'aller-retour de plus.
        val remembered = if (host.isNotBlank()) repo.cachedSpeed(host) else 0L
        val kbps = if (remembered > 0L) remembered else {
            val measured = runCatching { SpeedProbe.measure(repo.mediaClient(), url) }
                .getOrNull()?.kbps ?: 0L
            if (measured > 0L) {
                if (host.isNotBlank()) repo.rememberSpeed(host, measured)
                measured
            } else 3_500L
        }
        val bytes = kbps * 1000L / 8L * seconds
        return bytes.coerceIn(4L * 1024L * 1024L, 96L * 1024L * 1024L)
    }

    /** Badge de l'avance réelle du film au démarrage, mesurée sur le lecteur. */
    private fun showLeadBadge(exo: ExoPlayer) {
        if (!directMode) return
        val ahead = (exo.bufferedPosition - exo.currentPosition).coerceAtLeast(0L)
        if (ahead <= 0L) return
        binding.zapBadge.text = "Avance : ${ahead / 1000} s"
        binding.zapBadge.visibility = View.VISIBLE
        handler.removeCallbacks(hideZapRunnable)
        handler.postDelayed(hideZapRunnable, 4_000L)
    }

    /**
     * Erreur 416 (plage d'octets refusée) : la copie en cache ne correspond
     * plus au fichier servi. On l'efface et on relance une fois depuis
     * l'origine, à la même position, au lieu d'abandonner la lecture.
     */
    private fun recoverCacheRange(): Boolean {
        val url = currentUrl
        if (url.isBlank() || rangeResetUrl == url) return false
        if (downloadedPlayback || !cacheablePlayback) return false
        rangeResetUrl = url
        markLiveCut()
        val resume = if (directMode) reconnectPosition() else 0L
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { VodCache.removeResource(applicationContext, url) }
            if (directMode && resume > 0L) pendingSeek = resume
            TimingLog.log(
                "lecture: 416 · copie en cache effacée · relance depuis l'origine" +
                    " · «$streamLabel» · pos=${resume / 1000}s"
            )
            binding.errorText.visibility = View.GONE
            binding.buffering.visibility = View.VISIBLE
            playUrl(url)
        }
        return true
    }

    /**
     * Reprise immédiate du même lien après une micro-coupure réseau (500 ms)
     * avant d'afficher une erreur et d'entamer les relances espacées : une
     * coupure d'un instant repartait sinon après 2 à 30 s d'écran noir.
     */
    private fun quickSameUrlRetry(status: Int): Boolean {
        if (!repo.store.reconnectAuto || currentUrl.isBlank()) return false
        if (OfflineDownloads.isDownloaded(this, vodId)) return false
        val denied = status == 401 || status == 403 || status == 405
        if (denied || sameUrlRetries >= 2) return false
        sameUrlRetries++
        markLiveCut()
        binding.errorText.visibility = View.GONE
        binding.buffering.visibility = View.VISIBLE
        handler.removeCallbacks(reconnectNow)
        handler.postDelayed(reconnectNow, 500L)
        TimingLog.log("lecture: reprise immédiate $sameUrlRetries/2 après coupure · «$streamLabel»")
        return true
    }

    /** Écoute les changements de réseau (Wi-Fi, Ethernet) pendant la lecture. */
    private fun watchNetwork() {
        val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return
        if (networkCallback != null) return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                TimingLog.log("réseau: disponible · ${networkLabel()}")
                handler.post {
                    netBadgeUntil = System.currentTimeMillis() + 10_000L
                    updateNetworkBadge()
                    onNetworkRestored()
                }
            }

            override fun onLost(network: Network) {
                TimingLog.log("réseau: perdu · ${networkLabel()}")
                handler.post { updateNetworkBadge() }
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                handler.post {
                    netBadgeUntil = System.currentTimeMillis() + 10_000L
                    updateNetworkBadge()
                }
            }
        }
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        runCatching { manager.registerNetworkCallback(request, callback) }
            .onSuccess { networkCallback = callback }
    }

    /**
     * Le réseau revient : on rejoue immédiatement au lieu d'attendre la relance
     * programmée (jusqu'à 60 s en heures chargées). Rien n'est relancé si la
     * lecture est saine ou si c'est l'utilisateur qui a mis en pause.
     */
    private fun onNetworkRestored() {
        if (playStartedAt == 0L || currentUrl.isBlank()) return
        val exo = player ?: return
        if (!exo.playWhenReady && binding.errorText.visibility != View.VISIBLE) return
        val bufferingTooLong = exo.playbackState == Player.STATE_BUFFERING &&
            bufferingStart > 0L && System.currentTimeMillis() - bufferingStart >= 4_000L
        val failed = binding.errorText.visibility == View.VISIBLE
        if (!bufferingTooLong && !failed && !stallHold) return
        sameUrlRetries = 0
        slowRetries = 0
        handler.removeCallbacks(reconnectNow)
        binding.buffering.visibility = View.VISIBLE
        TimingLog.log("lecture: réseau revenu, relance immédiate · «$streamLabel»")
        handler.postDelayed(reconnectNow, 800L)
    }

    /**
     * Indicateur discret : réseau utilisé, débit annoncé, alerte si trop faible.
     * Il n'apparaît que dix secondes (démarrage ou changement de réseau) :
     * laissé en permanence, il masquait l'image sans rien apprendre.
     */
    private fun updateNetworkBadge() {
        if (System.currentTimeMillis() >= netBadgeUntil) {
            binding.netBadge.visibility = View.GONE
            return
        }
        val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val caps = manager?.activeNetwork?.let { manager.getNetworkCapabilities(it) }
        // Plusieurs firmwares annoncent 1 048 576 kb/s quand le débit est
        // inconnu : affiché « Wi-Fi · 1048 Mb/s », ce n'est pas une mesure.
        val kbps = (caps?.linkDownstreamBandwidthKbps ?: 0).takeIf { it in 1 until 1_000_000 } ?: 0
        val need = (estimatedBitsPerSec / 1000L).toInt()
        val type = when {
            caps == null -> "hors ligne"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile"
            else -> "réseau"
        }
        // Faible : moins de 3,5 Mb/s annoncés, ou à peine le débit du flux.
        val weak = caps == null ||
            (kbps in 1..3_500) ||
            (need > 0 && kbps > 0 && kbps * 3 < need * 4)
        val label = if (kbps > 0) "$type · ${kbps / 1000} Mb/s" else type
        binding.netBadge.text = if (weak) "⚠ $label" else label
        binding.netBadge.setTextColor(
            getColorCompat(if (weak) android.R.color.holo_orange_light else R.color.textDim)
        )
        binding.netBadge.visibility = View.VISIBLE
    }

    /** Menu qualité / source : plafonne la définition ou change de jeu d'en-têtes. */
    private fun showQualityDialog() {
        val items = arrayOf(
            "Qualité automatique (celle du flux)",
            "1080p maximum",
            "720p maximum",
            "480p maximum",
            "Source suivante (nouveau lien)"
        )
        AlertDialog.Builder(this)
            .setTitle("Qualité et source")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> applyQuality(Store.QUALITY_AUTO)
                    1 -> applyQuality(Store.QUALITY_1080P)
                    2 -> applyQuality(Store.QUALITY_720P)
                    3 -> applyQuality(Store.QUALITY_480P)
                    else -> switchSource()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Le plafond de définition est fixé à la création du lecteur : on le recrée sans perdre la position. */
    private fun applyQuality(quality: Int) {
        if (repo.store.videoQuality == quality) return
        repo.store.videoQuality = quality
        val name = when (quality) {
            Store.QUALITY_1080P -> "1080p"
            Store.QUALITY_720P -> "720p"
            Store.QUALITY_480P -> "480p"
            else -> "automatique"
        }
        TimingLog.log("lecture: qualité $name · «$streamLabel»")
        Toast.makeText(this, "Qualité : $name", Toast.LENGTH_SHORT).show()
        restartPlayer()
    }

    /** Recrée le lecteur (nouvelles options) et reprend à la même position. */
    private fun restartPlayer() {
        markLiveCut()
        pendingSeek = if (directMode) reconnectPosition() else 0L
        handler.removeCallbacks(reconnectNow)
        stallHold = false
        binding.errorText.visibility = View.GONE
        binding.buffering.visibility = View.VISIBLE
        handler.removeCallbacks(evalRunnable); player?.release()
        player = null
        setupPlayer(cacheablePlayback, downloadedPlayback, directMode)
        playUrl(currentUrl)
    }

    /** Autre jeu d'en-têtes (et lien frais) pour le même flux. */
    private fun switchSource() {
        markLiveCut()
        val host = uriHost(currentUrl)
        val mode = repo.nextMediaMode(host)
        TimingLog.log("lecture: source suivante (jeu d'en-têtes $mode) · hôte=$host")
        Toast.makeText(this, "Nouvelle source…", Toast.LENGTH_SHORT).show()
        pendingSeek = if (directMode) reconnectPosition() else 0L
        handler.removeCallbacks(reconnectNow)
        stallHold = false
        binding.errorText.visibility = View.GONE
        binding.buffering.visibility = View.VISIBLE
        lifecycleScope.launch {
            val channel = current
            val fresh = when {
                episodeCmd.isNotBlank() -> repo.resolveEpisode(episodeCmd, episodeNumber)
                channel != null && !directMode -> repo.streamUrl(channel)
                else -> ""
            }
            playUrl(fresh.ifBlank { currentUrl }, resume = directMode)
        }
    }

    /**
     * Prépare et précharge l'épisode suivant (guide anti-coupure : à 75 % de
     * l'épisode en cours). Le lien est demandé une seule fois, puis les
     * premières secondes de l'épisode descendent sur le disque :
     * l'enchaînement se fait sans écran noir ni coupure.
     */
    private fun maybePrefetchNext() {
        if (nextPrepared || nextCmd.isBlank()) return
        if (binding.errorText.visibility == View.VISIBLE) return
        val exo = player ?: return
        val duration = exo.duration
        if (duration <= 0L) return
        val remaining = duration - exo.currentPosition
        if (remaining <= 1_000L) return
        // Stalker : un appel de trop peut invalider le lien en cours, on
        // garde la fenêtre courte de 20 s. Les autres sources préparent plus
        // tôt, et de toute façon à 75 % de l'épisode.
        val reached75 = exo.currentPosition * 4L >= duration * 3L
        val sourceRisk = repo.store.sourceMode == Store.MODE_STALKER
        val ready = if (sourceRisk) remaining <= 20_000L
        else reached75 || remaining <= 240_000L
        if (!ready) return
        nextPrepared = true
        TimingLog.log("lecture: préparation de l'épisode suivant · reste ${remaining / 1000}s")
        lifecycleScope.launch {
            val cmd = nextCmd
            val targetId = nextId
            val url = repo.resolveEpisode(cmd, nextNumber)
            if (url.isNotBlank() && nextCmd == cmd) {
                nextUrl = url
                TimingLog.log("lecture: lien de l'épisode suivant prêt")
                if (repo.store.vodCache && !LiveDvr.isHls(url)) {
                    val nextCacheKey = if (targetId.isNotBlank()) "vod:$targetId" else url
                    // Clé USB : l'épisode suivant est préchargé plus large (100 Mo)
                    // pour absorber les coupures de 18 h à 00 h.
                    val nextBytes = if (PopcornProxy.isUsbBacked(applicationContext)) {
                        100L * 1024L * 1024L
                    } else {
                        24L * 1024L * 1024L
                    }
                    val written = withContext(Dispatchers.IO) {
                        PopcornProxy.prefetchNextEpisode(
                            applicationContext,
                            url,
                            nextCacheKey,
                            nextBytes
                        )
                    }
                    TimingLog.log("lecture: ${written / (1024 * 1024)} Mo de l'épisode suivant préchargés (Popcorn)")
                }
            }
        }
    }

    /**
     * Croissance de la réserve pendant les 60 premières secondes de lecture.
     *
     * C'est la mesure qui dira, après un essai sur l'appareil, si le tampon
     * natif d'ExoPlayer se remplit vraiment (avance qui monte jusqu'à la cible)
     * ou s'il reste bloqué par un flux à fenêtre courte — et si les coupures
     * diminuent pour autant. Les coupures elles-mêmes sont datées par
     * [logStreamHealth] et par la reprise après mise en tampon.
     */
    private fun trackBufferGrowth(exo: ExoPlayer) {
        if (bufferTraceDone || playStartedAt <= 0L) return
        val now = System.currentTimeMillis()
        if (now < nextBufferSampleAt) return
        val elapsed = now - playStartedAt
        val aheadSec = ((exo.bufferedPosition - exo.currentPosition).coerceAtLeast(0L) / 1000L)
            .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        if (aheadSec > bufferTraceMax) bufferTraceMax = aheadSec
        if (elapsed >= 60_000L) {
            // Bilan : c'est cette ligne qu'il faudra comparer entre deux versions.
            bufferTraceDone = true
            TimingLog.log(
                "tampon: bilan après ${elapsed / 1000}s · max=${bufferTraceMax}s" +
                    " (${bufferTraceMax * 100 / reservePlan().startSec} % du départ)" +
                    " · coupures=${rebufferCount} · temps en tampon=${rebufferTotalMs / 1000}s" +
                    " · ${streamConfigLabel()} · «$streamLabel»"
            )
            return
        }
        TimingLog.log(
            "tampon: +${elapsed / 1000}s avance=${aheadSec}s" +
                (if (directMode && PopcornProxy.isRunning())
                    " · disque=${PopcornProxy.cachedAheadSeconds()}s" else "") +
                " · max=${bufferTraceMax}s · coupures=${rebufferCount} · «$streamLabel»"
        )
        // La réserve se remplit vite au début : échantillonnage serré, puis large.
        nextBufferSampleAt = now + if (elapsed < 30_000L) 2_000L else 10_000L
    }

    /** Mesure périodique de la lecture : c'est elle qui date les coupures. */
    /**
     * Bilan de la session : relances, gels et coupures de tampon. Une ligne
     * toutes les 5 minutes et à la fermeture, pour comparer deux essais sans
     * relire tout le journal.
     */
    private fun logSessionSummary() {
        if (playStartedAt <= 0L) return
        val minutes = (System.currentTimeMillis() - playStartedAt) / 60_000L
        TimingLog.log(
            "bilan: ${minutes} min · relances=$reconnectTotal · gels=$freezeCount" +
                " · coupures tampon=$rebufferCount" +
                " · temps en tampon=${rebufferTotalMs / 1000}s" +
                " · «$streamLabel»"
        )
    }

    private fun logStreamHealth() {
        val exo = player ?: return
        val buffered = (exo.bufferedPosition - exo.currentPosition).coerceAtLeast(0L)
        val vf = exo.videoFormat
        val af = exo.audioFormat
        val vdc = exo.videoDecoderCounters
        val adc = exo.audioDecoderCounters
        TimingLog.log(
            "lecture: «$streamLabel» état=${playerStateName(exo.playbackState)}" +
                " · pos=${exo.currentPosition / 1000}s" +
                " · avance=${buffered / 1000}s" +
                " · débit=${if (estimatedBitsPerSec > 0L) formatBitrate(estimatedBitsPerSec) else "?"}" +
                " · ${streamConfigLabel()}"
        )
        TimingLog.log(
            "dec: vidéo=${vf?.sampleMimeType ?: "?"} ${vf?.width ?: 0}x${vf?.height ?: 0}" +
                " @${vf?.frameRate ?: 0f} · décodé=${vdc?.renderedOutputBufferCount ?: 0}" +
                " · perdu=${vdc?.droppedBufferCount ?: 0}" +
                " · audio=${af?.sampleMimeType ?: "?"} ${af?.channelCount ?: 0}ch" +
                " · underrun=${adc?.skippedOutputBufferCount ?: 0}"
        )
    }

    /**
     * Réglages appliqués au flux, pour comparer deux journaux. La « réserve »
     * est celle réellement donnée au lecteur (une seule occurrence) ; l'avance
     * mesurée à l'instant est écrite par [logStreamHealth], sous « avance ».
     */
    private fun streamConfigLabel(): String {
        val evening = repo.store.eveningMode || isEveningHours()
        val plan = reservePlan()
        val speed = player?.playbackParameters?.speed ?: (if (evening) 0.90f else 1f)
        return "tampon=${bufferSeconds()}s · retard=${effectiveRetardSec()}s · réserve=${plan.appliedSec}s" +
            (if (plan.memoryLimited) " (limitée par la mémoire, ${plan.wantedSec} s demandés)" else "") +
            " · départ=${plan.startSec}s · avance max=${plan.maxSec}s" +
            " · budget=${plan.budgetBytes / (1024 * 1024)} Mo" +
            " · fenêtre=${windowAheadMax / 1000}s" +
            (if (directMode && PopcornProxy.isRunning())
                " · disque=${PopcornProxy.cachedAheadSeconds()}s" else "") +
            " · vitesse=${formatSpeed(speed)}" +
            " · soirée=$evening · réseau=${networkLabel()}"
    }

    /** Vitesse de lecture appliquée, pour le journal (0.90×, 1.00×, 1.10×…). */
    /**
     * Point unique de réglage de la vitesse. Borne la vitesse entre 0,90× et
     * 1,00× : ni ralentissement sous 0,90×, ni accélération artificielle.
     * Journalise chaque changement réel.
     */
    private fun setSpeed(exo: ExoPlayer, speed: Float, reason: String) {
        val prev = exo.playbackParameters.speed
        val safe = speed.coerceIn(0.90f, 1.0f)
        if (speed < 0.90f - 0.0001f) {
            TimingLog.log(
                "vitesse: demande ${formatSpeed(speed)} refusée (< 0,90×) · motif=$reason" +
                    " · «$streamLabel»"
            )
        }
        exo.playbackParameters = PlaybackParameters(safe, 1.0f)
        if (kotlin.math.abs(prev - safe) >= 0.001f) {
            val ahead = (exo.bufferedPosition - exo.currentPosition).coerceAtLeast(0L) / 1000L
            val dvrAhead = LiveDvr.status()?.let { s ->
                val rate = if (s.rateKBps > 0L) s.rateKBps * 1024 else 1L
                ((s.bytesWritten - 0L) / rate).toInt()
            } ?: 0
            TimingLog.log(
                "vitesse: ${formatSpeed(prev)} -> ${formatSpeed(safe)} · motif=$reason" +
                    " · setSpeed/PlayerActivity · avance=${ahead}s · pos=${exo.currentPosition / 1000}s" +
                    " · dvr=${dvrAhead}s · «$streamLabel»"
            )
        }
    }

    private fun formatSpeed(speed: Float): String =
        "${String.format(java.util.Locale.US, "%.2f", speed)}×"

    /**
     * Plan de réserve unique pour tout le lecteur. Toute valeur de réserve,
     * de départ, d'avance maximale ou de budget doit passer par ici, afin que
     * le journal et la barre de préchargement ne divergent jamais.
     */
    private data class ReservePlan(
        val wantedSec: Int,
        val appliedSec: Int,
        val startSec: Int,
        val maxSec: Int,
        val budgetBytes: Long,
        val memoryLimited: Boolean,
    )

    private fun reservePlan(): ReservePlan {
        val bufferSec = bufferSeconds()
        val lowEnd = repo.store.lowEndMode || repo.store.ecoMode
        // Expansion de tampon réservée au mode soirée activé exprès dans les
        // réglages : le choix manuel de l'utilisateur (30, 60, 90, 120 s) est
        // toujours appliqué tel quel. Même sur Mi Box S, seul le budget mémoire
        // reste plafonné à 25 % du tas.
        val evening = repo.store.eveningMode && !repo.store.ecoMode
        var wantedSec = if (evening) maxOf(bufferSec, 90) else bufferSec
        // Le retard accepté (global ou propre au film / à la chaîne) demande
        // au moins la même réserve, en film comme en direct.
        val acceptedRetard = effectiveRetardSec()
        if (acceptedRetard > 0) {
            wantedSec = maxOf(wantedSec, acceptedRetard)
        }
        // Budget mémoire : 60 % du tas en mode normal (permet d'approcher les
        // 120 s demandés sur une box à 224 Mo), 25 % en mode mémoire limitée.
        // Un buffer choisi dans les réglages (60, 90, 120 s) passe avant ce
        // plafond : le journal montrait 60 s demandés mais 53 s appliqués.
        val rawHeapBudget = if (lowEnd && !repo.store.bufferExplicit) {
            Runtime.getRuntime().maxMemory() / 4
        } else {
            Runtime.getRuntime().maxMemory() * 3 / 5
        }
        val heapBudget = rawHeapBudget.coerceIn(48L * 1024 * 1024, 180L * 1024 * 1024)
        val maxBytes = minOf(wantedSec * BYTES_PER_SECOND, heapBudget)
        val appliedSec = (maxBytes / BYTES_PER_SECOND).toInt().coerceIn(20, wantedSec)
        return ReservePlan(
            wantedSec = wantedSec,
            appliedSec = appliedSec,
            startSec = minOf(appliedSec, START_RESERVE_SEC),
            maxSec = appliedSec * 2,
            budgetBytes = maxBytes,
            memoryLimited = appliedSec < wantedSec,
        )
    }

    /**
     * État du serveur vu par le tampon local, affiché sous le compte à rebours.
     * Il sépare une chaîne en panne d'un souci de la box.
     */
    private fun dvrServerLabel(): String {
        val st = LiveDvr.status() ?: return ""
        val code = st.upstreamCode
        return when {
            code == 401 || code == 403 ->
                "Serveur : accès refusé (HTTP $code) · ${httpMeaning(code)}"
            st.bytesWritten == 0L && st.error != null ->
                "Serveur : ${st.error}" +
                    (if (code > 0) " · ${httpMeaning(code)}" else "")
            st.rateKBps > 0L ->
                "Serveur : HTTP $code · ${httpMeaning(code)}" +
                    " · ${st.rateKBps} Ko/s" +
                    (if (st.reconnects > 0) " · ${st.reconnects} reconnexion(s)" else "")
            else -> "Serveur : réponse en attente"
        }
    }

    /**
     * Signification courte d'un code HTTP. Elle dit si le problème vient du
     * serveur ou du lien, sans obliger à chercher le code ailleurs.
     */
    private fun httpMeaning(code: Int): String = when (code) {
        200 -> "flux correct"
        204 -> "aucun contenu"
        206 -> "flux partiel correct"
        301, 302, 307, 308 -> "lien déplacé"
        400 -> "requête refusée"
        401 -> "identifiants refusés"
        403 -> "accès interdit"
        404 -> "chaîne ou film introuvable"
        408 -> "serveur trop lent"
        410 -> "lien supprimé"
        416 -> "position demandée refusée"
        429 -> "trop de demandes"
        451 -> "blocage légal"
        500 -> "erreur du serveur"
        502 -> "passerelle du serveur en panne"
        503 -> "serveur indisponible"
        504 -> "serveur trop lent à répondre"
        in 400..499 -> "lien refusé"
        in 500..599 -> "panne du serveur"
        else -> ""
    }

    /**
     * Affichage du cache Popcorn (guide §9) : badge Auto-Amortisseur quand le
     * réseau ne couvre pas le flux, ligne de télémétrie, et paliers de vitesse
     * du bouclier du soir. Rien ne s'affiche pendant la lecture normale.
     */
    private fun updatePopcorn(exo: ExoPlayer) {
        // Badge soirée : mode, vitesse appliquée et retard accepté.
        if (eveningShield.active) {
            val spd = eveningShield.speed
            val eco = if (spd < 0.999f) " · Éco ${formatSpeed(spd)}" else " · ${formatSpeed(spd)}"
            binding.eveningBadge.text = "Soirée$eco · retard ${effectiveRetardSec()}s"
            binding.eveningBadge.visibility = View.VISIBLE
        } else {
            binding.eveningBadge.visibility = View.GONE
        }
        // Repli automatique : le proxy ne livre plus d'octets depuis quelques
        // secondes ou renvoie une erreur. Le film repart tout seul sur son
        // adresse d'origine, sans relancer la lecture à la main.
        if (popcornRecovering) return
        if (popcornOfflinePlayback && PopcornProxy.isRunning() &&
            PopcornProxy.offlineCacheExhausted()
        ) {
            showOfflineCacheEnd()
        }
        if (!popcornFallbackDone && popcornSourceUrl.isNotBlank() &&
            PopcornProxy.isRunning() && PopcornProxy.needsFallback()
        ) {
            val status = PopcornProxy.lastHttpStatus
            // Lien de stockage réellement expiré (401/403 confirmé par PopcornProxy) :
            // on vide le cache et on redemande un lien frais au portail.
            if (PopcornProxy.isAuthFailed() && isPopcornAuthExpired(status) && popcornAuthRetries < 2) {
                recoverPopcornAuth(exo)
                return
            }
            fallbackFromPopcorn(exo, PopcornProxy.fallbackReason())
            return
        }
        val running = PopcornProxy.isRunning()
        if (!running) {
            binding.popBadge.visibility = View.GONE
            binding.popTelemetry.visibility = View.GONE
            // Bouclier du soir sur le DIRECT via LiveDvr : comme un retard est
            // accepté, on ralentit très légèrement (0,94× → 0,60×, tonalité
            // audio préservée par Sonic) quand la réserve de l'anneau disque
            // diminue, afin d'éviter toute coupure entre 18 h et 00 h.
            if (eveningShield.active && !directMode && dvrLocalUrl.isNotBlank()) {
                val dvr = LiveDvr.status()
                if (dvr != null) {
                    val aheadSec = ((exo.bufferedPosition - exo.currentPosition).coerceAtLeast(0L)) / 1000.0
                    val totalAhead = aheadSec + dvr.aheadSeconds
                    val videoBps = (exo.videoFormat?.bitrate?.takeIf { it > 0 } ?: 0).toDouble()
                        .let { if (it > 0.0) it else estimatedBitsPerSec.toDouble() }
                    val videoMbps = if (videoBps > 0.0) videoBps / 1_000_000.0 else 3.5
                    val deficit = dvr.rateMbps > 0.0 && dvr.rateMbps < videoMbps * 0.95
                    // Pas de ralentissement artificiel sur le direct : la vitesse
                    // reste à 1,00×, le tampon DVR absorbe les variations.
                    eveningShield.onTick(
                        totalAhead,
                        deficit,
                        dvr.stalled,
                        rebufferCount,
                        smoothMode = repo.store.smoothPidSpeed
                    )
                }
            }
            return
        }
        // Fait décroître l'estimation EWMA quand le réseau devient muet.
        PopcornProxy.buffer.onTick(bufferFullPaused = PopcornProxy.bufferFullPaused)
        val duration = exo.duration
        if (duration > 0L) {
            PopcornProxy.setDuration(duration / 1000.0)
            PopcornProxy.updateViewerRatio(exo.currentPosition.coerceAtLeast(0L), duration)
        }
        val format = exo.videoFormat
        if (format != null && PopcornProxy.buffer.effectiveVideoBitrateBps <= 0.0) {
            val hevc = format.sampleMimeType?.contains("hevc", ignoreCase = true) == true ||
                format.codecs?.contains("hvc", ignoreCase = true) == true ||
                format.codecs?.contains("hev", ignoreCase = true) == true
            PopcornProxy.buffer.updateBitrateFromFormat(format.width, format.height, hevc)
        }
        val speedMbps = PopcornProxy.buffer.downloadMbps().toFloat()
        val videoMbps = PopcornProxy.buffer.videoMbps().toFloat()
        val deficit = PopcornProxy.buffer.isBandwidthDeficit()
        val waiting = binding.buffering.visibility == View.VISIBLE
        binding.popBadge.visibility = if (waiting && deficit) View.VISIBLE else View.GONE
        if (waiting && speedMbps > 0.05f) {
            binding.popTelemetry.visibility = View.VISIBLE
            binding.popTelemetry.text = StreamDiagnostics.telemetry(
                speedMbps,
                videoMbps,
                ((PopcornProxy.buffer.marginRatio() - 1.0) * 100.0).toInt(),
                exo.playbackParameters.speed
            )
        } else {
            binding.popTelemetry.visibility = View.GONE
        }
        // Conseil qualité intelligent : si un flux >= 1080p/4K reste sous 40 %
        // du débit vidéo requis pendant 15 s, suggère une version plus légère.
        val isHeavyVideo = (format?.width ?: 0) >= 1900 || streamLabel.contains("4K", ignoreCase = true)
        if (!bitrateAdviceShown && isHeavyVideo && !PopcornProxy.bufferFullPaused &&
            speedMbps > 0.05f && videoMbps > 1.5f && speedMbps < videoMbps * 0.40f
        ) {
            val nowMs = System.currentTimeMillis()
            if (lowBitrateSinceMs == 0L) lowBitrateSinceMs = nowMs
            else if (nowMs - lowBitrateSinceMs >= 15_000L) {
                bitrateAdviceShown = true
                Toast.makeText(
                    this,
                    "Débit faible (${"%.1f".format(speedMbps)}/${"%.1f".format(videoMbps)} Mbit/s) · préférez 720p/1080p",
                    Toast.LENGTH_LONG
                ).show()
                TimingLog.log("conseil: débit insuffisant pour «$streamLabel» (${"%.1f".format(speedMbps)}/${"%.1f".format(videoMbps)} Mbit/s)")
            }
        } else {
            lowBitrateSinceMs = 0L
        }
        // Bouclier du soir : la vitesse baisse seulement si la réserve baisse.
        if (eveningShield.active && directMode) {
            val aheadSec = ((exo.bufferedPosition - exo.currentPosition).coerceAtLeast(0L)) / 1000.0
            val diskSec = PopcornProxy.cachedAheadSeconds().toDouble()
            val zeroSpeed = !PopcornProxy.bufferFullPaused &&
                (PopcornProxy.buffer.downloadMbps() <= 0.05 || PopcornProxy.buffer.isStalled())
            val next = eveningShield.onTick(
                aheadSec + diskSec,
                deficit && !PopcornProxy.bufferFullPaused,
                zeroSpeed,
                rebufferCount,
                smoothMode = repo.store.smoothPidSpeed
            )
            if (next != null) {
                refillSpeed = next
                setSpeed(exo, next, "bouclier soirée")
                TimingLog.log(
                    "lecture: bouclier soirée à ${formatSpeed(next)} · avance=${(aheadSec + diskSec).toInt()}s" +
                        " · «$streamLabel»"
                )
            }
        }
    }

    /**
     * Repli automatique du cache Popcorn : le proxy ne livre plus d'octets ou
     * renvoie une erreur. Le lecteur repasse tout seul sur l'adresse d'origine
     * du film, à la position où il se trouvait.
     */
    private fun fallbackFromPopcorn(exo: ExoPlayer?, why: String) {
        val source = popcornSourceUrl
        if (source.isBlank() || popcornFallbackDone) return
        val player = exo ?: player ?: return
        popcornFallbackDone = true
        popcornSourceUrl = ""
        val position = player.currentPosition.coerceAtLeast(0L)
        PopcornProxy.stop()
        binding.popBadge.visibility = View.GONE
        binding.popTelemetry.visibility = View.GONE
        // L'attente de départ a déjà eu lieu : l'image revient tout de suite.
        startLeadHold = false
        startLeadSince = 0L
        startLeadStallSince = 0L
        startLeadDone = true
        binding.buffering.visibility = View.VISIBLE
        runCatching {
            player.setMediaItem(MediaItem.Builder().setUri(source).build(), position)
            player.prepare()
            player.playWhenReady = true
        }
        rebufferSince = 0L
        stallLastMove = System.currentTimeMillis()
        TimingLog.log(
            "lecture: repli sur l'adresse d'origine ($why)" +
                " · pos=${position / 1000}s · «$streamLabel»"
        )
        Toast.makeText(this, "Cache local arrêté : lecture directe", Toast.LENGTH_SHORT).show()
    }

    /** Vrai si le code HTTP indique un lien de stockage expiré (401/403). */
    private fun isPopcornAuthExpired(status: Int): Boolean = status == 401 || status == 403

    /**
     * Redemande un lien frais au portail, de façon bloquante. Appelé depuis un
     * thread réseau (proxy DVR / Popcorn) pour renouveler le lien sans couper
     * la lecture. Renvoie null si aucun lien frais n'est disponible.
     *
     * Les paramètres sont capturés par l'appelant au moment du démarrage de la
     * lecture : ils évitent de relire des champs de l'activité depuis un autre
     * thread, où leur valeur pouvait ne pas être encore visible.
     */
    private fun freshVodLinkBlocking(
        cmd: String = episodeCmd,
        number: Int = episodeNumber,
        id: String = vodId
    ): String? {
        TimingLog.log(
            "popcorn: lien frais demandé · cmd=${cmd.take(24)} · num=$number · id=$id"
        )
        fun fetch(): String = runCatching {
            kotlinx.coroutines.runBlocking {
                when {
                    number > 0 && cmd.isNotBlank() -> repo.resolveEpisode(cmd, number).ifBlank {
                        if (id.isNotBlank()) repo.resolveVodById(id) else ""
                    }
                    cmd.isNotBlank() -> repo.resolveVod(cmd).ifBlank {
                        if (id.isNotBlank()) repo.resolveVodById(id) else ""
                    }
                    id.isNotBlank() -> repo.resolveVodById(id)
                    else -> ""
                }
            }
        }.getOrNull().orEmpty()
        var fresh = fetch()
        // Si le lien est vide (session expirée), on rouvre la session puis on
        // redemande. Le @Volatile sur stalkerSession rend ce renouvellement
        // visible au thread de téléchargement.
        if (fresh.isBlank() && repo.store.sourceMode == Store.MODE_STALKER) {
            TimingLog.log("popcorn: lien vide · renouvellement de session")
            val renewed = runCatching {
                kotlinx.coroutines.runBlocking { repo.renewStalkerSession() }
            }.getOrDefault(false)
            TimingLog.log("popcorn: renouvellement ${if (renewed) "réussi" else "échoué"}")
            fresh = fetch()
        }
        // Un lien qui pointe encore sur une adresse réservée (127.0.0.1:1, localhost)
        // n'est pas un vrai flux : on le traite comme vide pour déclencher le
        // repli direct plutôt que de rejouer l'adresse morte.
        if (fresh.isNotBlank() && isReservedUrl(fresh)) {
            TimingLog.log("popcorn: lien réservé ignoré · ${fresh.take(60)}")
            fresh = ""
        }
        TimingLog.log(
            "popcorn: lien frais ${if (fresh.isBlank()) "vide" else "obtenu"} · ${fresh.take(60)}"
        )
        return fresh.ifBlank { null }
    }

    /** Vrai si l'adresse pointe sur la machine elle-même (127.0.0.1, localhost…). */
    private fun isReservedUrl(url: String): Boolean = PopcornProxy.isLoopbackUrl(url)

    /**
     * Le lien de stockage du cache Popcorn a expiré (401/403) : on vide le
     * cache disque, on renouvelle la session Stalker, on redemande un lien
     * frais et on redémarre le proxy pour repartir de la position courante.
     */
    private fun recoverPopcornAuth(exo: ExoPlayer) {
        popcornRecovering = true
        val position = exo.currentPosition.coerceAtLeast(0L)
        lifecycleScope.launch {
            try {
                if (repo.store.sourceMode == Store.MODE_STALKER) {
                    runCatching { repo.renewStalkerSession() }
                }
                var fresh = when {
                    episodeNumber > 0 -> repo.resolveEpisode(episodeCmd, episodeNumber)
                    episodeCmd.isNotBlank() -> repo.resolveVod(episodeCmd)
                    vodId.isNotBlank() -> repo.resolveVodById(vodId)
                    else -> ""
                }
                // Portail qui renvoie 127.0.0.1 / localhost : ce n'est pas un flux.
                if (fresh.isNotBlank() && isReservedUrl(fresh)) {
                    TimingLog.log("popcorn: lien frais réservé ignoré · ${fresh.take(60)}")
                    fresh = ""
                }
                if (fresh.isBlank()) {
                    // Pas de lien frais : on ne rejoue pas l'URL expirée.
                    // On arrête le proxy et on force ExoPlayer à sortir du
                    // cache (pas de blocs résiduels) puis on laisse le parcours
                    // normal redemander un lien ou afficher une erreur.
                    PopcornProxy.stop()
                    popcornSourceUrl = ""
                    popcornFallbackDone = true
                    exo.stop()
                    TimingLog.log(
                        "lecture: aucun lien frais · proxy arrêté · «$streamLabel»"
                    )
                    if (!retryThroughPortal(401)) scheduleReconnect("lien frais indisponible")
                    return@launch
                }
                val cacheKey = if (vodId.isNotBlank()) "vod:$vodId" else fresh
                // resume = false : le cache disque est vidé pour ne pas réutiliser
                // les blocs liés à l'ancienne URL signée. PopcornProxy.start()
                // arrête déjà la session précédente.
                val session = PopcornProxy.start(
                    this@PlayerActivity,
                    fresh,
                    resume = false,
                    cacheKey = cacheKey
                )
                if (session != null) {
                    popcornSourceUrl = fresh
                    popcornUrlIssuedAtMs = System.currentTimeMillis()
                    popcornFallbackDone = false
                    popcornAuthRetries++
                    // Réinitialise l'horloge anti-gel pour laisser le temps au
                    // flux HTTP 206 de reprendre à la position sauvegardée.
                    val nowRenew = System.currentTimeMillis()
                    bufferingStart = nowRenew
                    stallLastMove = nowRenew
                    stallHold = false
                    startLeadHold = false
                    startLeadDone = true
                    runCatching {
                        exo.setMediaItem(MediaItem.Builder().setUri(session.localUrl).build(), position)
                        exo.prepare()
                        exo.playWhenReady = true
                    }
                    TimingLog.log(
                        "lecture: cache Popcorn renouvelé (lien frais) · pos=${position / 1000}s" +
                            " · «$streamLabel»"
                    )
                } else {
                    // Échec du proxy : lecture directe sur le lien frais.
                    popcornFallbackDone = true
                    popcornSourceUrl = ""
                    runCatching {
                        exo.setMediaItem(MediaItem.Builder().setUri(fresh).build(), position)
                        exo.prepare()
                        exo.playWhenReady = true
                    }
                    TimingLog.log(
                        "lecture: cache Popcorn indisponible · lecture directe" +
                            " · «$streamLabel»"
                    )
                }
            } catch (e: Exception) {
                TimingLog.log("lecture: échec renouvellement cache · ${e.message} · «$streamLabel»")
                // Abandon propre : on arrête le proxy sans rejouer l'URL expirée,
                // on vide les blocs résiduels, et on laisse le parcours normal
                // redemander un lien ou afficher une erreur.
                PopcornProxy.stop()
                popcornSourceUrl = ""
                popcornFallbackDone = true
                exo.stop()
                if (!retryThroughPortal(401)) scheduleReconnect("échec renouvellement")
            } finally {
                popcornRecovering = false
            }
        }
    }

    /** Délai laissé au tampon local pour donner sa première image (retard + marge). */
    private fun dvrFirstFrameTimeoutMs(): Long {
        val delay = if (dvrDelaySec > 0) {
            dvrDelaySec
        } else {
            repo.store.startRetardSec + LiveDvr.ANTI_CUT_RESERVE_SEC
        }
        return delay.coerceAtLeast(1) * 1000L + DVR_START_MARGIN_MS
    }

    /**
     * Barre de progression de l'attente. La cible est le seuil de démarrage
     * (30 s au plus), pas la réserve finale : la barre ne doit pas laisser
     * croire qu'il faut attendre 120 s avant la première image.
     */
    private fun updatePreloadUi(exo: ExoPlayer) {
        val plan = reservePlan()
        // Remplissage du tampon DVR local : on affiche le compte à rebours
        // restant, sans barre trompeuse. L'image figée reste visible.
        if (dvrLocalUrl.isNotBlank() && !firstFrameLogged) {
            val reserve = LiveDvr.ANTI_CUT_RESERVE_SEC
            val delay = if (dvrDelaySec > 0) dvrDelaySec else repo.store.startRetardSec + reserve
            val tampon = (delay - reserve).coerceAtLeast(0)
            val elapsed = if (dvrBufferingStart > 0L) {
                (System.currentTimeMillis() - dvrBufferingStart) / 1000L
            } else 0L
            val remaining = (delay - elapsed).coerceAtLeast(0L)
            val progress = (elapsed * 100L / delay.coerceAtLeast(1)).toInt().coerceIn(0, 100)
            binding.bufferingImage.visibility = View.VISIBLE
            binding.buffering.visibility = View.VISIBLE
            binding.preloadBar.visibility = View.VISIBLE
            binding.preloadBar.progress = progress
            val server = dvrServerLabel()
            binding.preloadText.text =
                "Départ dans $remaining s · tampon $tampon s + réserve $reserve s = $delay s" +
                    (if (server.isBlank()) "" else "\n$server")
            return
        }
        // Après la fin de l'attente de départ, on cache la barre et l'image
        // figée si le film est prêt, pour ne pas laisser un préchargement fantôme.
        if (!startLeadHold) {
            if (exo.playbackState == Player.STATE_READY) {
                binding.buffering.visibility = View.GONE
                binding.preloadBar.visibility = View.GONE
                // L'affiche ne disparaît qu'à la première image.
                if (!(directMode && !firstFrameLogged && vodPoster.isNotBlank())) {
                    binding.bufferingImage.visibility = View.GONE
                }
                return
            }
            // Film/série : l'affiche reste pendant le tampon initial, à la
            // place de l'image grise, jusqu'à la première image du flux.
            val posterWaiting = directMode && !firstFrameLogged && vodPoster.isNotBlank()
            if (posterWaiting) {
                if (binding.bufferingImage.drawable == null) showPreloadLogo()
                binding.bufferingImage.visibility = View.VISIBLE
            } else {
                // Pendant le buffering après la libération, on garde le cercle mais
                // on cache la barre trompeuse et l'image figée.
                binding.bufferingImage.visibility = View.GONE
            }
            binding.preloadBar.visibility = View.GONE
            return
        }
        // Attente de départ d'un film : la barre suit les 40 s réellement
        // attendues, sinon elle annonçait « prêt » bien avant la lecture.
        val target = if (startLeadHold) (startLeadMs() / 1000L).toInt() else plan.startSec
        if (target <= 0) return
        // Film/série : l'affiche reste derrière la barre de progression
        // pendant l'attente de départ ; elle disparaît dès la première image.
        if (startLeadHold && directMode && vodPoster.isNotBlank() && !firstFrameLogged) {
            if (binding.bufferingImage.drawable == null) showPreloadLogo()
            binding.bufferingImage.visibility = View.VISIBLE
            binding.buffering.visibility = View.VISIBLE
        }
        if (binding.buffering.visibility != View.VISIBLE) return
        // Pendant l'attente de départ d'un film/série : compte à rebours, comme
        // pour le direct, au lieu d'une barre trompeuse.
        if (startLeadHold) {
            if (!firstFrameLogged && directMode && vodPoster.isNotBlank()) {
                if (binding.bufferingImage.drawable == null) showPreloadLogo()
                binding.bufferingImage.visibility = View.VISIBLE
            }
            val elapsed = if (startLeadSince > 0L) {
                (System.currentTimeMillis() - startLeadSince) / 1000L
            } else 0L
            val targetSec = (startLeadMs() / 1000L).coerceAtLeast(1L)
            val remaining = ((startLeadWaitMs() / 1000L) - elapsed).coerceAtLeast(0L)
            val popcornActive = popcornSourceUrl.isNotBlank() && PopcornProxy.isRunning()
            if (popcornActive) {
                val diskSec = PopcornProxy.cachedAheadSeconds()
                val speed = PopcornProxy.buffer.downloadMbps()
                val need = PopcornProxy.buffer.videoMbps()
                binding.preloadBar.visibility = View.VISIBLE
                binding.preloadBar.progress = (diskSec * 100 / targetSec.toInt()).coerceIn(0, 100)
                val shieldTag = if (isEveningHours()) "Bouclier 18h-00h" else "Préchargement"
                val speedPart = if (speed > 0.05 && need > 0.05) {
                    " · ${"%.1f".format(speed)} / ${"%.1f".format(need)} Mbit/s"
                } else ""
                binding.preloadText.text =
                    "$shieldTag : $diskSec / $targetSec s$speedPart · OK pour lancer"
            } else {
                binding.preloadBar.visibility = View.GONE
                binding.preloadText.text = "Préchargement : $remaining s restants · OK pour lancer"
            }
            return
        }
        // Jamais de barre « Préchargement » sur une image qui joue.
        if (!startLeadHold && exo.playbackState != Player.STATE_BUFFERING) return
        val ahead = ((exo.bufferedPosition - exo.currentPosition).coerceAtLeast(0L) / 1000L)
            .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        binding.preloadBar.progress = (ahead * 100 / target).coerceIn(0, 100)
        binding.preloadText.text = if (ahead >= target) {
            "Réserve prête : ${ahead} s d'avance (objectif $target s)"
        } else {
            "Préchargement ${ahead} / ${target} s"
        }
    }

    /**
     * Sécurité anti-gel : quand l'avance réelle devient trop mince (serveur
     * lent, y compris à 0,90×), on met la lecture en pause le temps de
     * reconstruire la réserve au lieu de laisser l'image se figer ou de subir
     * des micro-coupures. La vitesse choisie est restaurée à la reprise.
     */
    private fun bufferSafety(exo: ExoPlayer) {
        if (directMode && catchupProgram != null) return
        if (exo.playbackState != Player.STATE_READY) return
        // Live (chaînes IPTV) : aucune modification de vitesse. La lecture
        // reste à 1,00× ; le tampon et le DVR absorbent les variations.
        if (!directMode) return
        val now = System.currentTimeMillis()
        val ahead = (exo.bufferedPosition - exo.currentPosition).coerceAtLeast(0L)
        val reserveMs = reservePlan().appliedSec.coerceAtLeast(1) * 1000L
        // Fenêtre courte : on retient la plus grande avance jamais atteinte par
        // ce flux. Elle mesure la « fenêtre » réellement disponible (un direct
        // HLS à 3 segments ne peut pas donner 30 s d'avance).
        if (ahead > windowAheadMax) windowAheadMax = ahead
        // Détection d'une fenêtre courte : après 30 s de lecture, si l'avance
        // maximale n'a jamais dépassé 30 s, le flux ne fournit pas plus. On
        // passe alors en ralentissement continu à 0,90× pour maximiser le
        // tampon disponible et éviter les coupures.
        // Direct amorti par LiveDvr : même si la rafale de départ a donné plus
        // de 30 s d'avance, un fournisseur qui coupe le flux toutes les 5 à
        // 20 s fait fondre cette avance jusqu'à 0 (journal 17 : 54 gels en
        // 10 min). Si l'avance tombe sous 20 s après 30 s de lecture, on
        // passe aussi en vitesse adaptative, avant que la réserve ne fonde.
        val liveBuffered = directMode || dvrLocalUrl.isNotBlank()
        // Les 30 s se comptent après la première image : le remplissage du
        // tampon DVR (30 à 40 s avant l'image) ne compte pas comme du jeu.
        val playedMs = if (firstFrameAt > 0L) now - firstFrameAt else 0L
        if (!shortWindow && playedMs >= 30_000L &&
            (windowAheadMax in 1 until 30_000L || (liveBuffered && ahead < 20_000L))
        ) {
            shortWindow = true
            refillHold = false
            lastShortSpeedAt = now
            // Aucun ralentissement artificiel : on garde 1,00× et on laisse le
            // tampon se reconstituer par buffering si besoin.
            exo.playbackParameters = PlaybackParameters(1.0f, 1.0f)
        }
        if (refillHold) {
            val growing = exo.bufferedPosition > refillLastBuffered
            if (growing) refillStillSince = now
            refillLastBuffered = exo.bufferedPosition
            val enough = ahead >= minOf(15_000L, reserveMs / 2).coerceAtLeast(10_000L)
            // On ne reprend la vitesse normale que quand la réserve est
            // réellement reconstituée. Un serveur bloqué (pas de données
            // depuis 10 s) ne justifie pas de reprendre à 1,00× : on garde le
            // ralentissement pour éviter les coupures en chaîne.
            val stalled = refillStillSince > 0L && now - refillStillSince >= 10_000L
            // On ne reprend jamais à 1,00× sur un blocage amont : on garde le
            // ralentissement tant que la réserve n'est pas réellement reconstituée.
            if (enough) {
                refillHold = false
                refillCooldownUntil = now + 20_000L
                exo.playbackParameters = PlaybackParameters(1.0f, 1.0f)
                exo.playWhenReady = true
                binding.buffering.visibility = View.GONE
                TimingLog.log(
                    "lecture: " + (if (stalled && !enough) "ralentissement sans effet (fenêtre courte)"
                    else "réserve reconstituée à ${ahead / 1000}s") +
                        " · reprise à ${formatSpeed(refillSpeed)}" +
                        " · avance=${ahead / 1000}s · «$streamLabel»"
                )
            }
            return
        }
        if (shortWindow) {
            if (!shortWindowLogged) {
                shortWindowLogged = true
                TimingLog.log(
                    "lecture: fenêtre courte détectée (${windowAheadMax / 1000}s)" +
                        " · ralentissement continu à 0,90× · «$streamLabel»"
                )
            }
            // Le ralentissement continu n'est appliqué qu'aux films/séries
            // (et au direct lorsqu'il est amorti par LiveDvr, où un retard est accepté).
            val safeSlow = directMode || dvrLocalUrl.isNotBlank()
            if (safeSlow) {
                // Aucun ralentissement artificiel : maintien à 1,00×.
                // Si la réserve devient trop basse, on met en buffering
                // (pause) plutôt que de ralentir la lecture.
                if (ahead < 10_000L && exo.isPlaying) {
                    exo.playWhenReady = false
                    binding.buffering.visibility = View.VISIBLE
                    TimingLog.log(
                        "lecture: réserve basse (${ahead / 1000}s) · buffering à 1,00×" +
                            " · «$streamLabel»"
                    )
                } else if (ahead >= 15_000L && !exo.isPlaying && refillHold.not()) {
                    exo.playWhenReady = true
                    exo.playbackParameters = PlaybackParameters(1.0f, 1.0f)
                }
            }
            return
        }
        if (guardDisabled) return
        // Rien à faire tant que la lecture n'a pas démarré (préchargement initial).
        if (!exo.isPlaying) return
        if (now < refillCooldownUntil) return
        // Flux à fenêtre courte : si après 45 s de lecture la réserve n'a jamais
        // dépassé 8 s, une pause ne pourra jamais la reconstruire. On désarme le
        // garde-fou pour ce flux au lieu de figer l'image en boucle.
        if (now - playStartedAt >= 45_000L && windowAheadMax in 1 until REFILL_FLOOR_MS * 2) {
            guardDisabled = true
            TimingLog.log(
                "lecture: fenêtre courte (avance max ${windowAheadMax / 1000}s)" +
                    " · garde-fou désactivé · «$streamLabel»"
            )
            return
        }
        if (ahead >= REFILL_FLOOR_MS) return
        refillHold = true
        refillSince = now
        refillStillSince = now
        refillLastBuffered = exo.bufferedPosition
        refillSpeed = exo.playbackParameters.speed
        // Pas de ralentissement artificiel : on met en buffering (pause) le
        // temps de reconstituer la réserve, puis on reprend à 1,00×.
        refillSpeed = 1.0f
        exo.playWhenReady = false
        exo.playbackParameters = PlaybackParameters(1.0f, 1.0f)
        binding.buffering.visibility = View.VISIBLE
        // L'image continue : un simple badge, pas la barre de préchargement,
        // sinon elle reste affichée par-dessus le film.
        binding.zapBadge.text = "Réserve basse · buffering"
        binding.zapBadge.visibility = View.VISIBLE
        handler.removeCallbacks(hideZapRunnable)
        handler.postDelayed(hideZapRunnable, 4000L)
        TimingLog.log(
            "lecture: avance basse (${ahead / 1000}s) · buffering à 1,00×" +
                " · vitesse précédente=${formatSpeed(refillSpeed)} · «$streamLabel»"
        )
    }

    /** Tampon choisi dans « Lecture » : 30, 60, 90 ou 120 s de marge. */
    private fun bufferSeconds(): Int = when (repo.store.bufferLevel) {
        0 -> 30
        2 -> 90
        3 -> 120
        else -> 60
    }

    /** Type de réseau actif, pour distinguer une coupure Wi-Fi d'une coupure serveur. */
    private fun networkLabel(): String {
        val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return "?"
        val network = manager.activeNetwork ?: return "hors ligne"
        val caps = manager.getNetworkCapabilities(network) ?: return "inconnu"
        val label = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile"
            else -> "autre"
        }
        val kbps = caps.linkDownstreamBandwidthKbps
        return if (kbps > 0) "$label ${kbps / 1000} Mb/s" else label
    }

    private fun uriHost(url: String): String =
        runCatching { URL(url).host.orEmpty() }.getOrDefault("")

    private fun playerStateName(state: Int): String = when (state) {
        Player.STATE_IDLE -> "arrêt"
        Player.STATE_BUFFERING -> "chargement"
        Player.STATE_READY -> "lecture"
        Player.STATE_ENDED -> "fin"
        else -> "état $state"
    }

    private fun tune(position: Int, showZap: Boolean = true) {
        if (list.isEmpty()) return
        if (showZap) liveFallbackTriedIds.clear()
        if (directMode) leaveDirectMode()
        authAttempts = 0
        failoverAttempts = 0
        hideMenus()
        commitWatchTime()
        catchupProgram = null
        index = ((position % list.size) + list.size) % list.size
        val channel = list[index]
        current = channel
        repo.addRecent(channel.id)
        syncDecoders()

        binding.channelName.text = repo.displayName(channel)
        binding.channelMeta.text = "${channel.group} · ${index + 1}/${list.size}"
        binding.channelLogo.load(channel.logo.takeIf { it.isNotBlank() }) {
            placeholder(R.drawable.bg_logo)
            error(R.drawable.bg_logo)
        }

        updateFavoriteButton()
        updateProgramInfo()
        startWatchTimer()
        if (showZap) flashZap(channel)

        val external = repo.store.externalPlayer || repo.store.groupPref(channel.group).external
        if (external) {
            lifecycleScope.launch {
                val url = repo.streamUrl(channel)
                if (current?.id != channel.id) return@launch
                openExternalPlayer(this@PlayerActivity, url, channel.name)
                finish()
            }
            return
        }
        val token = ++playToken
        lifecycleScope.launch {
            val url = repo.streamUrl(channel)
            if (token != playToken) return@launch
            playUrl(url)
        }
    }

    private fun flashZap(channel: Channel) {
        val label = repo.displayName(channel)
        binding.zapBadge.text = label
        binding.zapBadge.visibility = View.VISIBLE
        handler.removeCallbacks(hideZapRunnable)
        handler.postDelayed(hideZapRunnable, 2000L)
    }

    private fun zap(delta: Int) {
        if (list.isEmpty()) return
        val target = index + delta
        val channel = list[((target % list.size) + list.size) % list.size]
        if (repo.isLocked(channel)) {
            Parental.gate(this, repo, channel) { tune(target) }
            return
        }
        tune(target)
    }

    private fun updateFavoriteButton() {
        val channel = current ?: return
        val favorite = repo.isFavorite(channel.id)
        binding.btnFavorite.text = if (favorite) "★ Favori" else "Favori"
        binding.btnFavorite.setTextColor(
            if (favorite) getColorCompat(R.color.accent) else getColorCompat(R.color.text)
        )
    }

    private fun getColorCompat(id: Int): Int =
        androidx.core.content.ContextCompat.getColor(this, id)

    private fun toggleFavorite() {
        val channel = current ?: return
        val added = repo.toggleFavorite(channel.id)
        updateFavoriteButton()
        Toast.makeText(
            this,
            if (added) "Ajouté aux favoris" else "Retiré des favoris",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun updateProgramInfo() {
        if (directMode) return
        val channel = current ?: return
        val replay = catchupProgram
        if (replay != null) {
            binding.nowTitle.text = replay.title
            binding.nowTime.text = "${formatTime(replay.start)} - ${formatTime(replay.stop)}"
            binding.progress.progress =
                (progressOf(replay.start, replay.stop, System.currentTimeMillis()) * 1000).toInt()
            binding.nextTitle.text = "Replay · ↑/↓ pour revenir au direct"
            return
        }
        val (now, next) = repo.nowNext(channel)
        binding.nowTitle.text = now?.title ?: getString(R.string.no_program)
        binding.nowTime.text =
            if (now != null) "${formatTime(now.start)} - ${formatTime(now.stop)}" else ""
        binding.progress.progress =
            if (now != null) (progressOf(now.start, now.stop, System.currentTimeMillis()) * 1000).toInt()
            else 0
        binding.nextTitle.text =
            if (next != null) "Ensuite · ${formatTime(next.start)}  ${next.title}"
            else ""
    }

    private fun updateRecordButton() {
        if (directMode) return
        val active = repo.store.activeRecPath.isNotBlank()
        binding.btnRecord.text = if (active) "■ Arrêter" else "● Enregistrer"
    }

    private fun toggleRecording() {
        if (repo.store.activeRecPath.isNotBlank() || RecordingService.running) {
            RecordingService.stop(this)
            Toast.makeText(this, R.string.recording_stopped, Toast.LENGTH_SHORT).show()
            handler.postDelayed({ updateRecordButton() }, 600L)
            return
        }
        val channel = current ?: return
        lifecycleScope.launch {
            val url = repo.streamUrl(channel)
            RecordingService.start(this@PlayerActivity, url, channel.name)
            Toast.makeText(this@PlayerActivity, R.string.recording_started, Toast.LENGTH_SHORT)
                .show()
        }
        handler.postDelayed({ updateRecordButton() }, 800L)
    }

    private fun showReplayDialog() {
        val channel = current ?: return
        if (!Catchup.available(channel)) {
            Toast.makeText(this, R.string.replay_unavailable, Toast.LENGTH_SHORT).show()
            return
        }
        val now = System.currentTimeMillis()
        val past = repo.programsFor(channel)
            .filter { it.stop <= now + 60_000L }
            .takeLast(14)
            .reversed()
        if (past.isEmpty()) {
            Toast.makeText(this, R.string.replay_no_program, Toast.LENGTH_SHORT).show()
            return
        }
        val labels = past.map { "${formatTime(it.start)}  ${it.title}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.replay_title))
            .setItems(labels) { _, which -> playCatchup(past[which]) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun playCatchup(program: Program) {
        val channel = current ?: return
        val url = repo.catchupUrl(channel, program)
        if (url.isNullOrBlank()) {
            Toast.makeText(this, R.string.replay_unavailable, Toast.LENGTH_SHORT).show()
            return
        }
        catchupProgram = program
        binding.channelMeta.text = "Replay · ${channel.group}"
        playUrl(url)
        updateProgramInfo()
        hideMenus()
    }

    private fun showOverlay() {
        overlayVisible = true
        quickVisible = false
        binding.quickBar.visibility = View.GONE
        binding.overlay.visibility = View.VISIBLE
        updateQuickLabels()
        binding.root.requestFocus()
        scheduleHideOverlay()
    }

    private fun toggleOverlay() {
        if (overlayVisible) hideMenus() else showOverlay()
    }

    private fun scheduleHideOverlay() {
        handler.removeCallbacks(hideOverlayRunnable)
        handler.postDelayed(hideOverlayRunnable, OVERLAY_TIMEOUT)
    }

    private fun isOverlayButtonFocused(): Boolean {
        val focus = currentFocus ?: return false
        return focus.id != R.id.root && focus.id != R.id.overlay
    }

    /** Pose le focus sur le premier bouton visible du menu (lecture ou film). */
    private fun focusOverlayActions() {
        val buttons = arrayOf(
            binding.btnCenterPlay,
            binding.btnCenterRew,
            binding.btnCenterFwd,
            binding.btnPause,
            binding.btnRew,
            binding.btnFavorite,
            binding.btnChannels,
            binding.btnTracks,
            binding.btnOptions
        )
        for (button in buttons) {
            if (button.visibility == View.VISIBLE && button.requestFocus()) return
        }
    }

    private fun openDrawer(recents: Boolean = false) {
        if (list.isEmpty()) {
            Toast.makeText(this, R.string.no_channels, Toast.LENGTH_SHORT).show()
            return
        }
        drawerVisible = true
        drawerRecents = recents
        hideMenus()
        drawerAll = if (recents) recentChannels() else list
        binding.drawerTitle.text = getString(
            if (recents) R.string.quick_history else R.string.channels
        )
        binding.drawerSearch.setText("")
        applyDrawerFilter("")
        binding.drawer.visibility = View.VISIBLE
        binding.drawerList.requestFocus()
    }

    /** Chaînes regardées récemment, dans l'ordre de l'historique. */
    private fun recentChannels(): List<Channel> {
        val byId = list.associateBy { it.id }
        val recents = repo.store.recents.mapNotNull { byId[it] }
        return recents.ifEmpty { list }
    }

    private fun applyDrawerFilter(query: String) {
        val rows = if (query.isBlank()) {
            drawerAll
        } else {
            val needle = normalizeName(query)
            drawerAll.filter { normalizeName(repo.displayName(it)).contains(needle) }
        }
        drawerAdapter.submit(
            rows.map { channel ->
                val info = if (repo.isLocked(channel)) "🔒" else channel.group
                ChannelRow(channel, info, repo.isFavorite(channel.id), repo.displayName(channel))
            }
        )
    }

    private fun closeDrawer() {
        drawerVisible = false
        drawerRecents = false
        binding.drawer.visibility = View.GONE
        // La lecture reprend sans faire réapparaître de menu.
        binding.root.requestFocus()
    }

    private fun openGuide() {
        val groupKey = current?.let { "g:${it.group}" } ?: listKey
        startActivity(
            Intent(this, GuideActivity::class.java)
                .putExtra(GuideActivity.EXTRA_GROUP, groupKey)
        )
    }

    private fun showChannelOptions() {
        val channel = current ?: return
        ChannelOptions.show(
            activity = this,
            repo = repo,
            channel = channel,
            onWatch = { },
            onChanged = {
                updateFavoriteButton()
                updateProgramInfo()
                updateRecordButton()
                if (repo.store.hiddenChannels.contains(channel.id)) finish()
            }
        )
    }

    private fun enterPip() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            Toast.makeText(this, "Mini-player indisponible sur cette version d'Android", Toast.LENGTH_SHORT).show()
            return
        }
        if (repo.store.ecoMode) {
            Toast.makeText(this, "Mini-player désactivé en mode économie", Toast.LENGTH_SHORT)
                .show()
            return
        }
        val params = PictureInPictureParams.Builder()
            .setAspectRatio(Rational(16, 9))
            .build()
        pipMode = true
        updatePipActions()
        val ok = runCatching { enterPictureInPictureMode(params) }.getOrDefault(false)
        if (!ok) {
            pipMode = false
            Toast.makeText(this, "Mini-player non pris en charge par l'appareil", Toast.LENGTH_SHORT).show()
        } else {
            player?.play()
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        pipMode = isInPictureInPictureMode
        binding.overlay.visibility = if (isInPictureInPictureMode) View.GONE else View.VISIBLE
        if (isInPictureInPictureMode) {
            overlayVisible = false
            binding.zapBadge.visibility = View.GONE
        } else {
            showOverlay()
        }
    }

    private fun showSleepTimer() {
        val labels = arrayOf("Désactivé", "15 min", "30 min", "45 min", "60 min", "90 min", "120 min")
        val minutes = intArrayOf(0, 15, 30, 45, 60, 90, 120)
        AlertDialog.Builder(this)
            .setTitle("Minuteur de mise en veille")
            .setItems(labels) { _, which ->
                handler.removeCallbacks(sleepRunnable)
                val value = minutes[which]
                if (value > 0) {
                    handler.postDelayed(sleepRunnable, value * 60_000L)
                    Toast.makeText(this, "Mise en veille dans $value min", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "Minuteur annulé", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun toggleSubtitles() {
        subtitlesEnabled = !subtitlesEnabled
        val exo = player ?: return
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !subtitlesEnabled)
            .build()
        Toast.makeText(
            this,
            if (subtitlesEnabled) "Sous-titres activés" else "Sous-titres désactivés",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun showTracksDialog() {
        val exo = player ?: return
        val labels = ArrayList<String>()
        val actions = ArrayList<() -> Unit>()

        val audioGroups = exo.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        audioGroups.forEach { group ->
            for (trackIndex in 0 until group.length) {
                if (!group.isTrackSupported(trackIndex)) continue
                labels.add("Audio · ${trackLabel(group.getTrackFormat(trackIndex), trackIndex)}")
                actions.add {
                    // Choix manuel : le choix automatique ne le remplace plus.
                    audioPickedByUser = true
                    exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                        .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, trackIndex))
                        .build()
                }
            }
        }

        val textGroups = exo.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
        labels.add("Sous-titres · Désactivés")
        actions.add {
            exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .build()
        }
        textGroups.forEach { group ->
            for (trackIndex in 0 until group.length) {
                if (!group.isTrackSupported(trackIndex)) continue
                val format = group.getTrackFormat(trackIndex)
                labels.add("Sous-titres · ${trackLabel(format, trackIndex)}")
                actions.add {
                    exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                        .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, trackIndex))
                        .build()
                    // Langue retenue pour les prochains films et épisodes.
                    format.language?.takeIf { it.isNotBlank() }?.let {
                        repo.store.subtitleLang = it
                        appliedSubtitleLang = it
                    }
                    subtitlesEnabled = true
                    Toast.makeText(
                        this@PlayerActivity,
                        "Sous-titres ${format.language ?: "activés"}",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }

        labels.add("Taille des sous-titres (${subtitleSizeLabel()})")
        actions.add {
            repo.store.subtitleSize = (repo.store.subtitleSize + 1) % 3
            applySubtitleSize()
            Toast.makeText(
                this@PlayerActivity,
                "Taille : ${subtitleSizeLabel()}",
                Toast.LENGTH_SHORT
            ).show()
        }
        labels.add("Charger un sous-titre (.srt)…")
        actions.add {
            runCatching {
                subtitlePicker.launch(arrayOf("application/x-subrip", "text/plain", "*/*"))
            }.onFailure {
                Toast.makeText(
                    this@PlayerActivity,
                    "Aucun gestionnaire de fichiers",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        if (labels.isEmpty()) {
            Toast.makeText(this, R.string.tracks_none, Toast.LENGTH_SHORT).show()
            return
        }

        AlertDialog.Builder(this)
            .setTitle(R.string.tracks)
            .setItems(labels.toTypedArray()) { _, which -> actions[which].invoke() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun subtitleSizeLabel(): String = when (repo.store.subtitleSize) {
        0 -> "petite"
        2 -> "grande"
        else -> "normale"
    }

    private fun trackLabel(format: Format, index: Int): String =
        format.label ?: format.language ?: "Piste ${index + 1}"

    private fun cycleResizeMode() {
        resizeIndex = (resizeIndex + 1) % resizeModes.size
        binding.playerView.resizeMode = resizeModes[resizeIndex]
        repo.store.resizeMode = resizeIndex
        Toast.makeText(this, resizeLabels[resizeIndex], Toast.LENGTH_SHORT).show()
    }

    private fun appendNumber(digit: String) {
        numberBuffer += digit
        binding.zapBadge.text = numberBuffer
        binding.zapBadge.visibility = View.VISIBLE
        handler.removeCallbacks(hideZapRunnable)
        handler.removeCallbacks(numberAction)
        handler.postDelayed(numberAction, 1800L)
    }

    /**
     * Pas de déplacement d'une pression : un appui bref avance de [Store.skipSec],
     * et maintenir la touche accélère progressivement (comme YouTube).
     */
    private fun seekStep(repeat: Int): Long {
        val base = repo.store.skipSec.coerceIn(5, 120).toLong()
        val factor = when {
            repeat >= 24 -> 12
            repeat >= 12 -> 6
            repeat >= 4 -> 3
            else -> 1
        }
        return base * factor * 1000L
    }

    private fun seekBy(deltaMs: Long) {
        val exo = player ?: return
        val duration = exo.duration
        var position = (exo.currentPosition + deltaMs).coerceAtLeast(0L)
        if (duration > 0L) position = position.coerceAtMost(duration)
        exo.seekTo(position)
        updateDirectProgress()
        showSeekBadge(position, duration, deltaMs)
        scheduleHideOverlay()
    }

    /** HUD de déplacement : position visée et pas appliqué (⏪ 10 s, ⏩ 1 min…). */
    private fun showSeekBadge(position: Long, duration: Long, deltaMs: Long) {
        val amount = abs(deltaMs) / 1000L
        val label = if (amount >= 60L) "${amount / 60L} min" else "$amount s"
        val direction = if (deltaMs >= 0L) "⏩" else "⏪"
        binding.zapBadge.text = buildString {
            append(formatDuration(position))
            if (duration > 0L) append(" / ${formatDuration(duration)}")
            append("\n$direction $label")
        }
        binding.zapBadge.visibility = View.VISIBLE
        handler.removeCallbacks(hideZapRunnable)
        handler.postDelayed(hideZapRunnable, 1200L)
    }

    /** Barre de progression et compteur temps pour un film ou un épisode. */
    private fun updateDirectProgress() {
        val exo = player ?: return
        val position = exo.currentPosition.coerceAtLeast(0L)
        val duration = exo.duration
        if (!progressTracking) {
            if (duration > 0L) {
                val max = duration.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                if (binding.progress.max != max) binding.progress.max = max
                binding.progress.progress = position.coerceAtMost(max.toLong()).toInt()
            } else {
                if (binding.progress.max != 1000) binding.progress.max = 1000
                binding.progress.progress = 0
            }
            binding.nowTime.text = if (duration > 0L) {
                "${formatDuration(position)} / ${formatDuration(duration)}"
            } else {
                formatDuration(position)
            }
        }
    }

    /**
     * Fin d'un film ou d'un épisode téléchargé : le fichier hors-ligne est
     * effacé si le réglage « Supprimer après lecture » est actif.
     */
    private fun endOfflinePlayback() {
        if (!repo.store.vodDeleteAfterWatch) return
        val id = vodId
        if (id.isBlank() || !OfflineDownloads.isDownloaded(this, id)) return
        OfflineDownloads.remove(this, id)
        Toast.makeText(this, "Téléchargement supprimé après lecture", Toast.LENGTH_SHORT).show()
    }

    /**
     * Point de reprise d'un film ou d'un épisode après une relance : la position
     * la plus avancée connue, pour ne pas repartir du début sur une coupure.
     */
    private fun reconnectPosition(): Long {
        val current = player?.currentPosition?.coerceAtLeast(0L) ?: 0L
        val known = maxOf(current, lastGoodPosition)
        if (known > 5_000L) return known
        val stored = if (vodId.isNotBlank()) repo.store.vodPosition(vodId) else 0L
        return if (stored > 5_000L) stored else 0L
    }

    /** Mémorise la position pour que « Reprendre la lecture » reprenne vraiment. */
    private fun saveVodPosition() {
        if (!directMode || vodId.isBlank()) return
        val exo = player ?: return
        val position = if (exo.currentPosition > 0L) exo.currentPosition else lastGoodPosition
        val duration = exo.duration
        if (duration > 0L) repo.store.setVodDuration(vodId, duration)
        when {
            duration > 0L && position >= duration - 15_000L ->
                repo.store.setVodPosition(vodId, 0L)
            position > 20_000L -> repo.store.setVodPosition(vodId, position)
        }
    }

    /**
     * Note l'instant de la coupure du direct. Il sert à reprendre la lecture au
     * même endroit après la relance, au lieu de sauter au bord du direct.
     */
    private fun markLiveCut() {
        if (directMode) return
        if (liveCutAt == 0L) liveCutAt = System.currentTimeMillis()
    }

    /**
     * Direct : on garde toujours au moins 40 s de retard, et la durée perdue
     * quand une coupure a été plus longue. Le tampon déjà chargé reste utile et
     * l'image repart en arrière au lieu du bord du direct. Un petit badge
     * affiche le retard. Le lecteur borne le retour au début de la fenêtre du
     * flux ; la mesure est écrite dans le journal.
     */
    private fun applyLiveRetard() {
        val exo = player ?: return
        liveRetardPending = false
        val delay = liveResumeDelayMs
        liveResumeDelayMs = 0L
        // Au moins 40 s de retard quand le réglage est actif. Une coupure plus
        // longue garde sa durée.
        val want = maxOf(delay, startRetardMs())
        if (want < 2_000L) return
        if (!exo.isCurrentMediaItemSeekable) {
            // Pas de fenêtre : on ralentit pour accumuler une petite marge locale.
            // Avec le tampon DVR local, le retard est déjà tenu par l'anneau et
            // la vitesse adaptative s'en charge : pas de ralentissement temporaire
            // qui écraserait ensuite la vitesse choisie par un retour à 1,00×.
                        TimingLog.log(
                "lecture: direct non déplaçable · retard de ${want / 1000}s non appliqué" +
                " · vitesse maintenue à 1,00× · «$streamLabel»"
            )
            return
        }
        // Retour en arrière de la durée voulue. Le lecteur borne lui-même la
        // position au début de la fenêtre gardée par le flux.
        val target = (exo.currentPosition - want).coerceAtLeast(0L)
        if (target >= exo.currentPosition - 1_000L) {
            TimingLog.log(
                "lecture: direct au tout début · retard de ${want / 1000}s non appliqué" +
                    " · «$streamLabel»"
            )
            return
        }
        retardMeasurePending = true
        exo.seekTo(target)
        TimingLog.log(
            "lecture: retour en arrière de ${want / 1000}s dans le direct" +
                (if (delay > 0L) " (coupure de ${delay / 1000}s)" else " (retard de départ)") +
                " · «$streamLabel»"
        )
    }

    /**
     * Lit le retard réellement obtenu après le retour en arrière : la fenêtre
     * du flux peut être plus courte que la durée demandée.
     */
    private fun measureRetard() {
        val exo = player ?: return
        retardMeasurePending = false
        val offset = exo.currentLiveOffset
        if (offset == C.TIME_UNSET || offset <= 0L) {
            TimingLog.log(
                "lecture: retard non mesurable (flux sans fenêtre en arrière)" +
                    " · «$streamLabel»"
            )
            return
        }
        showRetardBadge(offset)
        TimingLog.log(
            "lecture: direct en retard de ${offset / 1000}s (fenêtre gardée)" +
                " · «$streamLabel»"
        )
    }

    /**
     * Capture la première image réellement décodée par le lecteur (surface) pour
     * l'utiliser comme image figée lors des prochains préchargements.
     */
    private fun captureRenderedFrame() {
        val view = binding.playerView.videoSurfaceView ?: return
        if (view.width <= 0 || view.height <= 0) return
        val bmp = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        if (view is android.view.TextureView) {
            val b = view.bitmap
            if (b != null) {
                capturedFirstFrame = b
            }
            return
        }
        if (view is android.view.SurfaceView && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            runCatching {
                android.view.PixelCopy.request(view, bmp, { result ->
                    if (result == android.view.PixelCopy.SUCCESS) {
                        capturedFirstFrame = bmp
                    }
                }, handler)
            }
        }
    }

    /**
     * Logo de la chaîne en cours, affiché pendant le préchargement du direct
     * à la place de l'image grise.
     */
    private fun showPreloadLogo() {
        val img = binding.bufferingImage
        img.visibility = View.VISIBLE
        // Film ou série : son affiche ; direct : le logo de la chaîne.
        val logo = if (directMode) vodPoster else current?.logo.orEmpty()
        if (logo.isBlank()) {
            img.scaleType = ImageView.ScaleType.CENTER_CROP
            img.setImageResource(R.drawable.bg_logo)
            return
        }
        // Le logo garde ses proportions au centre, sans être agrandi plein écran.
        img.scaleType = ImageView.ScaleType.FIT_CENTER
        img.load(logo) {
            placeholder(R.drawable.bg_logo)
            error(R.drawable.bg_logo)
            crossfade(false)
        }
    }

    /** Première image du flux, affichée en plein écran à la place du logo. */
    private fun showFrozenFrame(bmp: Bitmap) {
        val img = binding.bufferingImage
        img.scaleType = ImageView.ScaleType.CENTER_CROP
        img.setImageBitmap(bmp)
    }

    /**
     * Extrait le premier plan décodé d'un flux vidéo pour l'afficher comme
     * image figée pendant le préchargement. Renvoie null en cas d'échec.
     */
    private fun extractFirstFrame(url: String): Bitmap? {
        if (url.isBlank()) return null
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(url, emptyMap())
            // Essai 1 : image clé la plus proche de 0.
            retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                // Essai 2 : image clé à 1 s si la première est vide.
                ?: retriever.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST)
                // Essai 3 : toute image la plus proche de 0.
                ?: retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST)
        } catch (e: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    /** Retard effectif (chaîne/film ou global) choisi dans les réglages, en ms (0 à 90 s). */
    private fun startRetardMs(): Long = effectiveRetardSec() * 1000L

    /** Attente maximale pour l'avance de départ d'un film : la même valeur, 40 s au plus. */
    private var liveFallbackTriedIds = HashSet<String>()

    /**
     * Lance (ou annule) un pré-téléchargement « Préparer pour ce soir » du film
     * entier quand la place le permet, dans le cache Popcorn (USB si branché,
     * sinon eMMC).
     */
    private fun startEveningPrepFromPlayer() {
        if (eveningPrepRunning) {
            PopcornProxy.cancelEveningPrep()
            eveningPrepRunning = false
            Toast.makeText(this, "Préparation soirée annulée", Toast.LENGTH_SHORT).show()
            return
        }
        val url = popcornSourceUrl
        val key = if (vodId.isNotBlank()) "vod:$vodId" else url
        if (url.isBlank() || key.isBlank()) return
        eveningPrepRunning = true
        Toast.makeText(this, "Préparation soirée lancée (tout le film si la place le permet)…", Toast.LENGTH_SHORT).show()
        val durationNow = (player?.duration ?: 0L).coerceAtLeast(0L) / 1000.0
        lifecycleScope.launch(Dispatchers.IO) {
            val saved = PopcornProxy.prepareForEvening(
                context = this@PlayerActivity,
                url = url,
                cacheKey = key,
                targetBytes = Long.MAX_VALUE,
                title = streamLabel,
                vodId = vodId,
                cmd = episodeCmd,
                poster = vodPoster,
                durationSec = durationNow
            )
            withContext(Dispatchers.Main) {
                eveningPrepRunning = false
                val mb = saved / (1024L * 1024L)
                Toast.makeText(
                    this@PlayerActivity,
                    if (mb > 0L) "Prêt pour ce soir : $mb Mo en cache" else "Préparation interrompue",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    /**
     * Repli automatique FHD -> HEVC/HD -> SD -> autre playlist sur le direct
     * si une chaîne bloque en soirée.
     */
    private fun tryLowerQualityChannelFallback(): Boolean {
        if (directMode) return false
        val ch = current ?: return false
        fun qualityRank(name: String): Int {
            val u = name.uppercase()
            return when {
                u.contains("4K") || u.contains("UHD") || u.contains("2160") -> 4
                u.contains("FHD") || u.contains("1080") -> 3
                u.contains("HD") || u.contains("720") -> 2
                u.contains("SD") || u.contains("480") || u.contains("LOW") -> 1
                else -> 2
            }
        }
        fun isHevcName(name: String): Boolean {
            val u = name.uppercase()
            return u.contains("HEVC") || u.contains("H265") || u.contains("H.265")
        }
        fun baseKey(name: String): String = name.lowercase()
            .replace(Regex("\\b(4k|uhd|fhd|hd|sd|hevc|h265|1080p|720p|480p|low|hq|backup|fr|france)\\b"), " ")
            .replace(Regex("[^a-z0-9]+"), " ")
            .trim()
        val myRank = qualityRank(ch.name)
        val myBase = baseKey(ch.name)
        if (myBase.length < 2) return false
        liveFallbackTriedIds.add(ch.id)
        val preferHevc = isEveningHours() && repo.store.preferHevcEvening
        val hevcIdx = if (preferHevc) {
            list.indices.firstOrNull { idx ->
                val other = list[idx]
                other.id !in liveFallbackTriedIds &&
                    baseKey(other.name) == myBase &&
                    isHevcName(other.name) &&
                    qualityRank(other.name) <= myRank
            }
        } else null
        val candidateIdx = hevcIdx ?: list.indices.firstOrNull { idx ->
            val other = list[idx]
            other.id !in liveFallbackTriedIds &&
                baseKey(other.name) == myBase &&
                qualityRank(other.name) < myRank
        } ?: list.indices.firstOrNull { idx ->
            val other = list[idx]
            other.id !in liveFallbackTriedIds &&
                baseKey(other.name) == myBase &&
                qualityRank(other.name) <= myRank
        }
        if (candidateIdx != null) {
            val target = list[candidateIdx]
            liveFallbackTriedIds.add(target.id)
            TimingLog.log("live: repli qualité auto «${ch.name}» -> «${target.name}»")
            Toast.makeText(
                this,
                "Anti-coupure : bascule vers ${target.name}",
                Toast.LENGTH_SHORT
            ).show()
            handler.post { tune(candidateIdx, showZap = false) }
            return true
        }
        // Aucune variante dans la playlist active : tente les autres playlists en cache.
        if (repo.store.playlists.size > 1) {
            val triedSnapshot = HashSet(liveFallbackTriedIds)
            lifecycleScope.launch {
                val match = repo.findLiveFailoverChannel(ch.name, preferHevc, triedSnapshot)
                    ?: return@launch
                val (pl, other) = match
                val extKey = "ext:${pl.id}:${other.id}"
                if (!liveFallbackTriedIds.add(extKey)) return@launch
                TimingLog.log("live: repli multi-IPTV (${pl.displayName()}) «${ch.name}» -> «${other.name}»")
                Toast.makeText(
                    this@PlayerActivity,
                    "Repli ${pl.displayName()} : ${other.name}",
                    Toast.LENGTH_SHORT
                ).show()
                playUrl(other.url)
            }
            return true
        }
        return false
    }

    private fun startLeadWaitMs(): Long = startLeadMs().coerceAtMost(START_RETARD_MAX_MS)

    /** Avance de départ demandée + bonus de pré-buffer (plafonnée à 90 s). */
    private fun startLeadMs(): Long {
        val base = startRetardMs()
        val bonus = prebufferBonusMs()
        if (base <= 0L && bonus <= 0L) return 0L
        return (base + bonus).coerceAtMost(90_000L)
    }

    /**
     * Petit pré-buffer supplémentaire avant la 1re image en heures chargées,
     * ou si le profil CDN prévoit moins de 1,2× le débit requis.
     */
    private fun prebufferBonusMs(): Long {
        if (!directMode) return 0L
        if (offlinePlaybackActive()) return 0L
        val ratio = predictedRatioFor(currentUrl)
        val slow = ratio != null && ratio < 1.2
        return if (slow || repo.store.eveningMode || isEveningHours()) 10_000L else 0L
    }

    private fun offlinePlaybackActive(): Boolean =
        popcornOfflinePlayback || (PopcornProxy.isRunning() && PopcornProxy.isOfflineCacheOnly())

    /** Débit prévu pour l'hôte à cette heure / débit requis du flux (null si inconnu). */
    private fun predictedRatioFor(url: String): Double? {
        val host = uriHost(url)
        if (host.isBlank()) return null
        val hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        val est = com.novatv.player.playback.CdnHourlyProfile(repo.store.cdnHourlyRaw)
            .estimateMbps(host, hour) ?: return null
        val need = maxOf(PopcornProxy.buffer.videoMbps(), 3.5)
        return est / need
    }

    /** Message de fin du cache préchargé (hors-ligne), affiché une seule fois. */
    private fun showOfflineCacheEnd() {
        if (offlineEndToastShown) return
        offlineEndToastShown = true
        val mb = if (vodId.isNotBlank()) {
            (PopcornProxy.preparedEveningBytes(this, "vod:$vodId") / (1024L * 1024L))
                .coerceAtLeast(1L)
        } else 0L
        val message = if (mb > 0L) {
            "Fin des $mb Mo préchargés — reconnectez Internet pour continuer"
        } else {
            "Fin du cache préchargé — reconnectez Internet pour continuer"
        }
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        binding.buffering.visibility = View.GONE
        TimingLog.log("lecture: $message · «$streamLabel»")
    }

    /**
     * Film/série : attend l'avance choisie au tout début, avant de montrer la
     * première image. L'avance absorbe les coupures.
     */
    private fun startLead(exo: ExoPlayer) {
        if (!startLeadHold) return
        val popcornActive = popcornSourceUrl.isNotBlank() && PopcornProxy.isRunning()
        // Le préchargement sur disque (VodCache) gère lui-même la fin de l'attente
        // lorsqu'il n'y a pas de PopcornProxy.
        if (!popcornActive && repo.store.vodCache && !LiveDvr.isHls(currentUrl)) return
        val exoAhead = (exo.bufferedPosition - exo.currentPosition).coerceAtLeast(0L)
        val diskAhead = if (popcornActive) PopcornProxy.cachedAheadSeconds() * 1000L else 0L
        val ahead = maxOf(exoAhead, diskAhead)
        val now = System.currentTimeMillis()
        val waited = now - startLeadSince
        // Sortie rapide : si l'avance n'augmente plus (cachée à 0 après une
        // reprise Popcorn, serveur muet…), on démarre au lieu d'attendre
        // jusqu'à 70 s devant l'affiche.
        if (ahead > startLeadLastAheadMs) {
            startLeadLastAheadMs = ahead
            startLeadStallSince = now
        } else if (startLeadStallSince == 0L) {
            startLeadStallSince = startLeadSince
        }
        val stalled = startLeadStallSince > 0L && now - startLeadStallSince >= START_LEAD_STALL_MS
        // Auto Soirée élastique : si la ligne dépasse largement le bitrate vidéo
        // (>= 1,25×) et qu'on a déjà >= 15 s d'avance, inutile d'attendre 60-90 s.
        val fastEnough = popcornActive && repo.store.autoEveningRetard &&
            !repo.store.hasRetardOverride(currentRetardKey()) &&
            ahead >= 15_000L && PopcornProxy.buffer.ratio() >= 1.25
        if (!fastEnough && !stalled && ahead < startLeadMs() && waited < startLeadWaitMs()) {
            if (directMode && vodPoster.isNotBlank() && !firstFrameLogged) {
                if (binding.bufferingImage.drawable == null) showPreloadLogo()
                binding.bufferingImage.visibility = View.VISIBLE
            }
            binding.buffering.visibility = View.VISIBLE
            return
        }
        startLeadHold = false
        // Réinitialise l'horloge du chien de garde pour ne pas reconnecter
        // en plein préchargement après la libération de l'attente.
        bufferingStart = 0L
        stallLastMove = System.currentTimeMillis()
        exo.playWhenReady = true
        runCatching { exo.play() }
        binding.buffering.visibility = View.GONE
        binding.preloadBar.visibility = View.GONE
        // L'affiche ne disparaît qu'à la première image.
        if (!(directMode && !firstFrameLogged && vodPoster.isNotBlank())) {
            binding.bufferingImage.visibility = View.GONE
        }
        TimingLog.log(
            "lecture: départ avec ${ahead / 1000}s d'avance (attente ${waited / 1000}s)" +
                (if (stalled && ahead < startLeadMs()) " · aucune avance en ${START_LEAD_STALL_MS / 1000}s, départ direct"
                else if (ahead < startLeadMs()) " · avance incomplète, réseau lent" else "") +
                " · «$streamLabel»"
        )
    }

    /** Petit badge « Retard : N s » quand la lecture repart en arrière. */
    private fun showRetardBadge(delayMs: Long) {
        binding.zapBadge.text = "Retard : ${delayMs / 1000} s"
        binding.zapBadge.visibility = View.VISIBLE
        handler.removeCallbacks(hideZapRunnable)
        handler.postDelayed(hideZapRunnable, 4000L)
    }

    /**
     * Mode soirée : quand le flux propose plusieurs définitions, on garde la
     * plus légère. Un flux unique (souvent 1080p) n'est jamais touché, sinon
     * il ne resterait plus rien à lire.
     */
    private fun applyEveningLightTrack(tracks: androidx.media3.common.Tracks) {
        if (lightTrackApplied) return
        if (directMode) return
        if (repo.store.ecoMode || repo.store.lowEndMode) return
        if (!(repo.store.eveningMode || isEveningHours())) return
        if (repo.store.videoQuality != Store.QUALITY_AUTO) return
        val exo = player ?: return
        val group = tracks.groups.firstOrNull { it.type == C.TRACK_TYPE_VIDEO } ?: return
        if (group.length < 2) return
        val supported = (0 until group.length).filter { group.isTrackSupported(it) }
        if (supported.size < 2) return
        val withBitrate = supported.filter { group.getTrackFormat(it).bitrate > 0 }
        val pool = if (withBitrate.isNotEmpty()) withBitrate else supported
        val best = pool.minByOrNull { group.getTrackFormat(it).bitrate } ?: return
        lightTrackApplied = true
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, best))
            .build()
        val format = group.getTrackFormat(best)
        TimingLog.log(
            "lecture: soirée · définition la plus légère choisie" +
                (if (format.width > 0) " (${format.width}×${format.height})" else "") +
                (if (format.bitrate > 0) " · ${format.bitrate / 1000} kb/s" else "") +
                " · «$streamLabel»"
        )
    }

    /** Heures chargées : 18 h à minuit (inclus 18, exclus 00). */
    private fun isEveningHours(): Boolean {
        val hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        return hour in 18..23
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        // Touche lecture/pause de la télécommande : utile pour un film sans passer
        // par le menu.
        if (keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ||
            keyCode == KeyEvent.KEYCODE_HEADSETHOOK
        ) {
            togglePause()
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            when {
                drawerVisible -> closeDrawer()
                overlayVisible || quickVisible -> hideMenus()
                else -> finish()
            }
            return true
        }
        // Attente de chargement : OK force le départ de l'image, le cache
        // continue de se remplir derrière.
        if (!overlayVisible && !quickVisible &&
            (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER ||
                keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER)
        ) {
            val waiting = binding.buffering.visibility == View.VISIBLE && player?.isPlaying != true
            if (waiting) {
                continuousLoad?.forceStartPlayback()
                player?.playWhenReady = true
                return true
            }
        }

        // Menus du lecteur : depuis la vidéo, ↓/↑ amène le focus sur les boutons
        // (la racine occupant tout l'écran, les flèches ne trouvaient aucune cible
        // et le menu restait inaccessible) ; depuis les boutons, ↑ revient à la vidéo.
        if (overlayVisible && !quickVisible && !drawerVisible) {
            if (!isOverlayButtonFocused() &&
                (keyCode == KeyEvent.KEYCODE_DPAD_DOWN || keyCode == KeyEvent.KEYCODE_DPAD_UP)
            ) {
                focusOverlayActions()
                return true
            }
            if (isOverlayButtonFocused() && keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                binding.root.requestFocus()
                scheduleHideOverlay()
                return true
            }
        }

        if (!isOverlayButtonFocused() && !drawerVisible) {
            val repeat = event?.repeatCount ?: 0
            val step = seekStep(repeat)
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                    if (!overlayVisible && !directMode && repo.store.zapUpDown) {
                        zap(-1)
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT -> {
                    if (!overlayVisible && !directMode && repo.store.zapUpDown) {
                        zap(1)
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> {
                    if (directMode) {
                        seekBy(-step)
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                    if (directMode) {
                        seekBy(step)
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    toggleOverlay()
                    return true
                }
                KeyEvent.KEYCODE_MENU -> {
                    if (repo.store.menuOpensGuide) openGuide() else openDrawer()
                    return true
                }
            }
            if (!directMode && repo.store.numericZap &&
                keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9
            ) {
                appendNumber((keyCode - KeyEvent.KEYCODE_0).toString())
                return true
            }
        }

        if (overlayVisible || quickVisible) scheduleHideOverlay()
        return super.onKeyDown(keyCode, event)
    }
}
