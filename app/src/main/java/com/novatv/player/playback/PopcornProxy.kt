package com.novatv.player.playback

import android.content.Context
import android.util.Log
import androidx.media3.common.util.UnstableApi
import com.novatv.player.App
import com.novatv.player.util.TimingLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/**
 * Proxy local des films et séries (guide §1 à §3, version fiabilisée).
 *
 * ExoPlayer lit `http://127.0.0.1:<port>/vod/stream`. Le proxy télécharge le
 * film en blocs de 2 Mo dans le cache Popcorn sur le disque, et expose les
 * octets immédiatement au fur et à mesure de leur arrivée (plus d'attente d'un
 * bloc complet de 2 Mo avant la première image).
 *
 * Corrections clés :
 * - Réponses HTTP conformes (200 sans Range, 206 avec Content-Range valide,
 *   support strict de `rangeEnd` et `HEAD`).
 * - Repositionnement instantané du téléchargement lors d'une reprise ou d'un
 *   seek (au lieu de rester bloqué à l'octet 0).
 * - Vérification stricte de `response.isSuccessful` (jamais d'erreur HTML
 *   écrite dans le cache vidéo).
 * - Reconnexion silencieuse en cas d'EOF prématuré (`downOffset < totalBytes`)
 *   avec `Range: bytes=<offset>-`.
 * - Pas de tempête de reconnexions « burst reset » ni de double connexion
 *   agressive sur les comptes IPTV mono-connexion.
 */
@UnstableApi
object PopcornProxy {

    private const val TAG = "PopcornProxy"
    /** Taille d'un bloc du cache. */
    private const val BLOCK = VodBlockCache.BLOCK_SIZE
    /** Tampon de lecture réseau (512 Ko : moins d'appels disque sur Mi Box S). */
    private const val READ_BUFFER = 512 * 1024
    /** Débit minimal de référence si la vidéo n'a pas encore de bitrate (Mbit/s). */
    private const val REQUIRED_MBPS = 5.0
    /** Secondes consécutives sous 85 % du débit requis avant Smart Burst Reset (vionix_native). */
    private const val RESET_TICKS = 2
    /** Cooldown après 2 resets sans gain (vionix_native : 25 s, relais par Parallel Boost). */
    private const val RESET_COOLDOWN_MS = 25_000L
    /** Calibrateur adaptatif Micro-Burst Range (1 Mo / 2 Mo / 4 Mo / 8 Mo). */
    private val burstCalibrator = BurstSizeCalibrator()
    /** Nombre de workers parallèles max en mode Striping (3 en soirée, repli à 1 si 429/503). */
    @Volatile private var maxBoostWorkers = 3
    @Volatile private var activeHost = ""
    @Volatile private var lastProfileSaveAtMs = 0L
    @Volatile private var appRef: App? = null
    /** Renouvelle le lien signé (portail) sans arrêter la session ni vider le cache. */
    @Volatile private var refreshProvider: (() -> String?)? = null
    @Volatile private var needsFreshLink = false
    /** Cooldown du mode Micro-Burst après un refus HTTP temporaire (429/509). */
    private const val MICRO_BURST_COOLDOWN_MS = 30_000L
    /** Watchdog VOD (vionix_native) : coupe une socket figée après 6,5 s sans octet. */
    private const val VOD_WATCHDOG_SILENCE_MS = 6_500L
    /** Distance au-delà de laquelle un seek repositionne le téléchargement amont. */
    private const val SEEK_REPOSITION_THRESHOLD = 4L * 1024L * 1024L
    /** Une sonde de fin de fichier ne doit pas toucher la position de lecture. */
    private const val TAIL_PROBE_MAX = 80L * 1024L * 1024L
    /** Attente max avant d'envoyer les en-têtes HTTP initiaux (pour connaître Content-Length). */
    private const val HEADER_WAIT_MS = 6_000L
    /** Silence du serveur avant de considérer un repli nécessaire (ms). */
    private const val FALLBACK_SILENCE_MS = 25_000L
    /** Échecs consécutifs du téléchargement avant le repli. */
    private const val FALLBACK_FAILURES = 3
    /** Réserve disque en dessous de laquelle un repli est permis (s). */
    private const val FALLBACK_SAFE_SECONDS = 8
    /** Attente maximale dans streamFromCache avant de fermer la socket locale (ms). */
    private const val STREAM_WAIT_TIMEOUT_MS = 45_000L
    /** Délai de lecture amont : aligné sur vionix_native (35 s) pour ne pas couper un flux lent. */
    private const val UPSTREAM_READ_TIMEOUT_S = 35L

    /** Une session de lecture : adresse locale, taille du fichier si connue. */
    data class Session(val sourceUrl: String, val localUrl: String, val totalBytes: Long)

    /** Mesure du débit et décisions de tampon. */
    val buffer = AdaptiveBufferManager()

    @Volatile private var server: ServerSocket? = null
    @Volatile private var session: Session? = null
    @Volatile private var cache: VodBlockCache? = null
    @Volatile private var client: OkHttpClient? = null
    @Volatile private var scope: CoroutineScope? = null
    @Volatile private var downloadJob: Job? = null
    @Volatile private var boostJob: Job? = null
    @Volatile private var activeDownloadCall: okhttp3.Call? = null
    @Volatile private var authFailed: Boolean = false
    private val downloadGen = AtomicInteger(0)

    @Volatile private var stopped = true
    @Volatile private var rangeSupported = true
    @Volatile private var parallelBoostDisabled = false
    @Volatile private var boostFailures = 0
    @Volatile private var boostCooldownUntilMs = 0L
    @Volatile private var burstModeActive = false
    @Volatile private var burstCooldownUntilMs = 0L
    @Volatile private var forceFreshSocket = false
    @Volatile private var prefetchedNextCacheKey = ""
    @Volatile private var eveningPrepCacheKey = ""
    /** Appel HTTP de la préparation « Prêt ce soir » en cours, pour l'arrêter tout de suite. */
    @Volatile private var eveningPrepCall: okhttp3.Call? = null
    /** Lecture limitée au cache disque (mode « Prêt ce soir » hors-ligne). */
    @Volatile private var offlineCacheOnly = false
    /** Vrai quand la fin des blocs préchargés a été atteinte. */
    @Volatile private var offlineExhausted = false
    @Volatile private var eveningPrepCancel = false
    @Volatile private var downOffset = 0L
    /** Position réellement servie au lecteur sur la socket HTTP (backpressure). */
    @Volatile private var servedOffset = 0L
    /** Position réelle de lecture (éviction & secondes d'avance). */
    @Volatile private var viewerOffset = 0L
    @Volatile private var totalBytes = 0L
    @Volatile private var finished = false
    @Volatile private var headersReady = false
    @Volatile private var lastResetAt = 0L
    @Volatile private var preResetMbps = 0.0
    @Volatile private var uselessResets = 0
    @Volatile private var resetCheckPending = false
    /** Date du dernier octet reçu du serveur (ms). */
    @Volatile private var lastUpstreamAt = 0L
    /** Échecs consécutifs du téléchargement. */
    @Volatile private var downloadFailures = 0
    /** Vrai si le téléchargement est en pause volontaire car le cache disque est plein. */
    @Volatile var bufferFullPaused: Boolean = false
    /** Plafond de l'avance disque en secondes (buffer choisi) ; 0 = quota du cache. */
    @Volatile var diskAheadCapSec: Int = 0
        private set

    /** Règle le plafond d'avance disque depuis le lecteur (0 = quota du cache). */
    fun setDiskAheadCap(seconds: Int) {
        diskAheadCapSec = seconds.coerceAtLeast(0)
    }
    /** Vrai si le serveur ignore les plages : on arrête le téléchargement pour ne pas écraser le cache. */
    @Volatile private var rangeIgnored = false
    @Volatile var lastHttpStatus = 0
        private set
    @Volatile private var lastUpstreamError: String = ""
    @Volatile private var upstreamContentType: String = ""

    /** Durée de la session de lecture (s), pour estimer le débit du flux. */
    @Volatile var durationSec = 0.0
    /** Titre fourni au démarrage, écrit dans meta.json. */
    @Volatile private var sessionTitle = ""

    fun isRunning(): Boolean = !stopped && session != null

    /** Vrai si la session lit uniquement le cache disque (sans réseau). */
    fun isOfflineCacheOnly(): Boolean = offlineCacheOnly

    /** Vrai quand tous les blocs préchargés ont été servis. */
    fun offlineCacheExhausted(): Boolean = offlineExhausted

    /** Vrai si le cache Popcorn est posé sur une clé USB / stockage externe. */
    fun isUsbBacked(context: Context): Boolean = VodBlockCache.isUsbBacked(context)

