package com.novatv.player.playback

import android.content.Context
import android.util.Log
import androidx.media3.common.util.UnstableApi
import com.novatv.player.App
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * Proxy local des films et séries (guide §1 à §3).
 *
 * ExoPlayer ne joint plus le serveur IPTV directement : il lit une adresse
 * locale `http://127.0.0.1:<port>/vod/stream`. Le proxy télécharge le film en
 * blocs de 2 Mo dans le cache Popcorn, et sert au lecteur les octets déjà
 * présents. Le tampon profond vit donc sur le disque, pas dans la mémoire vive.
 *
 * Le proxy absorbe les trois causes de coupure du soir :
 * - un serveur qui bride la connexion après quelques mégaoctets (Smart Burst
 *   Reset : on rouvre la connexion et le serveur redonne son débit initial) ;
 * - un débit trop juste (Parallel Boost : un second téléchargement en avance
 *   remplit les blocs suivants) ;
 * - une sonde de fin de fichier (MKV Cues, MP4 moov) qui ferait croire au
 *   lecteur que tout est déjà là.
 *
 * Le direct n'utilise pas ce proxy : il garde son propre tampon local
 * ([com.novatv.player.util.LiveDvr]), déjà écrit pour un flux sans fin.
 */
@UnstableApi
object PopcornProxy {

    private const val TAG = "PopcornProxy"
    /** Taille d'un bloc du cache. */
    private const val BLOCK = VodBlockCache.BLOCK_SIZE
    /** Tampon de lecture réseau (256 Ko). */
    private const val READ_BUFFER = 256 * 1024
    /** Débit minimal exigé (Mbit/s). */
    private const val REQUIRED_MBPS = 3.5
    /** Deux secondes sous 85 % du débit exigé avant de rouvrir la connexion. */
    private const val RESET_TICKS = 2
    /** Délai minimal entre deux réouvertures de connexion. */
    private const val RESET_COOLDOWN_MS = 25_000L
    /** Une sonde de fin de fichier ne doit pas toucher la position de lecture. */
    private const val TAIL_PROBE_MAX = 50L * 1024L * 1024L
    /** Silence du serveur avant de repasser sur l'adresse d'origine (ms). */
    private const val FALLBACK_SILENCE_MS = 10_000L
    /** Échecs consécutifs du téléchargement avant le repli. */
    private const val FALLBACK_FAILURES = 2
    /** Réserve disque en dessous de laquelle un repli est permis (s). */
    private const val FALLBACK_SAFE_SECONDS = 8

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
    @Volatile private var stopped = true
    @Volatile private var rangeSupported = true
    @Volatile private var parallelBoostDisabled = false
    @Volatile private var downOffset = 0L
    @Volatile private var viewerOffset = 0L
    @Volatile private var totalBytes = 0L
    @Volatile private var finished = false
    @Volatile private var lastResetAt = 0L
    @Volatile private var preResetMbps = 0.0
    @Volatile private var uselessResets = 0
    /** Date du dernier octet reçu du serveur (ms). */
    @Volatile private var lastUpstreamAt = 0L
    /** Échecs consécutifs du téléchargement. */
    @Volatile private var downloadFailures = 0
    /** Vrai si le serveur ignore les plages : on arrête le téléchargement pour
     * ne pas écraser le cache déjà écrit. */
    @Volatile private var rangeIgnored = false
    @Volatile var lastHttpStatus = 0
        private set

    /** Durée de la session de lecture (s), pour estimer le débit du flux. */
    @Volatile var durationSec = 0.0

    fun isRunning(): Boolean = !stopped && session != null

    fun localUrl(): String = session?.localUrl.orEmpty()

    /** Octets encore disponibles devant le lecteur, sur le disque. */
    fun cachedAheadBytes(): Long = cache?.cachedAheadBytes() ?: 0L

