package com.novatv.player.util

import android.content.Context
import com.novatv.player.App

import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.Request
import kotlin.concurrent.thread

/**
 * Proxy local du direct.
 *
 * Un seul téléchargement amont alimente un anneau sur disque. Le lecteur lit
 * ce tampon avec un retard constant. Le proxy ne rend jamais la main au
 * lecteur quand le serveur coupe : il rouvre lui-même la connexion amont et
 * garde la réponse ouverte. Le lecteur voit donc un simple buffering au lieu
 * d'une fin de flux ou d'une « Lecture impossible ».
 */
@androidx.media3.common.util.UnstableApi
object LiveDvr {

    const val BYTES_PER_SEC = 8_000_000L
    private const val MARGIN_SEC = 30L
    private const val CHUNK = 64 * 1024
    private const val FIRST_FRAME_WAIT_MS = 60_000L
    /** Sans octet reçu pendant ce délai, l'amont est considéré muet. */
    private const val UPSTREAM_READ_TIMEOUT_S = 20L
    private const val MAX_HEADER_LINES = 256
    private const val MAX_REQUEST_LINE = 8192
    private const val POLL_MS = 250L
    /** Repères offset -> heure, pour un retard mesuré en secondes. */
    private const val ANCHOR_COUNT = 2048
    private const val ANCHOR_STEP_MS = 200L
    private const val MAX_RECONNECT_DELAY_MS = 20_000L
    /** Au-delà, sans le moindre octet reçu, on rend l'erreur au lecteur. */
    private const val MAX_ATTEMPTS_NO_DATA = 5

    // ---------- Session ----------

    enum class StreamType { LIVE_TS, LIVE_HLS, VOD_HTTP, VOD_HLS }

    data class SessionConfig(
        val id: String,
        val upstreamUrl: String,
        val streamType: StreamType,
        val delaySec: Int,
        val createdAt: Long = System.currentTimeMillis()
    )

    private data class SessionState(
        val config: SessionConfig,
        val file: File,
        val raf: RandomAccessFile,
        val channel: FileChannel,
        val capacity: Long,
        @Volatile var writePos: Long = 0L,
        @Volatile var oldestOffset: Long = 0L,
        @Volatile var finished: Boolean = false,
        @Volatile var downloadError: String? = null,
        @Volatile var upstreamStatus: Int = 0,
        @Volatile var delayBytes: Long,
        @Volatile var contentType: String = "video/mp2t",
        @Volatile var sourceContentLength: Long = -1L,
        @Volatile var sourceTotalLength: Long = -1L,
        @Volatile var upstreamOffset: Long = 0L,
        @Volatile var writerGeneration: Int = 0,
        @Volatile var consumerPos: Long = 0L,
        @Volatile var bytesServed: Long = 0L,
        @Volatile var writerThread: Thread? = null,
        @Volatile var currentCall: Call? = null,
        @Volatile var active: Boolean = true,
        @Volatile var reconnects: Int = 0,
        @Volatile var lastWriteAt: Long = 0L,
        @Volatile var discontinuityAt: Long = -1L,
        @Volatile var rateWindowStart: Long = System.currentTimeMillis(),
        @Volatile var rateWindowBytes: Long = 0L,
        @Volatile var rateBytesPerSec: Long = 0L,
        val client: okhttp3.OkHttpClient
    ) {
        val signal = Object()
        val anchorOffsets = LongArray(ANCHOR_COUNT) { -1L }
        val anchorTimes = LongArray(ANCHOR_COUNT)
        @Volatile var anchorIndex = 0
        @Volatile var anchorFilled = 0
        @Volatile var lastAnchorAt = 0L
    }

    private val sessions = ConcurrentHashMap<String, SessionState>()

    @Volatile
    private var running = false
    @Volatile
    private var serverAlive = false
    @Volatile
    private var server: ServerSocket? = null
    @Volatile
    private var acceptThread: Thread? = null
    @Volatile
    private var currentSessionId: String? = null

    @Volatile
    private var totalSessions = 0
    @Volatile
    private var totalBytesServed = 0L
    @Volatile
    private var totalReconnects = 0

    val isActive: Boolean get() = running
    val writePosBytes: Long get() = sessions[currentSessionId]?.writePos ?: 0L
    val isFinished: Boolean get() = sessions[currentSessionId]?.finished ?: false

    /** État de l'amont, pour dire à l'écran si c'est le serveur qui ne répond pas. */
    data class Status(
        val upstreamCode: Int,
        val error: String?,
        val rateKBps: Long,
        val reconnects: Int,
        val bytesWritten: Long,
        val finished: Boolean
    )