    /** Vrai si un réseau avec accès Internet est actif. */
    fun hasNetwork(): Boolean = runCatching {
        val app = appRef ?: return@runCatching true
        val cm = app.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE)
            as? android.net.ConnectivityManager ?: return@runCatching true
        val caps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        caps?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }.getOrDefault(true)

    /** Vrai uniquement si le serveur a répondu HTTP 401/403 (lien expiré). */
    fun isAuthFailed(): Boolean = authFailed

    fun localUrl(): String = session?.localUrl.orEmpty()

    /** Octets encore disponibles devant le lecteur, sur le disque. */
    fun cachedAheadBytes(): Long = cache?.cachedAheadBytes() ?: 0L

    /** Secondes déjà prêtes sur le disque, d'après le débit estimé. */
    fun cachedAheadSeconds(): Int {
        val bitrate = buffer.effectiveVideoBitrateBps
        if (bitrate <= 0.0) {
            // Estimation prudente par défaut (3,5 Mbit/s) pour que le bouclier
            // soirée fonctionne même avant la détection du codec.
            val bytes = cachedAheadBytes()
            return if (bytes > 0L) (bytes * 8.0 / 3_500_000.0).toInt().coerceAtLeast(0) else 0
        }
        return (cachedAheadBytes() * 8.0 / bitrate).toInt().coerceAtLeast(0)
    }

    /** Vrai si l'adresse pointe sur la machine elle-même (pas un vrai flux). */
    fun isLoopbackUrl(url: String): Boolean {
        val host = runCatching { java.net.URL(url).host }.getOrNull().orEmpty()
            .lowercase(java.util.Locale.ROOT)
        return host == "127.0.0.1" || host == "localhost" || host == "::1" ||
            host == "0.0.0.0" || host.endsWith(".localhost")
    }

    /**
     * Avance disque maximale devant la lecture : le buffer choisi dans les
     * réglages (secondes converties avec le débit du film) s'il est réglé,
     * sinon le quota du cache.
     */
    private fun aheadLimitBytes(cache: VodBlockCache): Long {
        val capSec = diskAheadCapSec
        if (capSec <= 0) return cache.maxCacheBytes
        val bitrate = buffer.effectiveVideoBitrateBps.takeIf { it > 0.0 } ?: 3_500_000.0
        val capBytes = (capSec * bitrate / 8.0).toLong().coerceAtLeast(8L * 1024L * 1024L)
        return minOf(cache.maxCacheBytes, capBytes)
    }

    /**
     * Vrai si le cache ne peut plus nourrir la lecture : le serveur ne donne
     * plus d'octets depuis longtemps, ou il répond une erreur définitive, et la
     * réserve sur le disque est presque vide.
     */
    fun needsFallback(now: Long = System.currentTimeMillis()): Boolean {
        if (stopped || session == null) return false
        // Hors-ligne ou hôte coupé : jamais de repli réseau sur le cache local.
        if (offlineCacheOnly || !hasNetwork()) return false
        if (totalBytes > 0L && downOffset >= totalBytes) return false
        if (bufferFullPaused) return false
        if (cachedAheadSeconds() > FALLBACK_SAFE_SECONDS) return false
        val status = lastHttpStatus
        val refused = status == 401 || status == 403 || status == 404 ||
            status == 410 || status == 451 || status in 500..599
        if (refused && downloadFailures >= FALLBACK_FAILURES) return true
        val last = lastUpstreamAt
        return last > 0L && now - last >= FALLBACK_SILENCE_MS && downloadFailures >= 1
    }

    /** Raison du repli, en français, pour le journal. */
    fun fallbackReason(): String {
        val status = lastHttpStatus
        val cause = when {
            status > 0 && downloadFailures >= FALLBACK_FAILURES -> "serveur HTTP $status"
            lastUpstreamError.isNotBlank() -> lastUpstreamError
            lastUpstreamAt <= 0L -> "aucun octet reçu"
            else -> "plus d'octets depuis ${(System.currentTimeMillis() - lastUpstreamAt) / 1000}s"
        }
        return "$cause · réserve ${cachedAheadSeconds()}s"
    }

    /** Durée du média : sert à estimer le débit du flux et les secondes en cache. */
    fun setDuration(seconds: Double) {
        if (seconds <= 0.0) return
        durationSec = seconds
        val total = totalBytes
        if (total > 0L) buffer.updateBitrateFromLength(total, seconds)
        if (!offlineCacheOnly) {
            cache?.updateMeta { old ->
                old.copy(durationSec = seconds, totalBytes = if (total > 0L) total else old.totalBytes)
            }
        }
    }

    /** Écrit les métadonnées de lecture en ligne dans meta.json (type, extension, titre, durée). */
    private fun updateOnlineMeta(contentType: String = "", total: Long = 0L) {
        if (offlineCacheOnly) return
        val blockCache = cache ?: return
        val ct = contentType.substringBefore(';').trim().ifBlank { upstreamContentType.substringBefore(';').trim() }
        val ext = extFromContentType(ct).ifBlank { extFromUrl(session?.sourceUrl.orEmpty()) }
        blockCache.updateMeta { old ->
            old.copy(
                contentType = ct.ifBlank { old.contentType },
                ext = ext.ifBlank { old.ext },
                title = old.title.ifBlank { sessionTitle },
                sourceUrl = old.sourceUrl.ifBlank { session?.sourceUrl.orEmpty() },
                durationSec = if (durationSec > 0.0) durationSec else old.durationSec,
                totalBytes = if (total > 0L) total else old.totalBytes
            )
        }
    }

    /** Position de lecture convertie en octets, d'après durée et taille. */
    fun updateViewerRatio(positionMs: Long, durationMs: Long) {
        val total = totalBytes
        if (total <= 0L || durationMs <= 0L) return
        val bytes = (total.toDouble() * positionMs.toDouble() / durationMs.toDouble()).toLong()
        updateViewerPosition(bytes.coerceIn(0L, total - 1L))
    }

    /** Le lecteur a avancé : le cache ajuste sa position d'éviction. */
    fun updateViewerPosition(positionBytes: Long) {
        if (positionBytes <= 0L) return
        viewerOffset = positionBytes
        cache?.setPlayPosition(positionBytes)
        cache?.evictOldBlocks(positionBytes)
    }

    /**
     * Démarre une session de film ou de série. Renvoie l'adresse locale, ou
     * null si le proxy ne peut pas démarrer.
     */
    fun start(
        context: Context,
        url: String,
        durationSec: Double = 0.0,
        resume: Boolean = false,
        cacheKey: String = url,
        titleHint: String = "",
        offlineCacheOnly: Boolean = false,
        refreshUrl: (() -> String?)? = null
    ): Session? {
        stop()
        val offlineOnly = offlineCacheOnly || url.isBlank()
        if (url.isBlank() && !offlineCacheOnly) return null
        val app = context.applicationContext as? App ?: return null
        appRef = app
        this.offlineCacheOnly = offlineOnly
        offlineExhausted = false
        activeHost = if (url.isBlank()) "" else runCatching { java.net.URI(url).host.orEmpty().lowercase() }.getOrDefault("")
        this.durationSec = durationSec
        sessionTitle = titleHint
        refreshProvider = refreshUrl
        needsFreshLink = false
        client = app.repo.mediaClient().newBuilder()
            .readTimeout(UPSTREAM_READ_TIMEOUT_S, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
        buffer.reset(0.0)
        if (titleHint.isNotBlank()) buffer.updateBitrateHint(titleHint)
        lastHttpStatus = 0
        lastUpstreamError = ""
        upstreamContentType = ""
        authFailed = false
        rangeIgnored = false
        bufferFullPaused = false
        headersReady = false
        val keepNext = prefetchedNextCacheKey.takeIf { it.isNotBlank() && it != cacheKey }
        val keepPrep = eveningPrepCacheKey.takeIf { it.isNotBlank() && it != cacheKey }
        VodBlockCache.pruneOtherSessions(context, cacheKey, keepNext, keepPrep)
        finished = false
        rangeSupported = true
        parallelBoostDisabled = false
        val hourNow = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        val startupProfile = CdnHourlyProfile(app.repo.store.cdnHourlyRaw)
        val singleSocketHost = startupProfile.hostPrefersSingleSocket(activeHost)
        maxBoostWorkers = if (singleSocketHost) 1 else if (buffer.isPeakHours()) 3 else 2
        boostFailures = 0
        boostCooldownUntilMs = 0L
        // Hôte qui refuse les micro-bursts ou le multi-socket : un seul flux persistant.
        burstModeActive = buffer.isPeakHours() && !singleSocketHost &&
            startupProfile.hostAcceptsBurst(activeHost)
        burstCooldownUntilMs = 0L
        val initialBurst = startupProfile.recommendedBurstBytes(activeHost, hourNow)
        burstCalibrator.reset(initialBurst)
        lastProfileSaveAtMs = 0L
        forceFreshSocket = false
        uselessResets = 0
        resetCheckPending = false
        lastResetAt = 0L
        lastUpstreamAt = System.currentTimeMillis()
        downloadFailures = 0
        // Clé stable : le cache survit à un nouveau lien signé (Stalker).
        val blockCache = VodBlockCache.forUrl(context, cacheKey, 0L)
        val hasPrefetched = blockCache.getAvailableBytesFrom(0L) > 0L
        if (cacheKey == prefetchedNextCacheKey) prefetchedNextCacheKey = ""
        if (cacheKey == eveningPrepCacheKey) eveningPrepCacheKey = ""
        val cachedAhead = if (resume || hasPrefetched) blockCache.getAvailableBytesFrom(0L) else 0L
        if ((!resume && !hasPrefetched) || cachedAhead <= 0L) {
            if (offlineOnly) return null
            blockCache.clear()
            totalBytes = 0L
            downOffset = 0L
            servedOffset = 0L
            viewerOffset = 0L
        } else {
            totalBytes = blockCache.totalBytes
            if (upstreamContentType.isBlank()) upstreamContentType = blockCache.meta.contentType
            downOffset = cachedAhead
            servedOffset = 0L
            viewerOffset = 0L
            Log.i(TAG, "reprise du cache · $cachedAhead octets déjà sur le disque")
        }
        cache = blockCache
        val socket = runCatching {
            ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        }.getOrNull() ?: return null
        server = socket
        stopped = false
        val metaExt = blockCache.meta.ext.lowercase()
        val ext = when {
            metaExt == "mkv" -> "mkv"
            metaExt == "mp4" || metaExt == "m4v" -> "mp4"
            metaExt == "ts" -> "ts"
            metaExt == "avi" -> "avi"
            metaExt == "webm" -> "webm"
            url.contains(".mkv", ignoreCase = true) -> "mkv"
            url.contains(".mp4", ignoreCase = true) -> "mp4"
            url.contains(".m4v", ignoreCase = true) -> "mp4"
            url.contains(".ts", ignoreCase = true) -> "ts"
            url.contains(".avi", ignoreCase = true) -> "avi"
            url.contains(".webm", ignoreCase = true) -> "webm"
            else -> "mp4"
        }
        val local = "http://127.0.0.1:${socket.localPort}/vod/stream.$ext"
        val created = Session(url, local, 0L)
        session = created
        val job = SupervisorJob()
        val newScope = CoroutineScope(Dispatchers.IO + job)
        scope = newScope
        newScope.launch { acceptLoop(socket) }
        Log.i(TAG, "proxy démarré sur ${socket.localPort}")
        return created
    }

    /** Arrête le proxy et libère le port et les téléchargements. */
    fun stop() {
        stopped = true
        finished = true
        headersReady = true
        bufferFullPaused = false
        lastUpstreamAt = 0L
        downloadFailures = 0
        downloadGen.incrementAndGet()
        runCatching { server?.close() }
        server = null
        downloadJob?.cancel()
        boostJob?.cancel()
        runCatching { activeDownloadCall?.cancel() }
        activeDownloadCall = null
        cache?.close()
        downloadJob = null
        boostJob = null
        refreshProvider = null
        needsFreshLink = false
        authFailed = false
        offlineCacheOnly = false
        offlineExhausted = false
        scope = null
        session = null
    }

    private suspend fun acceptLoop(socket: ServerSocket) {
        while (!stopped && !socket.isClosed) {
            val connection = runCatching { socket.accept() }.getOrNull() ?: break
            (scope ?: return).launch { handle(connection) }
        }
    }

    /** Lit une requête HTTP et sert la plage demandée. */
    private suspend fun handle(connection: Socket) {
        runCatching {
            connection.soTimeout = STREAM_WAIT_TIMEOUT_MS.toInt()
            val input = connection.getInputStream().buffered()
            val reader = input.bufferedReader(Charsets.ISO_8859_1)
            val requestLine = reader.readLine() ?: return@runCatching
            val method = requestLine.substringBefore(' ').uppercase()
            var hasRange = false
            var rangeStart = -1L
            var rangeEnd = -1L
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isBlank()) break
                if (line.startsWith("Range:", ignoreCase = true)) {
                    hasRange = true
                    val value = line.substringAfter('=', "").trim()
                    val parts = value.split('-')
                    rangeStart = parts.getOrNull(0)?.trim()?.toLongOrNull() ?: 0L
                    rangeEnd = parts.getOrNull(1)?.trim()?.toLongOrNull() ?: -1L
                }
            }
            val out = connection.getOutputStream()
            val remote = session?.sourceUrl ?: return@runCatching
            val start = if (rangeStart >= 0L) rangeStart else 0L

            // Sonde de fin de fichier (MKV Cues / MP4 moov) : passe-plat direct,
            // sans annuler le téléchargement séquentiel démarré à l'octet 0.
            val tailProbe = !offlineCacheOnly && totalBytes > 0L &&
                start > 4L * 1024L * 1024L &&
                (totalBytes - start) < TAIL_PROBE_MAX &&
                start > servedOffset + 4L * 1024L * 1024L
            if (tailProbe && method != "HEAD") {
                TimingLog.log("popcorn: sonde fin $start/$totalBytes (cache préservé)")
                serveTail(out, start, rangeEnd, hasRange)
                return@runCatching
            }

            // Erreur 401/403 définitive : ne jamais relancer de boucles sur le
            // même lien mort ; répondre tout de suite pour que le lecteur
            // renouvelle le lien en < 1 s.
            if (authFailed) {
                writeError(out, if (lastHttpStatus in 400..599) lastHttpStatus else 401)
                return@runCatching
            }

            // Repositionne le téléchargement si le lecteur saute (reprise / seek)
            // à une position non présente dans le cache.
            val cachedAtStart = cache?.getAvailableBytesFrom(start) ?: 0L
            val farFromDownloader = cachedAtStart <= 0L &&
                abs(start - downOffset) > SEEK_REPOSITION_THRESHOLD
            if (offlineCacheOnly || remote.isBlank() || !hasNetwork()) {
                // Hors-ligne : uniquement le cache disque, aucune attente réseau
                // (pas de 6 s sur les en-têtes, pas de relances amont).
                headersReady = true
            } else {
                if (downloadJob?.isActive != true || farFromDownloader) {
                    if (farFromDownloader) {
                        Log.i(TAG, "seek repositionnement amont : $downOffset -> $start")
                    }
                    startDownloaderFrom(remote, start)
                }

                // Attend brièvement les en-têtes amont pour annoncer Content-Length
                // et permettre au lecteur de détecter la durée et le seek.
                if (!headersReady && totalBytes <= 0L) {
                    val deadline = System.currentTimeMillis() + HEADER_WAIT_MS
                    while (!stopped && !headersReady && totalBytes <= 0L &&
                        System.currentTimeMillis() < deadline
                    ) {
                        delay(40L)
                    }
                }
            }

            // Erreur définitive avant le premier octet : propager le code HTTP.
            if (finished && totalBytes <= 0L && cachedAtStart <= 0L && lastHttpStatus in 400..599) {
                writeError(out, lastHttpStatus)
                return@runCatching
            }

            // Hors-ligne : le lecteur voit exactement les octets préchargés
            // disponibles (il s'arrête proprement à la fin des 300 Mo).
            val total = if (offlineCacheOnly) {
                (cache?.getAvailableBytesFrom(0L) ?: 0L)
            } else totalBytes
            if (offlineCacheOnly && total <= 0L) {
                writeError(out, 416)
                return@runCatching
            }
            if (hasRange && rangeStart >= 0L) {
                if (total > 0L && start >= total) {
                    writeError(out, 416)
                    return@runCatching
                }
                val end = when {
                    rangeEnd >= start && total > 0L -> minOf(rangeEnd, total - 1L)
                    rangeEnd >= start -> rangeEnd
                    total > 0L -> total - 1L
                    else -> -1L
                }
                val length = if (end >= start) (end - start + 1L) else -1L
                val contentRange = if (end >= start) {
                    "bytes $start-$end/${if (total > 0L) total.toString() else "*"}"
                } else {
                    "bytes $start-*/${if (total > 0L) total.toString() else "*"}"
                }
                writeHeaders(out, 206, length, contentRange)
                if (method != "HEAD") {
                    streamFromCache(out, start, end)
                }
            } else {
                val length = if (total > 0L) total else -1L
                writeHeaders(out, 200, length, null)
                if (method != "HEAD") {
                    streamFromCache(out, 0L, if (total > 0L) total - 1L else -1L)
                }
            }
        }.onFailure { error ->
            if (!stopped) Log.w(TAG, "connexion: ${error.message}")
        }
        runCatching { connection.close() }
    }

    private fun writeHeaders(
        out: OutputStream,
        status: Int,
        length: Long,
        contentRange: String?
    ) {
        val local = session?.localUrl.orEmpty().lowercase()
        val realCt = upstreamContentType.substringBefore(';').trim()
        val mime = when {
            realCt.startsWith("video/") -> realCt
            local.endsWith(".mkv") -> "video/x-matroska"
            local.endsWith(".mp4") -> "video/mp4"
            local.endsWith(".ts") -> "video/mp2t"
            local.endsWith(".avi") -> "video/x-msvideo"
            local.endsWith(".webm") -> "video/webm"
            else -> "application/octet-stream"
        }
        val head = buildString {
            append("HTTP/1.1 ").append(status)
                .append(if (status == 206) " Partial Content" else " OK").append("\r\n")
            append("Content-Type: ").append(mime).append("\r\n")
            append("Accept-Ranges: bytes\r\n")
            if (!contentRange.isNullOrBlank()) {
                append("Content-Range: ").append(contentRange).append("\r\n")
            }
            if (length >= 0L) append("Content-Length: ").append(length).append("\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(head.toByteArray(Charsets.ISO_8859_1))
        out.flush()
    }

    private fun writeError(out: OutputStream, status: Int) {
        val reason = when (status) {
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            410 -> "Gone"
            416 -> "Range Not Satisfiable"
            429 -> "Too Many Requests"
            else -> "Bad Gateway"
        }
        val head = "HTTP/1.1 $status $reason\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.ISO_8859_1))
        out.flush()
    }

    /** Sert les octets du cache dès qu'ils sont écrits (sans attendre 2 Mo). */
    private suspend fun streamFromCache(out: OutputStream, start: Long, endInclusive: Long) {
        var cursor = start
        var waitedMs = 0L
        val chunk = ByteArray(READ_BUFFER)
        while (!stopped) {
            if (endInclusive >= 0L && cursor > endInclusive) break
            val available = cache?.getAvailableBytesFrom(cursor) ?: 0L
            if (available <= 0L) {
                if (offlineCacheOnly) {
                    offlineExhausted = true
                    break
                }
                if (finished || waitedMs >= STREAM_WAIT_TIMEOUT_MS) break
                if (totalBytes > 0L && cursor >= totalBytes) break
                delay(35L)
                waitedMs += 35L
                continue
            }
            waitedMs = 0L
            val remainingInRange = if (endInclusive >= 0L) (endInclusive - cursor + 1L) else Long.MAX_VALUE
            val want = minOf(available, chunk.size.toLong(), remainingInRange).toInt()
            val read = readFromCache(cursor, chunk, want)
            if (read <= 0) {
                if (finished) break
                delay(35L)
                continue
            }
            out.write(chunk, 0, read)
            out.flush()
            cursor += read
            servedOffset = cursor
            // Ne jamais faire croire que l'avance disque vaut 0 simplement parce
            // qu'ExoPlayer lit les premiers Mo en RAM avant de connaître durationSec.
            if (durationSec <= 0.0) {
                if (cursor > 80L * 1024L * 1024L) {
                    viewerOffset = cursor - 80L * 1024L * 1024L
                    cache?.setPlayPosition(viewerOffset)
                }
            }
        }
    }

    /** Lit [length] octets du cache à la position absolue [position] (descripteur persistant). */
    private fun readFromCache(position: Long, out: ByteArray, length: Int): Int {
        val blockCache = cache ?: return 0
        return blockCache.readBytes(position, out, length)
    }

    /** Sonde de fin de fichier : passe-plat direct, sans toucher au cache séquentiel. */
    private suspend fun serveTail(
        out: OutputStream,
        start: Long,
        end: Long,
        hasRange: Boolean
    ) {
        val http = client ?: return
        val remote = session?.sourceUrl ?: return
        val total = totalBytes
        val last = when {
            end >= start && total > 0L -> minOf(end, total - 1L)
            end >= start -> end
            total > 0L -> total - 1L
            else -> start + 8L * 1024L * 1024L - 1L
        }
        val request = Request.Builder()
            .url(remote)
            .header("Range", "bytes=$start-$last")
            .build()
        runCatching {
            http.newCall(request).execute().use { response ->
                lastHttpStatus = response.code
                if (!response.isSuccessful && response.code != 206) {
                    writeError(out, response.code)
                    return@use
                }
                val body = response.body ?: return@use
                val contentRange = "bytes $start-$last/${if (total > 0L) total.toString() else "*"}"
                writeHeaders(
                    out,
                    if (hasRange) 206 else 200,
                    body.contentLength(),
                    if (hasRange) contentRange else null
                )
                val input = body.byteStream()
                val chunk = ByteArray(READ_BUFFER)
                val deadline = System.currentTimeMillis() + 12_000L
                var remaining = last - start + 1L
                while (remaining > 0L && System.currentTimeMillis() < deadline) {
                    val toRead = minOf(chunk.size.toLong(), remaining).toInt()
                    val read = input.read(chunk, 0, toRead)
                    if (read <= 0) break
                    out.write(chunk, 0, read)
                    out.flush()
                    remaining -= read
                }
            }
        }
    }

    /** Démarre ou repositionne le téléchargement séquentiel à [startOffset]. */
    private fun startDownloaderFrom(url: String, startOffset: Long) {
        if (authFailed) return
        val current = scope ?: return
        val gen = downloadGen.incrementAndGet()
        downloadJob?.cancel()
        boostJob?.cancel()
        runCatching { activeDownloadCall?.cancel() }
        activeDownloadCall = null
        boostJob = null
        downOffset = startOffset
        finished = false
        rangeIgnored = false
        bufferFullPaused = false
        downloadJob = current.launch { downloadLoop(url, startOffset, gen) }
    }

    /**
     * Téléchargement en avant, bloc par bloc. S'arrête quand le cache est plein
     * devant la lecture, et reprend dès que le lecteur avance. Reconnecte
     * silencieusement en cas d'EOF prématuré ou de coupure réseau.
     */
    private suspend fun downloadLoop(url: String, initialOffset: Long, myGen: Int) {
        val http = client ?: return
        var failures = 0
        var offset = initialOffset
        downOffset = offset
        var currentUrl = url
        var linkRefreshTries = 0
        var failedRefreshes = 0
        while (!stopped && downloadGen.get() == myGen) {
            if (needsFreshLink) {
                needsFreshLink = false
                val provider = refreshProvider
                val fresh = runCatching { provider?.invoke() }.getOrNull()
                if (!fresh.isNullOrBlank() && !isLoopbackUrl(fresh)) {
                    currentUrl = fresh
                    failedRefreshes = 0
                    TimingLog.log("popcorn: lien renouvelé · «$sessionTitle»")
                } else {
                    // Portail sans lien valide (vide ou 127.0.0.1) : deux essais
                    // suffisent, puis on s'arrête pour laisser le repli ou le
                    // message clair au lecteur au lieu de boucler.
                    failedRefreshes++
                    TimingLog.log(
                        "popcorn: lien non renouvelé ($failedRefreshes/2) · «$sessionTitle»"
                    )
                    if (failedRefreshes >= 2) {
                        lastUpstreamError = "lien frais indisponible"
                        authFailed = true
                        downloadFailures = maxOf(downloadFailures, FALLBACK_FAILURES)
                        finished = true
                        return
                    }
                }
            }
            if (rangeIgnored) {
                finished = true
                headersReady = true
                return
            }
            val blockCache = cache ?: return
            val maxAhead = aheadLimitBytes(blockCache)
            val anchor = maxOf(viewerOffset, 0L)
            if (offset - anchor >= maxAhead) {
                bufferFullPaused = true
                delay(250L)
                continue
            }
            bufferFullPaused = false
            val nowReq = System.currentTimeMillis()
            val burstSize = burstCalibrator.currentBytes
            val useMicroBurst = rangeSupported && burstModeActive &&
                nowReq >= burstCooldownUntilMs && totalBytes > 0L && offset < totalBytes
            val burstEnd = if (useMicroBurst) {
                minOf(offset + burstSize - 1L, totalBytes - 1L)
            } else -1L
            val burstMidOffset = if (useMicroBurst) offset + (burstEnd - offset + 1L) / 2L else -1L
            var burstStartMs = 0L
            var burstMidMs = 0L
            val request = Request.Builder()
                .url(currentUrl)
                .apply {
                    when {
                        useMicroBurst -> header("Range", "bytes=$offset-$burstEnd")
                        rangeSupported && offset > 0L -> header("Range", "bytes=$offset-")
                    }
                    // Force une nouvelle socket TCP après un burst reset ou en Micro-Burst
                    // pour contourner `limit_rate_after` et le bridage par flux.
                    if (forceFreshSocket || useMicroBurst) {
                        header("Connection", "close")
                    }
                }
                .build()
            forceFreshSocket = false
            var microBurstHitEnd = false
            var speedCheckAt = System.currentTimeMillis()
            var checkStart = offset
            val connStartBytes = offset
            var lastVodByteAt = speedCheckAt
            var intentionalReset = false
            var lowTicks = 0
            var activeCall: okhttp3.Call? = null
            runCatching {
                val call = http.newCall(request)
                activeCall = call
                activeDownloadCall = call
                val watchdog = (scope ?: return).launch {
                    while (!stopped && downloadGen.get() == myGen) {
                        delay(500L)
                        if (bufferFullPaused) {
                            lastVodByteAt = System.currentTimeMillis()
                            continue
                        }
                        val silence = System.currentTimeMillis() - lastVodByteAt
                        if (silence >= VOD_WATCHDOG_SILENCE_MS) {
                            Log.w(TAG, "[VOD_WATCHDOG] Silence ${silence}ms -> reconnexion 0ms à $downOffset")
                            if (refreshProvider != null) needsFreshLink = true
                            intentionalReset = true
                            runCatching { call.cancel() }
                            break
                        }
                    }
                }
                try {
                    call.execute().use { response ->
                    if (stopped || downloadGen.get() != myGen) return@use
                    lastHttpStatus = response.code
                    val contentType = response.body?.contentType()?.toString().orEmpty()
                    if (contentType.startsWith("video/", ignoreCase = true) && upstreamContentType.isBlank()) {
                        upstreamContentType = contentType
                    }
                    if (connStartBytes == initialOffset || !response.isSuccessful) {
                        TimingLog.log(
                            "popcorn: HTTP ${response.code} · ct=${contentType.substringBefore(';')} " +
                                "· offset=$offset · burst=$useMicroBurst · total=$totalBytes"
                        )
                    }
                    if (!response.isSuccessful && response.code != 206) {
                        val code = response.code
                        lastUpstreamError = "HTTP $code"
                        // Lien signé expiré : on en redemande un frais au portail et
                        // on continue sur le même cache, au lieu de laisser le lecteur
                        // se figer puis relancer toute la session.
                        if ((code == 401 || code == 403) && refreshProvider != null && linkRefreshTries < 3) {
                            linkRefreshTries++
                            needsFreshLink = true
                            lastHttpStatus = code
                            lastUpstreamError = "HTTP $code · renouvellement du lien"
                            TimingLog.log(
                                "popcorn: lien refusé (HTTP $code) · renouvellement $linkRefreshTries/3" +
                                    " · «$sessionTitle»"
                            )
                            throw IOException("HTTP $code")
                        }
                        if (code == 401 || code == 403 || code == 404 || code == 410 ||
                            code == 429 || code == 451 || code == 456 || code == 509
                        ) {
                            if (useMicroBurst && (code == 429 || code == 509 || code == 456)) {
                                // Le serveur limite les requêtes courtes : retour temporaire en flux continu.
                                burstModeActive = false
                                burstCooldownUntilMs = System.currentTimeMillis() + MICRO_BURST_COOLDOWN_MS
                                updateProfile { it.recordBurstRejected(activeHost) }
                                Log.w(TAG, "[MICRO_BURST] HTTP $code -> retour flux continu 30 s")
                                throw IOException("HTTP $code")
                            }
                            rangeSupported = false
                            parallelBoostDisabled = true
                            burstModeActive = false
                            downloadFailures += 1
                            headersReady = true
                            if (code == 404 || code == 410 || code == 451) {
                                finished = true
                                return
                            }
                            if (code == 401 || code == 403) {
                                // Court-circuite les retries sur cette URL morte :
                                // le lecteur renouvellera le lien immédiatement.
                                authFailed = true
                                downloadFailures = maxOf(downloadFailures, FALLBACK_FAILURES)
                                finished = true
                                return
                            }
                        }
                        throw IOException("HTTP $code")
                    }
                    if (contentType.contains("text/html", ignoreCase = true)) {
                        lastUpstreamError = "réponse HTML au lieu du flux"
                        downloadFailures = maxOf(downloadFailures, FALLBACK_FAILURES)
                        headersReady = true
                        finished = true
                        return
                    }
                    if (response.code == 200 && offset > 0L) {
                        // Le serveur ignore la plage Range : on n'écrase pas le cache existant.
                        rangeIgnored = true
                        rangeSupported = false
                        parallelBoostDisabled = true
                        headersReady = true
                        finished = true
                        Log.w(TAG, "serveur ignore les plages · téléchargement arrêté, cache conservé")
                        return@use
                    }
                    readTotal(response, offset)
                    updateOnlineMeta(contentType, totalBytes)
                    headersReady = true
                    failures = 0
                    downloadFailures = 0
                    linkRefreshTries = 0
                    lastUpstreamError = ""
                    val body = response.body ?: return@use
                    val stream = body.byteStream()
                    val chunk = ByteArray(READ_BUFFER)
                    burstStartMs = System.currentTimeMillis()
                    while (!stopped && downloadGen.get() == myGen) {
                        val curAnchor = maxOf(viewerOffset, 0L)
                        if (offset - curAnchor >= maxAhead) {
                            bufferFullPaused = true
                            lastVodByteAt = System.currentTimeMillis()
                            delay(200L)
                            continue
                        }
                        bufferFullPaused = false
                        // Saut de bloc complet déjà téléchargé par le worker parallèle (vionix_native).
                        if (rangeSupported && (offset % BLOCK) == 0L && blockCache.isBlockComplete(offset / BLOCK)) {
                            var skipIdx = offset / BLOCK
                            while (blockCache.isBlockComplete(skipIdx) && (totalBytes <= 0L || skipIdx * BLOCK < totalBytes)) {
                                skipIdx++
                            }
                            val nextOffset = if (totalBytes > 0L) minOf(skipIdx * BLOCK, totalBytes) else skipIdx * BLOCK
                            if (nextOffset > offset) {
                                Log.i(TAG, "[VOD_BOOST] Saut blocs complets $offset -> $nextOffset")
                                offset = nextOffset
                                downOffset = offset
                                intentionalReset = true
                                runCatching { call.cancel() }
                                break
                            }
                        }
                        val read = stream.read(chunk)
                        if (read <= 0) {
                            if (useMicroBurst && offset > burstEnd && (totalBytes <= 0L || offset < totalBytes)) {
                                microBurstHitEnd = true
                                break
                            }
                            if (totalBytes > 0L && offset < totalBytes) {
                                throw IOException("EOF prématuré à $offset/$totalBytes")
                            }
                            finished = true
                            return
                        }
                        blockCache.writeBytes(offset, chunk, 0, read)
                        offset += read
                        downOffset = offset
                        val nowByte = System.currentTimeMillis()
                        if (useMicroBurst && burstMidMs == 0L && offset >= burstMidOffset) {
                            burstMidMs = nowByte
                        }
                        lastUpstreamAt = nowByte
                        lastVodByteAt = nowByte
                        buffer.recordBytesDownloaded(read.toLong(), nowByte)
                        if (useMicroBurst && offset > burstEnd) {
                            microBurstHitEnd = true
                            val totalBurstBytes = (offset - connStartBytes).coerceAtLeast(1L)
                            val halfBytes = (burstMidOffset - connStartBytes).coerceAtLeast(1L)
                            val tailBytes = (offset - burstMidOffset).coerceAtLeast(1L)
                            val totalSec = ((nowByte - burstStartMs).coerceAtLeast(1L)) / 1000.0
                            val firstSec = if (burstMidMs > burstStartMs) (burstMidMs - burstStartMs) / 1000.0 else 0.0
                            val tailSec = if (burstMidMs > 0L && nowByte > burstMidMs) (nowByte - burstMidMs) / 1000.0 else 0.0
                            val overallMbps = totalBurstBytes * 8.0 / totalSec / 1_000_000.0
                            recordHourlySample(overallMbps, nowByte)
                            val firstMbps = if (firstSec > 0.0) halfBytes * 8.0 / firstSec / 1_000_000.0 else 0.0
                            val tailMbps = if (tailSec > 0.0) tailBytes * 8.0 / tailSec / 1_000_000.0 else 0.0
                            val adjusted = burstCalibrator.recordBurst(
                                firstHalfMbps = firstMbps,
                                tailHalfMbps = tailMbps,
                                overallMbps = overallMbps,
                                requiredMbps = maxOf(REQUIRED_MBPS, buffer.videoMbps())
                            )
                            if (adjusted != null) {
                                if (activeHost.isNotBlank()) {
                                    updateProfile { it.recordBurstAccepted(activeHost) }
                                }
                                val msg = "popcorn: micro-burst ajusté -> ${adjusted / (1024 * 1024)} Mo " +
                                    "(début ${"%.1f".format(firstMbps)} / fin ${"%.1f".format(tailMbps)} Mbit/s)"
                                Log.i(TAG, msg)
                                TimingLog.log(msg)
                            }
                            break
                        }
                        if (nowByte - speedCheckAt >= 1000L) {
                            val secs = (nowByte - speedCheckAt) / 1000.0
                            val mbps = (offset - checkStart) * 8.0 / secs / 1_000_000.0
                            speedCheckAt = nowByte
                            checkStart = offset
                            if (resetCheckPending && nowByte - lastResetAt >= 2_000L) {
                                resetCheckPending = false
                                if (mbps >= preResetMbps * 1.25 || mbps >= 8.0) {
                                    uselessResets = 0
                                } else {
                                    uselessResets++
                                    Log.i(TAG, "[VOD_BURST_RESET] inutile ($uselessResets/2)")
                                }
                            }
                            if (shouldBurstReset(mbps, offset - connStartBytes, nowByte)) {
                                lowTicks++
                                // Active le 2e worker parallèle dès 1s de déficit confirmé.
                                maybeStartBoost(currentUrl, myGen)
                                if (lowTicks >= RESET_TICKS) {
                                    lowTicks = 0
                                    lastResetAt = nowByte
                                    preResetMbps = mbps
                                    resetCheckPending = true
                                    intentionalReset = true
                                    forceFreshSocket = true
                                    if (rangeSupported && nowByte >= burstCooldownUntilMs) {
                                        burstModeActive = true
                                    }
                                    val msg = "popcorn: burst reset (${"%.2f".format(mbps)}/${"%.1f".format(maxOf(REQUIRED_MBPS, buffer.videoMbps()))} Mbit/s) · offset=$offset"
                                    Log.i(TAG, msg)
                                    TimingLog.log(msg)
                                    runCatching { call.cancel() }
                                    break
                                }
                            } else {
                                lowTicks = 0
                            }
                        }
                    }
                    }
                } finally {
                    watchdog.cancel()
                    if (activeDownloadCall === activeCall) activeDownloadCall = null
                    activeCall = null
                }
            }.onFailure { error ->
                if (stopped || downloadGen.get() != myGen) return
                headersReady = true
                if (intentionalReset) {
                    // Reconnexion fantôme 0 ms (vionix_native) : pas de pénalité ni de délai.
                    failures = 0
                    intentionalReset = false
                    return@onFailure
                }
                failures++
                downloadFailures++
                if (refreshProvider != null) needsFreshLink = true
                lastUpstreamError = error.message ?: error.javaClass.simpleName
                Log.w(TAG, "téléchargement: $lastUpstreamError (essai $failures)")
                TimingLog.log("popcorn: erreur $lastUpstreamError (http=$lastHttpStatus, essai $failures, offset=$offset)")
                val waitMs = if (failures <= 1) 0L
                else (400L * (1L shl (failures - 1).coerceAtMost(4)) + (50L..250L).random())
                    .coerceAtMost(8_000L)
                if (waitMs > 0L) delay(waitMs)
            }
            if (microBurstHitEnd && !stopped && downloadGen.get() == myGen) {
                failures = 0
                if (totalBytes > 0L && offset >= totalBytes) {
                    finished = true
                    return
                }
                continue
            }
            if (intentionalReset && !stopped && downloadGen.get() == myGen) {
                intentionalReset = false
                failures = 0
                activeCall?.cancel()
            }
        }
    }

    /** Taille du fichier, lue dans Content-Range ou Content-Length. */
    private fun readTotal(response: okhttp3.Response, requestOffset: Long) {
        if (totalBytes > 0L) return
        val contentRange = response.header("Content-Range").orEmpty()
        val fromRange = contentRange.substringAfterLast('/').trim().toLongOrNull() ?: 0L
        val cl = response.body?.contentLength() ?: -1L
        val length = when {
            fromRange > 0L -> fromRange
            cl > 0L && response.code == 206 -> requestOffset + cl
            cl > 0L -> cl
            else -> 0L
        }
        if (length > 0L) {
            totalBytes = length
            cache?.totalBytes = length
            if (durationSec > 0.0) buffer.updateBitrateFromLength(length, durationSec)
            session = session?.copy(totalBytes = length)
        }
    }

    /**
     * Smart Burst Reset V4 (vionix_native) : si un serveur Nginx `limit_rate_after`
     * bride la socket après 4 Mo à moins de 85 % du débit requis, on rouvre à
     * l'offset exact (0 ms) pour récupérer un nouveau burst. Après 2 resets sans
     * gain, cooldown de 25 s et relais par Parallel Boost.
     */
    private fun shouldBurstReset(mbps: Double, connectionBytes: Long, now: Long): Boolean {
        if (!rangeSupported) return false
        // Règle stricte vionix_native : ne jamais réinitialiser avant 4 Mo reçus
        // et 2 Mo de coussin devant le lecteur (évite les boucles 401/503 sur flux lent).
        if (connectionBytes < 4L * 1024L * 1024L) return false
        if (now - lastResetAt < 4_000L) return false
        if (uselessResets >= 2 && now < lastResetAt + RESET_COOLDOWN_MS) return false
        val cushionBytes = (downOffset - viewerOffset).coerceAtLeast(0L)
        if (cushionBytes < 2L * 1024L * 1024L) return false
        val required = maxOf(REQUIRED_MBPS, buffer.videoMbps())
        return mbps < required * 0.85
    }

    /** Mémorise le débit réel mesuré par (hôte CDN, heure) sans saturer le disque. */
    private fun recordHourlySample(mbps: Double, nowMs: Long) {
        if (activeHost.isBlank() || mbps <= 0.05) return
        if (nowMs - lastProfileSaveAtMs < 20_000L) return
        lastProfileSaveAtMs = nowMs
        val hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        updateProfile { it.record(activeHost, hour, mbps) }
    }

    /** Met à jour le profil CDN persistant (débit, capacités multi-socket / micro-burst). */
    private fun updateProfile(block: (CdnHourlyProfile) -> Unit) {
        val store = appRef?.repo?.store ?: return
        runCatching {
            val profile = CdnHourlyProfile(store.cdnHourlyRaw)
            block(profile)
            store.cdnHourlyRaw = profile.serialize()
        }
    }

    /**
     * Multi-connexion Range « Striping » (jusqu'à 3 sockets simultanées en soirée)
     * avec curseur atomique partagé, watchdog 6,5 s par socket, et repli auto à
     * 1 socket (cooldown 15/30/60 s) sur `429/503/509`.
     */
    private fun maybeStartBoost(url: String, myGen: Int) {
        if (offlineCacheOnly || parallelBoostDisabled || !rangeSupported || totalBytes <= 0L) return
        // Hôte connu pour refuser le multi-socket (ou déjà replié) : un seul flux persistant.
        if (maxBoostWorkers <= 1) return
        val now = System.currentTimeMillis()
        if (now < boostCooldownUntilMs) return
        if (!buffer.isBandwidthDeficit() && !buffer.isPeakHours()) return
        if (cachedAheadSeconds() >= 150) return
        if (boostJob?.isActive == true) return
        val blockCache = cache ?: return
        val maxAhead = minOf(140L * 1024L * 1024L, aheadLimitBytes(blockCache) / 2)
        val current = scope ?: return
        val workerCount = maxBoostWorkers.coerceIn(1, 3)
        val leadAhead = if (cachedAheadSeconds() < 30) 1L else 2L
        val nextBlock = java.util.concurrent.atomic.AtomicLong(downOffset / BLOCK + leadAhead)
        boostJob = current.launch {
            val http = client ?: return@launch
            val boostStartedMs = System.currentTimeMillis()
            val boostBytes = AtomicLong(0L)
            val boostRefused = AtomicBoolean(false)
            TimingLog.log("popcorn: striping $workerCount socket(s) parallèle(s) · offset=${downOffset / (1024 * 1024)} Mo")
            val jobs = (0 until workerCount).map {
                launch {
                    runCatching {
                        val chunk = ByteArray(256 * 1024)
                        while (!stopped && downloadGen.get() == myGen) {
                            val minUseful = downOffset / BLOCK + 1L
                            var index = nextBlock.getAndIncrement()
                            if (index < minUseful) {
                                nextBlock.compareAndSet(index + 1L, minUseful)
                                index = minUseful
                            }
                            if ((index * BLOCK) - downOffset >= maxAhead) break
                            if (blockCache.isBlockComplete(index)) continue
                            val from = index * BLOCK
                            val to = minOf(from + BLOCK - 1, totalBytes - 1)
                            if (from > to) break
                            val request = Request.Builder()
                                .url(url)
                                .header("Range", "bytes=$from-$to")
                                .header("Connection", "close")
                                .build()
                            val call = http.newCall(request)
                            var lastBoostByteAt = System.currentTimeMillis()
                            val watchdog = launch {
                                while (!stopped && downloadGen.get() == myGen) {
                                    delay(500L)
                                    if (System.currentTimeMillis() - lastBoostByteAt >= VOD_WATCHDOG_SILENCE_MS) {
                                        runCatching { call.cancel() }
                                        break
                                    }
                                }
                            }
                            try {
                                call.execute().use { response ->
                                    val code = response.code
                                    if (code != 206) {
                                        if (code == 429 || code == 503 || code == 509) {
                                            boostRefused.set(true)
                                            boostFailures++
                                            if (maxBoostWorkers > 1) maxBoostWorkers = 1
                                            val waitMs = (15_000L shl (boostFailures - 1).coerceAtMost(2)).coerceAtMost(60_000L)
                                            boostCooldownUntilMs = System.currentTimeMillis() + waitMs
                                            TimingLog.log("popcorn: striping HTTP $code -> repli $maxBoostWorkers socket (pause ${waitMs / 1000}s)")
                                        } else if (code == 401 || code == 403 || code == 404 || code == 410 || code == 451 || code == 456) {
                                            parallelBoostDisabled = true
                                        }
                                        return@use
                                    }
                                    boostFailures = 0
                                    val body = response.body ?: return@use
                                    val stream = body.byteStream()
                                    var at = from
                                    while (!stopped && downloadGen.get() == myGen) {
                                        val read = stream.read(chunk)
                                        if (read <= 0) break
                                        blockCache.writeBytes(at, chunk, 0, read)
                                        boostBytes.addAndGet(read.toLong())
                                        at += read
                                        val nowByte = System.currentTimeMillis()
                                        lastBoostByteAt = nowByte
                                        lastUpstreamAt = nowByte
                                        buffer.recordBytesDownloaded(read.toLong(), nowByte)
                                        if (at > to) break
                                    }
                                }
                            } finally {
                                watchdog.cancel()
                            }
                            if (parallelBoostDisabled || System.currentTimeMillis() < boostCooldownUntilMs) break
                        }
                    }.onFailure {
                        boostFailures++
                        if (maxBoostWorkers > 1) maxBoostWorkers = 1
                        val waitMs = (15_000L shl (boostFailures - 1).coerceAtMost(2)).coerceAtMost(60_000L)
                        boostCooldownUntilMs = System.currentTimeMillis() + waitMs
                        Log.w(TAG, "[VOD_BOOST] pause ${waitMs / 1000}s après erreur transitoire")
                    }
                }
            }
            jobs.forEach { it.join() }
            // Apprentissage par hôte : le multi-socket aide-t-il vraiment ?
            if (downloadGen.get() == myGen && activeHost.isNotBlank()) {
                val received = boostBytes.get()
                if (boostRefused.get() || received > 0L) {
                    val elapsedMs = (System.currentTimeMillis() - boostStartedMs).coerceAtLeast(250L)
                    val boostMbps = received * 8.0 / (elapsedMs / 1000.0) / 1_000_000.0
                    val mainMbps = buffer.downloadMbps()
                    val beneficial = !boostRefused.get() && received > 0L &&
                        (mainMbps <= 0.05 || boostMbps >= mainMbps * 0.95)
                    updateProfile { it.recordSocketOutcome(activeHost, workerCount, beneficial) }
                    if (!beneficial && boostRefused.get()) maxBoostWorkers = 1
                    TimingLog.log(
                        "popcorn: striping $workerCount socket(s) " +
                            (if (beneficial) "utile" else "inutile -> 1 flux persistant") +
                            " · boost=${"%.1f".format(boostMbps)} / principal=${"%.1f".format(mainMbps)} Mbit/s"
                    )
                }
            }
        }
    }

    /**
     * Précharge silencieusement les premiers [maxBytes] de l'épisode suivant
     * directement dans le cache Popcorn (zéro double-cache avec SimpleCache).
     */
    fun prefetchNextEpisode(
        context: Context,
        url: String,
        cacheKey: String,
        maxBytes: Long = 24L * 1024L * 1024L
    ): Long {
        if (url.isBlank() || cacheKey.isBlank()) return 0L
        val app = context.applicationContext as? App ?: return 0L
        val http = client ?: app.repo.mediaClient().newBuilder()
            .readTimeout(UPSTREAM_READ_TIMEOUT_S, TimeUnit.SECONDS)
            .build()
        val nextCache = VodBlockCache.forUrl(context, cacheKey, 0L)
        val already = nextCache.getAvailableBytesFrom(0L)
        if (already >= maxBytes) {
            prefetchedNextCacheKey = cacheKey
            return already
        }
        val from = already
        val to = maxBytes - 1L
        val request = Request.Builder()
            .url(url)
            .header("Range", "bytes=$from-$to")
            .header("Connection", "close")
            .build()
        var written = already
        runCatching {
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful && response.code != 206) return@use
                val total = response.header("Content-Range")
                    ?.substringAfterLast('/')?.trim()?.toLongOrNull() ?: 0L
                if (total > 0L) nextCache.totalBytes = total
                val body = response.body ?: return@use
                val stream = body.byteStream()
                val chunk = ByteArray(READ_BUFFER)
                var at = from
                while (at < maxBytes) {
                    val read = stream.read(chunk)
                    if (read <= 0) break
                    val take = minOf(read.toLong(), maxBytes - at).toInt()
                    nextCache.writeBytes(at, chunk, 0, take)
                    at += take
                    written = at
                }
            }
        }
        if (written > 0L) {
            prefetchedNextCacheKey = cacheKey
            Log.i(TAG, "[NEXT_EP] ${written / (1024 * 1024)} Mo préchargés dans Popcorn ($cacheKey)")
        }
        return written
    }

    /**
     * Sonde rapide d'1 octet pour vérifier si un lien Stalker vieillissant
     * répond encore 200/206 avant un grand saut (seek) sans invalider un jeton
     * toujours actif. Renvoie `true` uniquement en cas de HTTP 401/403 confirmé.
     */
    fun probeAuthExpired(): Boolean {
        val url = session?.sourceUrl.orEmpty()
        val http = client ?: return false
        if (url.isBlank() || stopped) return false
        val probeAt = viewerOffset.coerceAtLeast(0L)
        val request = Request.Builder()
            .url(url)
            .header("Range", "bytes=$probeAt-$probeAt")
            .header("Connection", "close")
            .build()
        return runCatching {
            http.newCall(request).execute().use { resp ->
                val expired = resp.code == 401 || resp.code == 403
                if (expired) {
                    authFailed = true
                    lastHttpStatus = resp.code
                }
                expired
            }
        }.getOrDefault(false)
    }

    /** Annule une préparation « Préparer pour ce soir » en cours. */
    fun cancelEveningPrep() {
        eveningPrepCancel = true
        runCatching { eveningPrepCall?.cancel() }
    }

    /**
     * Vide le cache « Prêt ce soir » d'un titre et libère sa place sur le disque.
     * Renvoie le nombre d'octets libérés.
     */
    fun clearEveningPrep(context: Context, cacheKey: String): Long {
        if (cacheKey.isBlank()) return 0L
        var freed = 0L
        runCatching {
            val cache = VodBlockCache.forUrl(context, cacheKey, 0L)
            if (eveningPrepCacheKey == cacheKey) {
                cancelEveningPrep()
                eveningPrepCacheKey = ""
            }
            freed = cache.sizeBytes()
            cache.clear()
            cache.close()
        }
        runCatching {
            val dir = File(VodBlockCache.baseDir(context), VodBlockCache.sessionDirName(cacheKey))
            dir.deleteRecursively()
        }
        TimingLog.log("popcorn: cache soirée vidé · ${freed / (1024 * 1024)} Mo libérés ($cacheKey)")
        return freed
    }

    /** Octets déjà préparés sur disque (USB ou eMMC) pour une clé VOD. */
    fun preparedEveningBytes(context: Context, cacheKey: String): Long {
        if (cacheKey.isBlank()) return 0L
        return runCatching {
            VodBlockCache.forUrl(context, cacheKey, 0L).getAvailableBytesFrom(0L)
        }.getOrDefault(0L)
    }

    /** Métadonnées persistées d'une session (meta.json). */
    fun cachedMeta(context: Context, cacheKey: String): VodBlockCache.CacheMeta? {
        if (cacheKey.isBlank()) return null
        return runCatching {
            val base = VodBlockCache.baseDir(context)
            VodBlockCache.readMeta(File(base, VodBlockCache.sessionDirName(cacheKey)))
        }.getOrNull()
    }

    /** Durée (secondes) réellement couverte par les octets préparés. */
    fun preparedEveningCoverageSec(context: Context, cacheKey: String): Long {
        val bytes = preparedEveningBytes(context, cacheKey)
        if (bytes <= 0L) return 0L
        val meta = cachedMeta(context, cacheKey)
        if (meta != null && meta.totalBytes > 0L && meta.durationSec > 0.0) {
            return (bytes.toDouble() / meta.totalBytes.toDouble() * meta.durationSec)
                .toLong().coerceAtLeast(1L)
        }
        // Estimation prudente : 3,5 Mbit/s.
        return (bytes * 8.0 / 3_500_000.0).toLong().coerceAtLeast(1L)
    }

    private fun extFromUrl(url: String): String = when {
        url.contains(".mkv", ignoreCase = true) -> "mkv"
        url.contains(".mp4", ignoreCase = true) -> "mp4"
        url.contains(".m4v", ignoreCase = true) -> "mp4"
        url.contains(".ts", ignoreCase = true) -> "ts"
        url.contains(".avi", ignoreCase = true) -> "avi"
        url.contains(".webm", ignoreCase = true) -> "webm"
        else -> "mp4"
    }

    private fun extFromContentType(ct: String): String = when {
        ct.contains("matroska", ignoreCase = true) -> "mkv"
        ct.contains("mp4", ignoreCase = true) || ct.contains("quicktime", ignoreCase = true) -> "mp4"
        ct.contains("mp2t", ignoreCase = true) || ct.contains("mpeg-ts", ignoreCase = true) -> "ts"
        ct.contains("webm", ignoreCase = true) -> "webm"
        ct.contains("avi", ignoreCase = true) || ct.contains("msvideo", ignoreCase = true) -> "avi"
        else -> ""
    }

    /**
     * « Préparer pour ce soir » : pré-télécharge le film en entier quand la
     * place disque le permet (plafonné au quota du support : clé USB jusqu'à
     * 1,2 Go, eMMC Mi Box S jusqu'à 800 Mo) en micro-bursts Range afin de lire
     * sans aucune coupure entre 18h et 00h. Avec [targetBytes] = Long.MAX_VALUE,
     * l'objectif devient la taille réelle du film dès que le serveur l'annonce.
     * Écrit meta.json (taille, type, extension, titre, VOD, cmd, affiche).
     */
    fun prepareForEvening(
        context: Context,
        url: String,
        cacheKey: String,
        targetBytes: Long = 350L * 1024L * 1024L,
        title: String = "",
        vodId: String = "",
        cmd: String = "",
        poster: String = "",
        durationSec: Double = 0.0,
        onProgress: (downloadedBytes: Long, goalBytes: Long) -> Unit = { _, _ -> }
    ): Long {
        if (url.isBlank() || cacheKey.isBlank()) return 0L
        val app = context.applicationContext as? App ?: return 0L
        eveningPrepCancel = false
        val prepCache = VodBlockCache.forUrl(context, cacheKey, 0L)
        var goal = targetBytes.coerceIn(64L * 1024L * 1024L, prepCache.maxCacheBytes)
        val already = prepCache.getAvailableBytesFrom(0L)
        val nowAtStart = System.currentTimeMillis()
        val keepTitle = title.ifBlank { prepCache.meta.title }
        val keepVod = vodId.ifBlank { prepCache.meta.vodId }
        val keepCmd = cmd.ifBlank { prepCache.meta.cmd }
        val keepPoster = poster.ifBlank { prepCache.meta.poster }
        val keepDuration = if (durationSec > 0.0) durationSec else prepCache.meta.durationSec
        fun persistMeta(bytes: Long, ct: String, ext: String) {
            prepCache.updateMeta { old ->
                old.copy(
                    isEveningPrep = true,
                    preparedAt = if (old.preparedAt > 0L) old.preparedAt else nowAtStart,
                    title = keepTitle,
                    vodId = keepVod,
                    cmd = keepCmd,
                    poster = keepPoster,
                    sourceUrl = url,
                    durationSec = keepDuration,
                    preparedBytes = bytes,
                    contentType = ct.ifBlank { old.contentType },
                    ext = ext.ifBlank { old.ext }
                )
            }
        }
        // Écrit meta.json dès le début : une préparation interrompue par un
        // redémarrage reste protégée et relisible.
        persistMeta(already, prepCache.meta.contentType, prepCache.meta.ext.ifBlank { extFromUrl(url) })
        if (already >= goal) {
            eveningPrepCacheKey = cacheKey
            onProgress(already, goal)
            return already
        }
        val http = app.repo.mediaClient().newBuilder()
            .readTimeout(UPSTREAM_READ_TIMEOUT_S, TimeUnit.SECONDS)
            .build()
        eveningPrepCacheKey = cacheKey
        var offset = already
        var total = prepCache.totalBytes
        var contentType = prepCache.meta.contentType
        var ext = prepCache.meta.ext.ifBlank { extFromUrl(url) }
        var failures = 0
        val startedMs = System.currentTimeMillis()
        val startBytes = already
        val chunk = ByteArray(READ_BUFFER)
        while (!eveningPrepCancel && offset < goal && (total <= 0L || offset < total)) {
            val burst = burstCalibrator.currentBytes
            val end = if (total > 0L) minOf(offset + burst - 1L, goal - 1L, total - 1L)
            else minOf(offset + burst - 1L, goal - 1L)
            val request = Request.Builder()
                .url(url)
                .header("Range", "bytes=$offset-$end")
                .header("Connection", "close")
                .build()
            val call = http.newCall(request)
            eveningPrepCall = call
            val ok = runCatching {
                call.execute().use { resp ->
                    if (!resp.isSuccessful && resp.code != 206) {
                        if (resp.code == 401 || resp.code == 403 || resp.code == 404 || resp.code == 410) {
                            eveningPrepCancel = true
                        }
                        return@use false
                    }
                    val ctHeader = resp.header("Content-Type").orEmpty().substringBefore(';').trim()
                    if (ctHeader.isNotEmpty() && !ctHeader.contains("text/html", ignoreCase = true)) {
                        contentType = ctHeader
                        extFromContentType(ctHeader).takeIf { it.isNotBlank() }?.let { ext = it }
                    }
                    val crTotal = resp.header("Content-Range")
                        ?.substringAfterLast('/')?.trim()?.toLongOrNull() ?: 0L
                    if (crTotal > 0L) {
                        total = crTotal
                        prepCache.totalBytes = crTotal
                        // Film entier quand la place le permet (sinon le quota).
                        goal = minOf(crTotal, prepCache.maxCacheBytes)
                    }
                    if (resp.code == 200 && offset > 0L) {
                        // Serveur sans support Range : inutile d'écraser le début.
                        eveningPrepCancel = true
                        return@use false
                    }
                    val body = resp.body ?: return@use false
                    val stream = body.byteStream()
                    while (!eveningPrepCancel && offset < goal) {
                        val read = stream.read(chunk)
                        if (read <= 0) break
                        val take = minOf(read.toLong(), goal - offset).toInt()
                        prepCache.writeBytes(offset, chunk, 0, take)
                        offset += take
                        onProgress(offset, goal)
                        if (offset > end) break
                    }
                    true
                }
            }.getOrDefault(false)
            eveningPrepCall = null
            if (eveningPrepCancel) break
            if (!ok) {
                failures++
                if (failures >= 4) break
                try { Thread.sleep(1_000L * failures) } catch (_: InterruptedException) { break }
            } else {
                failures = 0
            }
        }
        eveningPrepCall = null
        prepCache.close()
        if (offset > 0L) {
            persistMeta(offset, contentType, ext)
            eveningPrepCacheKey = cacheKey
            // Débit réellement mesuré : alimente l'apprentissage par hôte.
            val host = runCatching { java.net.URI(url).host.orEmpty().lowercase() }.getOrDefault("")
            val added = offset - startBytes
            val elapsedSec = (System.currentTimeMillis() - startedMs) / 1000.0
            if (host.isNotBlank() && added > 0L && elapsedSec > 0.5) {
                val mbps = added * 8.0 / elapsedSec / 1_000_000.0
                val hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
                activeHost = host
                updateProfile { it.record(host, hour, mbps) }
            }
            TimingLog.log("popcorn: préparation soirée ${offset / (1024 * 1024)}/${goal / (1024 * 1024)} Mo ($cacheKey)")
        } else if (already > 0L) {
            persistMeta(already, contentType, ext)
        }
        return offset
    }
}