    /** Secondes déjà prêtes sur le disque, d'après le débit estimé. */
    fun cachedAheadSeconds(): Int {
        val bitrate = buffer.effectiveVideoBitrateBps
        if (bitrate <= 0.0) return 0
        return (cachedAheadBytes() * 8.0 / bitrate).toInt().coerceAtLeast(0)
    }

    /** Taille du fichier distant, 0 si le serveur ne l'a pas annoncée. */
    fun knownTotalBytes(): Long = totalBytes

    /**
     * Vrai si le cache ne peut plus nourrir la lecture : le serveur ne donne
     * plus d'octets depuis quelques secondes, ou il répond une erreur, et la
     * réserve sur le disque est presque vide. Le lecteur doit alors repasser
     * sur l'adresse d'origine du film.
     */
    fun needsFallback(now: Long = System.currentTimeMillis()): Boolean {
        if (stopped || session == null) return false
        // Fichier déjà entièrement téléchargé : le silence est normal.
        if (totalBytes > 0L && downOffset >= totalBytes) return false
        if (cachedAheadSeconds() > FALLBACK_SAFE_SECONDS) return false
        val status = lastHttpStatus
        val refused = status == 401 || status == 403 || status == 404 ||
            status == 410 || status == 451 || status in 500..599
        if (refused && downloadFailures >= FALLBACK_FAILURES) return true
        val last = lastUpstreamAt
        return last > 0L && now - last >= FALLBACK_SILENCE_MS
    }