    /** État de la session courante, ou null si aucun tampon local ne tourne. */
    fun status(): Status? {
        val s = sessions[currentSessionId] ?: return null
        return Status(
            upstreamCode = s.upstreamStatus,
            error = s.downloadError,
            rateKBps = s.rateBytesPerSec / 1024,
            reconnects = s.reconnects,
            bytesWritten = s.writePos,
            finished = s.finished
        )
    }

    // ---------- API publique ----------

    fun start(context: Context, sourceUrl: String, delaySec: Int, vod: Boolean = false): String {
        if (sourceUrl.isBlank()) return ""
        stop()
        val repo = (context.applicationContext as? App)?.repo ?: return ""
        val client = repo.mediaClient()
        // 10 s minimum : le retard choisi dans le lecteur est respecté.
        val delay = delaySec.coerceIn(10, 300)
        val delayBytes = delay * BYTES_PER_SEC
        val wanted = (delay + MARGIN_SEC) * BYTES_PER_SEC

        val dir = cacheDir(context)
        if (dir == null) {
            TimingLog.log("dvr: aucun dossier de cache disponible")
            return ""
        }
        val freeSpace = runCatching { dir.usableSpace }.getOrDefault(0L)
        // On garde 200 Mo libres : le cache VOD et l'enregistrement partagent
        // le même volume.
        val capacity = if (freeSpace > 0L) {
            minOf(wanted, (freeSpace - 200L * 1024 * 1024).coerceAtLeast(delayBytes))
        } else wanted
        if (capacity < delayBytes) {
            TimingLog.log("dvr: espace insuffisant · ${freeSpace / (1024 * 1024)} Mo libres")
            return ""
        }

        val id = UUID.randomUUID().toString()
        val file = File(dir, "session-$id.ring")
        val raf: RandomAccessFile
        try {
            raf = RandomAccessFile(file, "rw")
            raf.setLength(capacity)
        } catch (e: Exception) {
            TimingLog.log("dvr: impossible de créer le tampon · ${e.message}")
            runCatching { file.delete() }
            return ""
        }

        val session = SessionState(
            config = SessionConfig(
                id = id,
                upstreamUrl = sourceUrl,
                streamType = if (vod) StreamType.VOD_HTTP else StreamType.LIVE_TS,
                delaySec = delay
            ),
            file = file,
            raf = raf,
            channel = raf.channel,
            capacity = capacity,
            delayBytes = delayBytes,
            client = client
        )
        addAnchor(session, 0L, session.config.createdAt)
        sessions[id] = session
        currentSessionId = id
        totalSessions++

        val sock = server ?: run {
            val s = ServerSocket()
            s.reuseAddress = true
            try {
                s.bind(InetSocketAddress("127.0.0.1", 0))
            } catch (e: Exception) {
                closeSession(session)
                sessions.remove(id)
                currentSessionId = null
                runCatching { s.close() }
                TimingLog.log("dvr: impossible d'ouvrir le port local · ${e.message}")
                return ""
            }
            server = s
            serverAlive = true
            val at = thread(name = "LiveDvr-accept", isDaemon = true) { acceptLoop(s) }
            acceptThread = at
            s
        }
        val port = sock.localPort
        running = true
        serverAlive = true

        session.writerThread = thread(name = "LiveDvr-writer-$id", isDaemon = true) {
            writerLoop(client, session)
        }

        TimingLog.log(
            "dvr: démarré · session=$id · retard=${delay}s · tampon=${capacity / (1024 * 1024)} Mo" +
                " · disque · url=http://127.0.0.1:$port/session/$id/media"
        )
        return "http://127.0.0.1:$port/session/$id/media"
    }

    fun stop() {
        val id = currentSessionId
        if (id != null) {
            val s = sessions.remove(id)
            if (s != null) {
                s.active = false
                fireSignal(s)
                runCatching { s.currentCall?.cancel() }
                runCatching { s.writerThread?.interrupt() }
                runCatching { s.writerThread?.join(2000) }
                TimingLog.log(
                    "dvr: arrêt · session=$id · servi=${s.bytesServed / (1024 * 1024)} Mo" +
                        " · reconnexions=${s.reconnects}"
                )
                closeSession(s)
            }
        }
        currentSessionId = null
        if (sessions.isEmpty()) {
            serverAlive = false
            runCatching { server?.close() }
            acceptThread?.interrupt()
            runCatching { acceptThread?.join(2000) }
            acceptThread = null
            server = null
        }
        running = sessions.isNotEmpty()
        serverAlive = server != null
    }

    /**
     * Relance l'amont à partir de [offset] (octet) pour un saut/reprise, au
     * lieu de chercher dans l'anneau. Le tampon est réaligné sur cette
     * position.
     */
    private fun restartUpstream(session: SessionState, offset: Long) {
        session.writerGeneration++
        runCatching { session.currentCall?.cancel() }
        runCatching { session.writerThread?.interrupt() }
        runCatching { session.writerThread?.join(2000) }
        session.upstreamOffset = offset
        session.writePos = offset
        session.oldestOffset = offset
        session.finished = false
        session.downloadError = null
        session.discontinuityAt = -1L
        session.reconnects = 0
        session.anchorFilled = 0
        session.anchorIndex = 0
        session.anchorOffsets.fill(-1L)
        session.anchorTimes.fill(0L)
        addAnchor(session, offset, System.currentTimeMillis())
        session.writerThread = thread(name = "LiveDvr-writer-${session.config.id}", isDaemon = true) {
            writerLoop(session.client, session)
        }
    }

    fun isHls(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains(".m3u8") || lower.contains("m3u8")
    }

    /** Un flux est traité comme MPEG-TS (alignement sur le sync 0x47) seulement
     *  s'il s'agit d'un direct ou d'un contenu dont le type l'indique. Les
     *  films (VOD) sont souvent en MP4 : on ne doit pas aligner les octets,
     *  sinon le fichier est corrompu. */
    private fun isTs(session: SessionState): Boolean {
        val ct = session.contentType.lowercase()
        if (ct.contains("mp2t") || ct.contains("mpeg") || ct.contains("video/ts")) return true
        if (ct.contains("mp4") || ct.contains("matroska") || ct.contains("quicktime") ||
            ct.contains("octet-stream") || ct.contains("webm")
        ) return false
        return session.config.streamType == StreamType.LIVE_TS
    }

    // ---------- Disque ----------

    private fun cacheDir(context: Context): File? {
        val base = runCatching { context.cacheDir }.getOrNull() ?: return null
        val dir = File(base, "dvr")
        if (!dir.exists() && !dir.mkdirs()) return null
        // Nettoyage des tampons d'une session précédente tuée par le système.
        runCatching {
            dir.listFiles()?.forEach { f ->
                if (!sessions.values.any { it.file.absolutePath == f.absolutePath }) {
                    f.delete()
                }
            }
        }
        return dir
    }

    private fun closeSession(session: SessionState) {
        runCatching { session.channel.close() }
        runCatching { session.raf.close() }
        runCatching { session.file.delete() }
    }

    private fun addAnchor(session: SessionState, offset: Long, at: Long) {
        synchronized(session.signal) {
            val i = session.anchorIndex
            session.anchorOffsets[i] = offset
            session.anchorTimes[i] = at
            session.anchorIndex = (i + 1) % ANCHOR_COUNT
            if (session.anchorFilled < ANCHOR_COUNT) session.anchorFilled++
            session.lastAnchorAt = at
        }
    }

    /**
     * Position de l'anneau atteinte à l'instant [t]. -1 si cette date est
     * encore dans le futur (pas assez de données). C'est cette mesure, en
     * secondes, qui tient le retard : une rafale du serveur ne le réduit pas.
     */
    private fun limitAt(session: SessionState, t: Long): Long {
        val filled = session.anchorFilled
        if (filled == 0) return -1L
        val startIdx = ((session.anchorIndex - filled) % ANCHOR_COUNT + ANCHOR_COUNT) % ANCHOR_COUNT
        for (k in 0 until filled) {
            val i = (startIdx + k) % ANCHOR_COUNT
            if (session.anchorTimes[i] >= t) return session.anchorOffsets[i]
        }
        return -1L
    }

    private fun waitSignal(session: SessionState, ms: Long) {
        runCatching {
            synchronized(session.signal) { session.signal.wait(ms) }
        }
    }

    private fun fireSignal(session: SessionState) {
        runCatching {
            synchronized(session.signal) { session.signal.notifyAll() }
        }
    }

    private fun ringWrite(session: SessionState, buf: ByteArray, off: Int, len: Int) {
        var remaining = len
        var srcOff = off
        while (remaining > 0) {
            val pos = session.writePos % session.capacity
            val space = (session.capacity - pos).toInt()
            val n = minOf(remaining, space)
            val bb = ByteBuffer.wrap(buf, srcOff, n)
            var written = 0
            while (bb.hasRemaining()) {
                val w = session.channel.write(bb, pos + written)
                if (w <= 0) throw IOException("écriture nulle")
                written += w
            }
            srcOff += n
            remaining -= n
            session.writePos += n
        }
        session.oldestOffset = (session.writePos - session.capacity).coerceAtLeast(session.upstreamOffset)
    }