    /** Raison du repli, en français, pour le journal. */
    fun fallbackReason(): String {
        val status = lastHttpStatus
        val cause = when {
            status > 0 && downloadFailures >= FALLBACK_FAILURES -> "serveur HTTP $status"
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
     * null si le proxy ne peut pas démarrer : le lecteur retombe alors sur
     * l'adresse d'origine.
     */
        fun start(
            context: Context,
            url: String,
            durationSec: Double = 0.0,
            resume: Boolean = false,
            cacheKey: String = url
        ): Session? {
        stop()
        if (url.isBlank()) return null
        val app = context.applicationContext as? App ?: return null
        this.durationSec = durationSec
        client = app.repo.mediaClient()
        buffer.reset(0.0)
        lastHttpStatus = 0
        rangeIgnored = false
        VodBlockCache.pruneOtherSessions(context, cacheKey)
        finished = false
        rangeSupported = true
        parallelBoostDisabled = false
        uselessResets = 0
        lastResetAt = 0L
        lastUpstreamAt = System.currentTimeMillis()
        downloadFailures = 0
        // Clé stable : le cache survit à un nouveau lien signé (Stalker).
        val blockCache = VodBlockCache.forUrl(context, cacheKey, 0L)
        // Reprise : on garde les blocs déjà sur le disque et on continue le
        // téléchargement là où le cache s'arrête, au lieu de tout reprendre.
        val cachedAhead = if (resume) blockCache.getAvailableBytesFrom(0L) else 0L
        if (!resume || cachedAhead <= 0L) {
            blockCache.clear()
            totalBytes = 0L
            downOffset = 0L
            viewerOffset = 0L
        } else {
            totalBytes = blockCache.totalBytes
            downOffset = cachedAhead
            viewerOffset = 0L
            Log.i(TAG, "reprise du cache · $cachedAhead octets déjà sur le disque")
        }
        cache = blockCache
        val socket = runCatching {
            ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        }.getOrNull() ?: return null
        server = socket
        stopped = false
        val local = "http://127.0.0.1:${socket.localPort}/vod/stream"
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
        lastUpstreamAt = 0L
        downloadFailures = 0
        runCatching { server?.close() }
        server = null
        downloadJob?.cancel()
        boostJob?.cancel()
        downloadJob = null
        boostJob = null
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
            connection.soTimeout = 20_000
            val input = connection.getInputStream().buffered()
            val reader = input.bufferedReader(Charsets.ISO_8859_1)
            val requestLine = reader.readLine() ?: return@runCatching
            var rangeStart = -1L
            var rangeEnd = -1L
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isBlank()) break
                if (line.startsWith("Range:", ignoreCase = true)) {
                    val value = line.substringAfter('=').trim()
                    val parts = value.split('-')
                    rangeStart = parts.getOrNull(0)?.toLongOrNull() ?: -1L
                    rangeEnd = parts.getOrNull(1)?.toLongOrNull() ?: -1L
                }
            }
            val out = connection.getOutputStream()
            val remote = session?.sourceUrl ?: requestLine.substringAfter(' ').substringBefore(' ')
            // Requête entière : le lecteur veut le début.
            val start = if (rangeStart >= 0L) rangeStart else 0L
            val tailProbe = totalBytes > TAIL_PROBE_MAX &&
                start > 20L * 1024L * 1024L &&
                (totalBytes - start) < TAIL_PROBE_MAX
            if (tailProbe) {
                serveTail(out, start, rangeEnd)
                return@runCatching
            }
            viewerOffset = start
            cache?.setPlayPosition(start)
            ensureDownloader(remote)
            val length = if (totalBytes > 0L) totalBytes - start else -1L
            writeHeaders(out, 206, length)
            streamFromCache(out, start)
        }.onFailure { error ->
            if (!stopped) Log.w(TAG, "connexion: ${error.message}")
        }
        runCatching { connection.close() }
    }

    private fun writeHeaders(out: OutputStream, status: Int, length: Long) {
        val head = buildString {
            append("HTTP/1.1 ").append(status).append(if (status == 206) " Partial Content" else " OK").append("\r\n")
            append("Content-Type: application/octet-stream\r\n")
            append("Accept-Ranges: bytes\r\n")
            if (length >= 0L) append("Content-Length: ").append(length).append("\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(head.toByteArray(Charsets.ISO_8859_1))
        out.flush()
    }

    /** Sert les octets du cache dès qu'ils arrivent, sans jamais dépasser le disque. */
    private suspend fun streamFromCache(out: OutputStream, start: Long) {
        var cursor = start
        var waitedMs = 0L
        val chunk = ByteArray(READ_BUFFER)
        while (!stopped) {
            val available = cache?.getAvailableBytesFrom(cursor) ?: 0L
            if (available <= 0L) {
                // Fichier fini, ou plus rien depuis 20 s : on ferme la réponse
                // pour que le lecteur réessaie au lieu d'attendre sans fin.
                if (finished || waitedMs >= 20_000L) break
                delay(40L)
                waitedMs += 40L
                continue
            }
            waitedMs = 0L
            val want = minOf(available, chunk.size.toLong()).toInt()
            val read = readFromCache(cursor, chunk, want)
            if (read <= 0) {
                if (finished) break
                delay(40L)
                continue
            }
            out.write(chunk, 0, read)
            out.flush()
            cursor += read
            viewerOffset = cursor
            cache?.setPlayPosition(cursor)
        }
    }

    /** Lit [length] octets du cache à la position absolue [position]. */
    private fun readFromCache(position: Long, out: ByteArray, length: Int): Int {
        val blockCache = cache ?: return 0
        var pos = position
        var written = 0
        while (written < length) {
            val index = pos / BLOCK
            val at = pos % BLOCK
            val file = java.io.File(blockCache.dir, "block_$index.bin")
            if (!file.exists()) break
            val max = minOf((length - written).toLong(), BLOCK - at).toInt()
            val read = runCatching {
                RandomAccessFile(file, "r").use { raf ->
                    raf.seek(at)
                    raf.read(out, written, max)
                }
            }.getOrDefault(0)
            if (read <= 0) break
            written += read
            pos += read
        }
        return written
    }

    /** Sonde de fin de fichier : passe-plat, sans toucher la position de lecture. */
    private suspend fun serveTail(out: OutputStream, start: Long, end: Long) {
        val http = client ?: return
        val remote = session?.sourceUrl ?: return
        val last = if (end >= start) end else (start + 8L * 1024L * 1024L - 1)
        val request = Request.Builder()
            .url(remote)
            .header("Range", "bytes=$start-$last")
            .build()
        runCatching {
            http.newCall(request).execute().use { response ->
                lastHttpStatus = response.code
                val body = response.body ?: return@use
                writeHeaders(out, 206, body.contentLength())
                val input = body.byteStream()
                val chunk = ByteArray(READ_BUFFER)
                val deadline = System.currentTimeMillis() + 9_000L
                while (System.currentTimeMillis() < deadline) {
                    val read = input.read(chunk)
                    if (read <= 0) break
                    out.write(chunk, 0, read)
                    out.flush()
                }
            }
        }
    }

    /** Lance le téléchargement séquentiel si ce n'est pas déjà fait. */
    private fun ensureDownloader(url: String) {
        if (downloadJob?.isActive == true) return
        val current = scope ?: return
        downloadJob = current.launch { downloadLoop(url) }
    }

    /**
     * Téléchargement en avant, bloc par bloc. Il s'arrête quand le cache est
     * plein devant la lecture, et reprend dès que le lecteur avance.
     */
    private suspend fun downloadLoop(url: String) {
        val http = client ?: return
        var failures = 0
        while (!stopped) {
            if (rangeIgnored) return
            val blockCache = cache ?: return
            val maxAhead = blockCache.maxCacheBytes
            // Rate-limiter Popcorn : on met le téléchargement en attente.
            if (downOffset - viewerOffset >= maxAhead) {
                delay(200L)
                continue
            }
            val request = Request.Builder()
                .url(url)
                .apply { if (rangeSupported && downOffset > 0L) header("Range", "bytes=$downOffset-") }
                .build()
            var speedCheckAt = System.currentTimeMillis()
            var checkStart = downOffset
            var lowTicks = 0
            runCatching {
                http.newCall(request).execute().use { response ->
                    lastHttpStatus = response.code
                    if (response.code == 401 || response.code == 403 || response.code == 429 ||
                        response.code == 456 || response.code == 200 && downOffset > 0L
                    ) {
                        rangeSupported = false
                        parallelBoostDisabled = true
                    }
                    if (response.code == 200 && downOffset > 0L) {
                        // Le serveur ignore la plage : on n'écrase pas le cache,
                        // on arrête le téléchargement et on laisse le lecteur
                        // utiliser les octets déjà sur le disque.
                        rangeIgnored = true
                        rangeSupported = false
                        Log.w(TAG, "serveur ignore les plages · téléchargement arrêté, cache conservé")
                        return@use
                    }
                    readTotal(response)
                    failures = 0
                    if (response.code in 200..299) downloadFailures = 0
                    val body = response.body ?: return@use
                    val stream = body.byteStream()
                    val chunk = ByteArray(READ_BUFFER)
                    while (!stopped) {
                        if (downOffset - viewerOffset >= maxAhead) {
                            // Tampon plein : on garde la socket ouverte et on attend.
                            delay(200L)
                            continue
                        }
                        val read = stream.read(chunk)
                        if (read <= 0) {
                            finished = true
                            break
                        }
                        blockCache.writeBytes(downOffset, chunk, 0, read)
                        downOffset += read
                        lastUpstreamAt = System.currentTimeMillis()
                        buffer.recordBytesDownloaded(read.toLong())
                        val now = System.currentTimeMillis()
                        if (now - speedCheckAt >= 1000L) {
                            val secs = (now - speedCheckAt) / 1000.0
                            val mbps = (downOffset - checkStart) * 8.0 / secs / 1_000_000.0
                            speedCheckAt = now
                            checkStart = downOffset
                            if (shouldBurstReset(mbps, downOffset)) {
                                lowTicks++
                                if (lowTicks >= RESET_TICKS) {
                                    lowTicks = 0
                                    lastResetAt = now
                                    preResetMbps = buffer.downloadMbps()
                                    throw java.io.IOException("burst reset")
                                }
                            } else {
                                lowTicks = 0
                            }
                            maybeStartBoost(url)
                        }
                    }
                }
            }.onFailure { error ->
                if (stopped) return
                failures++
                downloadFailures++
                Log.w(TAG, "téléchargement: ${error.message} (essai $failures)")
                // Reconnexion fantôme : immédiate la première fois, puis
                // attente croissante bornée à 10 s.
                val waitMs = if (failures <= 1) 0L else
                    (500L * (1L shl (failures + 1).coerceAtMost(4)) + 50L + (0..200).random())
                        .coerceAtMost(10_000L)
                if (waitMs > 0L) delay(waitMs)
            }
        }
    }

    /** Taille du fichier, lue dans Content-Range ou Content-Length. */
    private fun readTotal(response: okhttp3.Response) {
        if (totalBytes > 0L) return
        val contentRange = response.header("Content-Range").orEmpty()
        val fromRange = contentRange.substringAfterLast('/').trim().toLongOrNull() ?: 0L
        val length = if (fromRange > 0L) fromRange else response.body?.contentLength() ?: -1L
        if (length > 0L) {
            totalBytes = length
            cache?.totalBytes = length
            if (durationSec > 0.0) buffer.updateBitrateFromLength(length, durationSec)
            session = session?.copy(totalBytes = length)
        }
    }

    /** Vrai si la connexion traîne assez pour mériter une réouverture. */
    private fun shouldBurstReset(mbps: Double, connectionBytes: Long): Boolean {
        val required = maxOf(REQUIRED_MBPS, buffer.videoMbps())
        val now = System.currentTimeMillis()
        if (!rangeSupported || parallelBoostDisabled) return false
        if (connectionBytes < 4L * 1024L * 1024L) return false
        if (now - lastResetAt < 4_000L) return false
        if (now < lastResetAt + RESET_COOLDOWN_MS && uselessResets >= 2) return false
        return mbps < required * 0.85
    }

    /**
     * Parallel Boost : un second téléchargement remplit les blocs suivants tant
     * que le débit est juste. Il s'arrête au premier refus du serveur, pour
     * respecter la limite de connexions du fournisseur.
     */
    private fun maybeStartBoost(url: String) {
        if (parallelBoostDisabled || !rangeSupported || totalBytes <= 0L) return
        if (boostJob?.isActive == true) return
        val blockCache = cache ?: return
        val maxAhead = minOf(40L * 1024L * 1024L, blockCache.maxCacheBytes / 2)
        val current = scope ?: return
        boostJob = current.launch {
            runCatching {
                var index = downOffset / BLOCK + 2
                val http = client ?: return@launch
                while (!stopped && (index * BLOCK) - downOffset < maxAhead) {
                    if (blockCache.isBlockComplete(index)) {
                        index++
                        continue
                    }
                    val from = index * BLOCK
                    val to = minOf(from + BLOCK - 1, totalBytes - 1)
                    if (from > to) break
                    val request = Request.Builder()
                        .url(url)
                        .header("Range", "bytes=$from-$to")
                        .build()
                    http.newCall(request).execute().use { response ->
                        val code = response.code
                        if (code != 206) {
                            parallelBoostDisabled = true
                            return@use
                        }
                        val body = response.body ?: return@use
                        val stream = body.byteStream()
                        val chunk = ByteArray(READ_BUFFER)
                        var at = from
                        while (true) {
                            val read = stream.read(chunk)
                            if (read <= 0) break
                            blockCache.writeBytes(at, chunk, 0, read)
                            at += read
                            lastUpstreamAt = System.currentTimeMillis()
                            buffer.recordBytesDownloaded(read.toLong())
                            if (at > to) break
                        }
                    }
                    index++
                }
            }
        }
    }
}