    private fun ringRead(session: SessionState, dst: ByteArray, dstOff: Int, len: Int, start: Long): Int {
        var remaining = len
        var readPos = start
        var out = dstOff
        while (remaining > 0) {
            val pos = readPos % session.capacity
            val span = (session.capacity - pos).toInt()
            val n = minOf(remaining, span)
            val bb = ByteBuffer.wrap(dst, out, n)
            var got = 0
            while (bb.hasRemaining()) {
                val r = session.channel.read(bb, pos + got)
                if (r <= 0) break
                got += r
            }
            if (got <= 0) break
            readPos += got
            out += got
            remaining -= got
            if (got < n) break
        }
        return dstOff.let { out - it }
    }

    // ---------- Écriture amont ----------

    /**
     * Erreurs pour lesquelles réessayer ne sert à rien. 401 et 403 en font
     * partie : un jeton refusé le reste, un nouvel essai donne le même refus.
     * On rend l'erreur au lecteur dès le premier essai pour qu'il passe en
     * lecture directe.
     */
    private fun definitive(code: Int): Boolean =
        code in 400..499 && code != 408 && code != 429

    private fun backoffMs(attempt: Int): Long {
        val ms = when (attempt) {
            1 -> 1_000L
            2 -> 2_000L
            3 -> 4_000L
            4 -> 8_000L
            else -> MAX_RECONNECT_DELAY_MS
        }
        return ms.coerceAtMost(MAX_RECONNECT_DELAY_MS)
    }

    private fun writerLoop(client: okhttp3.OkHttpClient, session: SessionState) {
        val myGen = session.writerGeneration
        // Délai de lecture : un serveur muet (socket ouverte, aucun octet) doit
        // être détecté, sinon le proxy attend indéfiniment.
        val dvrClient = client.newBuilder()
            .readTimeout(UPSTREAM_READ_TIMEOUT_S, TimeUnit.SECONDS)
            .build()
        var attempt = 0
        var everBytes = false
        var fatal = false

        while (session.active && session.writerGeneration == myGen) {
            val reqBuilder = Request.Builder().url(session.config.upstreamUrl)
            // VOD : on reprend à la position déjà écrite, pour ne pas
            // recommencer au début après une coupure (ou après un saut).
            val start = session.writePos
            if (session.config.streamType == StreamType.VOD_HTTP && start > 0L) {
                reqBuilder.header("Range", "bytes=$start-")
            }
            val request = reqBuilder.build()
            var gotBytes = false
            try {
                val call = dvrClient.newCall(request)
                session.currentCall = call
                call.execute().use { response ->
                    session.upstreamStatus = response.code
                    if (!response.isSuccessful) {
                        val msg = "HTTP ${response.code}"
                        if (definitive(response.code)) {
                            session.downloadError = msg
                            fatal = true
                            TimingLog.log("dvr: erreur définitive · $msg · session=${session.config.id}")
                            return@use
                        }
                        throw IOException(msg)
                    }
                    response.body?.contentType()?.toString()?.let { ct ->
                        if (ct.isNotBlank()) session.contentType = ct
                    }
                    if (session.contentType.contains("text/html", ignoreCase = true)) {
                        session.downloadError = "HTML au lieu du flux"
                        fatal = true
                        TimingLog.log("dvr: réponse HTML au lieu du flux · session=${session.config.id}")
                        return@use
                    }
                    val cl = response.body?.contentLength() ?: -1L
                    if (session.sourceTotalLength <= 0L && cl > 0L) {
                        session.sourceTotalLength = if (response.code == 206) start + cl else cl
                    }
                    session.sourceContentLength = cl
                    val input = response.body?.byteStream() ?: throw IOException("corps vide")
                    val chunk = ByteArray(CHUNK)
                    while (session.active) {
                        val n = input.read(chunk)
                        if (n < 0) throw IOException("flux terminé")
                        if (n == 0) continue
                        val now = System.currentTimeMillis()
                        ringWrite(session, chunk, 0, n)
                        session.lastWriteAt = now
                        gotBytes = true
                        everBytes = true
                        rateSample(session, n, now)
                        if (now - session.lastAnchorAt >= ANCHOR_STEP_MS) {
                            addAnchor(session, session.writePos, now)
                        }
                        // Le lecteur attend ces octets : on le réveille tout de suite.
                        fireSignal(session)
                        // Backpressure : on n'écrit jamais au-delà de la capacité
                        // devant le lecteur, sinon l'anneau écrase les octets non
                        // encore lus et provoque un saut en avant (catch-up).
                        // On attend qu'un lecteur se branche et consomme.
                        if (session.writePos - session.consumerPos >= session.capacity - CHUNK) {
                            var waited = 0L
                            while (session.active && session.writerGeneration == myGen &&
                                session.writePos - session.consumerPos >= session.capacity - CHUNK
                            ) {
                                if (session.consumerPos == 0L && waited >= 30_000L) break
                                Thread.sleep(50L)
                                waited += 50L
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                if (session.active) {
                    session.downloadError = e.message ?: e.javaClass.simpleName
                    TimingLog.log(
                        "dvr: amont interrompu · ${session.downloadError} · session=${session.config.id}" +
                            " · écrit=${session.writePos / (1024 * 1024)} Mo"
                    )
                }
            } finally {
                session.currentCall = null
            }

            if (!session.active) break
            if (session.writerGeneration != myGen) break
            if (fatal) break
            if (!gotBytes && !everBytes && attempt >= MAX_ATTEMPTS_NO_DATA) {
                // Rien n'est jamais arrivé : on rend l'erreur au lecteur pour
                // qu'il bascule sur la lecture directe.
                session.downloadError = "aucune donnée après ${attempt + 1} essais"
                TimingLog.log("dvr: abandon · ${session.downloadError} · session=${session.config.id}")
                break
            }
            if (gotBytes) attempt = 0
            attempt++
            session.reconnects++
            totalReconnects++
            val waitMs = backoffMs(attempt)
            session.downloadError = "reconnexion $attempt dans ${waitMs / 1000}s"
            // Marque la coupure : le lecteur aligne une reprise propre et ne
            // voit pas un trou d'horodatage au milieu d'un paquet.
            session.discontinuityAt = session.writePos
            TimingLog.log(
                "dvr: reconnexion amont · essai $attempt dans ${waitMs / 1000}s" +
                    " · session=${session.config.id}"
            )
            var waited = 0L
            while (session.active && session.writerGeneration == myGen && waited < waitMs) {
                Thread.sleep(100L)
                waited += 100L
                if (sessions[session.config.id] !== session) break
            }
            if (session.writerGeneration != myGen) break
        }
        session.finished = true
        fireSignal(session)
        TimingLog.log(
            "dvr: écriture terminée · session=${session.config.id} · " +
                "${session.writePos / (1024 * 1024)} Mo · reconnexions=${session.reconnects}" +
                (session.downloadError?.let { " · erreur=$it" } ?: "")
        )
    }

    private fun rateSample(session: SessionState, n: Int, now: Long) {
        session.rateWindowBytes += n
        val span = now - session.rateWindowStart
        if (span >= 10_000L) {
            session.rateBytesPerSec = session.rateWindowBytes * 1000L / span
            session.rateWindowBytes = 0
            session.rateWindowStart = now
        }
    }

    // ---------- Acceptation ----------

    private fun acceptLoop(sock: ServerSocket) {
        while (serverAlive && !sock.isClosed) {
            val client = runCatching { sock.accept() }.getOrNull() ?: break
            thread(name = "LiveDvr-serve", isDaemon = true) {
                runCatching { serveClient(client) }
            }
        }
    }

    private data class HttpRequest(
        val method: String,
        val path: String,
        val headers: Map<String, String>
    )

    private fun readRequest(input: java.io.InputStream): HttpRequest? {
        val reader = BufferedReader(InputStreamReader(input, Charsets.US_ASCII))
        val requestLine = runCatching { reader.readLine() }.getOrNull() ?: return null
        if (requestLine.isNullOrBlank()) return null
        if (requestLine.length > MAX_REQUEST_LINE) return null
        val parts = requestLine.split(" ", limit = 3)
        if (parts.size < 2) return null
        val method = parts[0].uppercase()
        val path = parts[1]
        val headers = LinkedHashMap<String, String>()
        var count = 0
        while (count < MAX_HEADER_LINES) {
            val line = runCatching { reader.readLine() }.getOrNull() ?: break
            if (line.isEmpty()) break
            val idx = line.indexOf(':')
            if (idx > 0) {
                val key = line.substring(0, idx).trim().lowercase()
                val value = line.substring(idx + 1).trim()
                headers[key] = value
            }
            count++
        }
        return HttpRequest(method, path, headers)
    }

    private fun validHost(headers: Map<String, String>, port: Int): Boolean {
        val host = headers["host"] ?: return true
        val h = host.lowercase()
        return h.contains("127.0.0.1:$port") || h.contains("localhost:$port") ||
            h == "127.0.0.1" || h == "localhost"
    }

    /** Première synchro TS à partir de [start], jamais en arrière. */
    private fun alignTsForward(session: SessionState, start: Long, oldest: Long): Long {
        val at = start.coerceAtLeast(oldest)
        val probe = ByteArray(256)
        val got = runCatching { ringRead(session, probe, 0, probe.size, at) }.getOrDefault(0)
        for (i in 0 until got) {
            if (probe[i] == 0x47.toByte()) return at + i
        }
        return at
    }

    private fun alignTsStart(session: SessionState, start: Long, oldest: Long): Long {
        if (session.capacity <= 0) return start
        val probe = ByteArray(256)
        val windowStart = (start - 187).coerceAtLeast(oldest)
        val len = (start + 188 - windowStart).coerceAtMost(probe.size.toLong()).toInt()
        val got = runCatching { ringRead(session, probe, 0, len, windowStart) }.getOrDefault(0)
        if (got <= 0) return start
        // Cherche en arrière le dernier octet de synchro 0x47.
        for (i in (start - windowStart).toInt() downTo 0) {
            if (i < got && probe[i] == 0x47.toByte()) return windowStart + i
        }
        for (i in (start - windowStart).toInt() + 1 until got) {
            if (probe[i] == 0x47.toByte()) return windowStart + i
        }
        return start
    }

    private fun serveClient(client: Socket) {
        client.use { c ->
            c.soTimeout = 15_000
            val req = readRequest(c.getInputStream()) ?: return
            c.soTimeout = 0
            val out = BufferedOutputStream(c.getOutputStream())
            val method = req.method
            val port = (server?.localPort ?: 0)

            if (!validHost(req.headers, port)) {
                writeStatus(out, 400, "Bad Request", "text/plain", close = true)
                return
            }
            if (method != "GET" && method != "HEAD") {
                writeStatus(out, 405, "Method Not Allowed", "text/plain", close = true)
                return
            }

            val path = req.path.substringBefore("?")
            if (path == "/health") {
                writeStatus(out, 200, "OK", "text/plain", close = true, body = "ok")
                return
            }
            if (path == "/metrics") {
                writeStatus(out, 200, "OK", "text/plain", close = true, body = buildMetrics())
                return
            }

            val m = Regex("^/session/([^/]+)/media$").find(path)
            if (m == null) {
                writeStatus(out, 404, "Not Found", "text/plain", close = true)
                return
            }
            val sessionId = m.groupValues[1]
            val session = sessions[sessionId]
            if (session == null) {
                writeStatus(out, 404, "Not Found", "text/plain", close = true)
                return
            }

            // Range optionnel : flux séquentiel, on ne fabrique jamais de 206.
            var requestedStart: Long? = null
            req.headers["range"]?.let { rh ->
                val rm = Regex("bytes=(\\d+)-(\\d*)", RegexOption.IGNORE_CASE).find(rh.trim())
                if (rm != null) requestedStart = rm.groupValues[1].toLongOrNull()
            }
            val firstRequest = session.consumerPos == 0L && session.bytesServed == 0L
            val initialPlay = firstRequest || requestedStart == null || requestedStart == 0L
            // Le redémarrage amont sur saut/reprise ne concerne que les films
            // (VOD) : le direct garde son comportement d'origine.
            val rangeSeek = !initialPlay && requestedStart != null && requestedStart!! > 0L &&
                session.config.streamType == StreamType.VOD_HTTP

            // Saut / reprise sur un film en tampon : on relance l'amont à cette
            // position au lieu de chercher dans l'anneau. Le tampon reste aligné
            // et on évite les 416.
            if (rangeSeek) {
                val seekPos = requestedStart!!
                restartUpstream(session, seekPos)
                val waitDeadline = System.currentTimeMillis() + FIRST_FRAME_WAIT_MS
                while (session.active && !session.finished &&
                    System.currentTimeMillis() < waitDeadline &&
                    session.writePos <= seekPos
                ) {
                    waitSignal(session, POLL_MS)
                }
                if (session.finished && session.writePos <= seekPos && session.downloadError != null) {
                    val code = if (session.upstreamStatus in 400..599) session.upstreamStatus else 502
                    writeStatus(out, code, statusText(code), session.contentType, close = true)
                    return
                }
                val total = session.sourceTotalLength
                val end = if (total > 0L) total - 1L else -1L
                val remaining = if (total > 0L) (total - seekPos).coerceAtLeast(0L) else -1L
                val header = StringBuilder()
                header.append("HTTP/1.1 206 Partial Content\r\n")
                header.append("Content-Type: ${session.contentType}\r\n")
                header.append("Accept-Ranges: bytes\r\n")
                header.append("Content-Range: bytes $seekPos-${if (end >= 0) end else "*"}${if (total > 0L) "/$total" else "/*"}\r\n")
                if (remaining >= 0L) header.append("Content-Length: $remaining\r\n")
                header.append("Cache-Control: no-store\r\n")
                header.append("Connection: close\r\n\r\n")
                out.write(header.toString().toByteArray(Charsets.US_ASCII))
                out.flush()

                val buf = ByteArray(CHUNK)
                var readPos = seekPos
                session.consumerPos = readPos
                var silentPolls = 0
                while (sessions[session.config.id] === session && session.active) {
                    val oldestNow = session.oldestOffset
                    if (readPos < oldestNow) {
                        readPos = oldestNow
                        session.consumerPos = readPos
                    }
                    val limit = if (session.finished) session.writePos else session.writePos
                    var available = if (limit > readPos) (limit - readPos) else 0L
                    if (available > CHUNK) available = CHUNK.toLong()
                    if (available <= 0L) {
                        if (session.finished) break
                        silentPolls++
                        if (silentPolls == 40) {
                            TimingLog.log(
                                "dvr: lecteur en attente · amont=${session.downloadError ?: "muet"}" +
                                    " · session=${session.config.id}"
                            )
                        }
                        waitSignal(session, POLL_MS)
                        continue
                    }
                    silentPolls = 0
                    val n = runCatching { ringRead(session, buf, 0, available.toInt(), readPos) }
                        .getOrDefault(0)
                    if (n <= 0) {
                        if (session.finished) break
                        waitSignal(session, POLL_MS)
                        continue
                    }
                    try {
                        out.write(buf, 0, n)
                        out.flush()
                    } catch (e: Exception) {
                        break
                    }
                    readPos += n
                    session.consumerPos = readPos
                    session.bytesServed += n
                    totalBytesServed += n
                }
                out.flush()
                return
            }

            val delayMs = session.config.delaySec * 1000L

            // Attente de départ : jusqu'à ce que le retard demandé soit
            // réellement dans le tampon (mesuré en secondes, pas en octets).
            // On sort aussi si l'amont a échoué, pour ne pas attendre à vide.
            if (initialPlay) {
                val deadline = System.currentTimeMillis() + FIRST_FRAME_WAIT_MS
                while (session.active && !session.finished &&
                    System.currentTimeMillis() < deadline &&
                    limitAt(session, System.currentTimeMillis() - delayMs) <= 0L
                ) {
                    waitSignal(session, POLL_MS)
                }
            }

            // Erreur amont déjà connue : propagation du statut.
            if (session.finished && session.writePos == 0L && session.downloadError != null) {
                val code = if (session.upstreamStatus in 400..599) session.upstreamStatus else 502
                writeStatus(out, code, statusText(code), session.contentType, close = true)
                return
            }

            val oldest = session.oldestOffset
            val now = System.currentTimeMillis()
            val byTime = limitAt(session, now - delayMs)
            var start: Long = when {
                session.finished -> if (byTime > 0) byTime else oldest
                // Relance sur la même session : on repart au bord courant, à la
                // même distance du direct. On ne recule jamais.
                byTime > 0 -> byTime
                else -> maxOf(oldest, requestedStart ?: 0L)
            }
            if (start < oldest) start = oldest
            if (start < 0) start = 0L
            if (start > session.writePos) start = session.writePos
            if (initialPlay && isTs(session)) start = alignTsStart(session, start, oldest)

            val vodRanges = session.config.streamType == StreamType.VOD_HTTP
            if (method == "HEAD") {
                val h = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: ${session.contentType}\r\n" +
                    (if (vodRanges) "Accept-Ranges: bytes\r\n" else "") +
                    (if (vodRanges && session.sourceTotalLength > 0L) "Content-Length: ${session.sourceTotalLength}\r\n" else "") +
                    "Cache-Control: no-store\r\n" +
                    "Connection: close\r\n\r\n"
                out.write(h.toByteArray(Charsets.US_ASCII))
                out.flush()
                return
            }

            val header = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: ${session.contentType}\r\n" +
                (if (vodRanges) "Accept-Ranges: bytes\r\n" else "") +
                (if (vodRanges && session.sourceTotalLength > 0L) "Content-Length: ${session.sourceTotalLength}\r\n" else "") +
                "Cache-Control: no-store\r\n" +
                "Connection: close\r\n\r\n"
            out.write(header.toByteArray(Charsets.US_ASCII))
            out.flush()

            val rate = if (session.rateBytesPerSec > 0L) session.rateBytesPerSec else BYTES_PER_SEC
            val measuredDelay = ((session.writePos - start).coerceAtLeast(0L)) / rate
            TimingLog.log(
                "dvr: lecteur connecté · départ=${start / (1024 * 1024)} Mo" +
                    " · retard mesuré=${measuredDelay}s · tas=${session.writePos / (1024 * 1024)} Mo" +
                    (if (firstRequest) "" else " (reprise)")
            )

            val buf = ByteArray(CHUNK)
            var readPos = start
            session.consumerPos = readPos
            var aligning = initialPlay
            var silentPolls = 0
            while (sessions[session.config.id] === session && session.active) {
                // Rattrapage : le lecteur est sorti de l'anneau.
                val oldestNow = session.oldestOffset
                if (readPos < oldestNow) {
                    readPos = if (isTs(session)) alignTsStart(session, oldestNow, oldestNow) else oldestNow
                    session.consumerPos = readPos
                    aligning = false
                    TimingLog.log(
                        "dvr: lecteur rattrapé par l'anneau · saut en avant · session=${session.config.id}"
                    )
                }
                val disc = session.discontinuityAt
                if (aligning && disc >= 0L && isTs(session)) {
                    readPos = alignTsForward(session, maxOf(readPos, disc), oldestNow)
                    session.consumerPos = readPos
                    aligning = false
                    TimingLog.log(
                        "dvr: reprise après discontinuité · offset=${readPos / (1024 * 1024)} Mo"
                    )
                }

                val limit = if (session.finished) {
                    session.writePos
                } else {
                    limitAt(session, System.currentTimeMillis() - delayMs)
                }
                var available = if (limit > readPos) (limit - readPos) else 0L
                if (available > CHUNK) available = CHUNK.toLong()
                if (disc >= 0L && disc > readPos && disc < readPos + available) {
                    // On s'arrête juste avant la coupure amont, puis on aligne.
                    available = disc - readPos
                    aligning = true
                }
                if (available <= 0L) {
                    if (session.finished) break
                    silentPolls++
                    if (silentPolls == 40) {
                        TimingLog.log(
                            "dvr: lecteur en attente · amont=${session.downloadError ?: "muet"}" +
                                " · ${session.rateBytesPerSec / 1024} Ko/s" +
                                " · session=${session.config.id}"
                        )
                    }
                    // Aucune fin de flux : on garde la réponse ouverte, le
                    // lecteur bufferise et repart seul au retour des octets.
                    waitSignal(session, POLL_MS)
                    continue
                }
                silentPolls = 0
                val n = runCatching { ringRead(session, buf, 0, available.toInt(), readPos) }
                    .getOrDefault(0)
                if (n <= 0) {
                    if (session.finished) break
                    waitSignal(session, POLL_MS)
                    continue
                }
                try {
                    out.write(buf, 0, n)
                    out.flush()
                } catch (e: Exception) {
                    break
                }
                readPos += n
                session.consumerPos = readPos
                session.bytesServed += n
                totalBytesServed += n
            }
            out.flush()
        }
    }

    private fun writeStatus(
        out: BufferedOutputStream,
        code: Int,
        reason: String,
        contentType: String,
        close: Boolean,
        body: String? = null
    ) {
        val bytes = body?.toByteArray(Charsets.UTF_8)
        val h = StringBuilder()
        h.append("HTTP/1.1 $code $reason\r\n")
        h.append("Content-Type: $contentType\r\n")
        if (bytes != null) h.append("Content-Length: ${bytes.size}\r\n")
        h.append("Cache-Control: no-store\r\n")
        if (close) h.append("Connection: close\r\n")
        h.append("\r\n")
        out.write(h.toString().toByteArray(Charsets.US_ASCII))
        if (bytes != null) out.write(bytes)
        out.flush()
    }

    private fun statusText(code: Int): String = when (code) {
        200 -> "OK"
        206 -> "Partial Content"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        408 -> "Request Timeout"
        416 -> "Range Not Satisfiable"
        429 -> "Too Many Requests"
        502 -> "Bad Gateway"
        503 -> "Service Unavailable"
        504 -> "Gateway Timeout"
        else -> "Error"
    }

    private fun buildMetrics(): String {
        val sb = StringBuilder()
        sb.append("sessions=${sessions.size}\n")
        sb.append("totalSessions=$totalSessions\n")
        sb.append("totalBytesServed=$totalBytesServed\n")
        sb.append("totalReconnects=$totalReconnects\n")
        for ((id, s) in sessions) {
            val rate = if (s.rateBytesPerSec > 0L) s.rateBytesPerSec else BYTES_PER_SEC
            val lagMs = ((s.writePos - s.consumerPos).coerceAtLeast(0L)) * 1000L / rate
            sb.append("session.$id.writePos=${s.writePos}\n")
            sb.append("session.$id.oldest=${s.oldestOffset}\n")
            sb.append("session.$id.consumerPos=${s.consumerPos}\n")
            sb.append("session.$id.lagSec=${lagMs / 1000}\n")
            sb.append("session.$id.rateKBps=${s.rateBytesPerSec / 1024}\n")
            sb.append("session.$id.reconnects=${s.reconnects}\n")
            sb.append("session.$id.finished=${s.finished}\n")
            sb.append("session.$id.upstream=${s.downloadError ?: "ok"}\n")
        }
        return sb.toString()
    }
}
