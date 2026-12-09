package com.novatv.player.util

import android.content.Context
import com.novatv.player.App

import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import okhttp3.Call
import okhttp3.Request
import kotlin.concurrent.thread

@androidx.media3.common.util.UnstableApi
object LiveDvr {

    const val BYTES_PER_SEC = 1_100_000L
    private const val MARGIN_SEC = 60L
    private const val CHUNK = 64 * 1024
    private const val FIRST_FRAME_WAIT_MS = 60_000L
    private const val OVERLOAD_BACKPRESSURE_MS = 5_000L
    private const val MAX_HEADER_LINES = 256
    private const val MAX_REQUEST_LINE = 8192

    // ---------- Session ----------

    enum class StreamType { LIVE_TS, LIVE_HLS, VOD_HTTP, VOD_HLS }

    data class SessionConfig(
        val id: String,
        val upstreamUrl: String,
        val headers: Map<String, String>,
        val streamType: StreamType,
        val delaySec: Int,
        val createdAt: Long = System.currentTimeMillis()
    )

    private data class SessionState(
        val config: SessionConfig,
        @Volatile var buffer: ByteArray,
        @Volatile var capacity: Int,
        @Volatile var writePos: Long = 0L,
        @Volatile var finished: Boolean = false,
        @Volatile var downloadError: String? = null,
        @Volatile var upstreamStatus: Int = 0,
        @Volatile var delayBytes: Long,
        @Volatile var contentType: String = "video/mp2t",
        @Volatile var sourceContentLength: Long = -1L,
        @Volatile var overloaded: Boolean = false,
        @Volatile var consumerPos: Long = 0L,
        @Volatile var hasConsumer: Boolean = false,
        @Volatile var bytesServed: Long = 0L,
        @Volatile var writerThread: Thread? = null,
        @Volatile var currentCall: Call? = null,
        @Volatile var active: Boolean = true
    )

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

    // Métriques globales simples.
    @Volatile
    private var totalSessions = 0
    @Volatile
    private var totalOverloads = 0
    @Volatile
    private var totalBytesServed = 0L

    val isActive: Boolean get() = running
    val writePosBytes: Long get() = sessions[currentSessionId]?.writePos ?: 0L
    val isFinished: Boolean get() = sessions[currentSessionId]?.finished ?: false

    // ---------- API publique ----------

    fun start(context: Context, sourceUrl: String, delaySec: Int): String {
        if (sourceUrl.isBlank()) return ""
        stop()
        val repo = (context.applicationContext as? App)?.repo ?: return ""
        val client = repo.mediaClient()
        val delay = delaySec.coerceIn(30, 300)
        val lowEnd = repo.store.let { it.lowEndMode || it.ecoMode }
        val divisor = if (lowEnd) 4L else 3L
        val delayBytes = delay * BYTES_PER_SEC
        val wantedCapacity = (delay + MARGIN_SEC) * BYTES_PER_SEC
        val heapBudget = (Runtime.getRuntime().maxMemory() / divisor)
            .coerceAtLeast(delayBytes)
        val boundedCapacity = minOf(wantedCapacity, heapBudget)
            .coerceAtLeast(delayBytes)
        var cap = boundedCapacity
        var buf: ByteArray? = null
        var lastCap = -1L
        while (cap >= delayBytes && cap != lastCap) {
            lastCap = cap
            try {
                buf = ByteArray(cap.toInt())
                break
            } catch (e: OutOfMemoryError) {
                TimingLog.log("dvr: OOM à ${cap / (1024 * 1024)} Mo · réduction")
                cap = (cap * 3 / 4).coerceAtLeast(delayBytes)
            }
        }
        if (buf == null) {
            try {
                buf = ByteArray(delayBytes.toInt())
                cap = delayBytes
            } catch (e: OutOfMemoryError) {
                TimingLog.log("dvr: impossible d'allouer le tampon · ${e.message}")
                return ""
            }
        }
        val nonNullBuf = buf

        val id = UUID.randomUUID().toString()
        val session = SessionState(
            config = SessionConfig(
                id = id,
                upstreamUrl = sourceUrl,
                headers = emptyMap(),
                streamType = StreamType.LIVE_TS,
                delaySec = delay
            ),
            buffer = nonNullBuf,
            capacity = cap.toInt(),
            delayBytes = delayBytes
        )
        sessions[id] = session
        currentSessionId = id
        totalSessions++

        // Serveur loopback unique.
        val sock = server ?: run {
            val s = ServerSocket()
            s.reuseAddress = true
            try {
                s.bind(InetSocketAddress("127.0.0.1", 0))
            } catch (e: Exception) {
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
            "dvr: démarré · session=$id · retard=${delay}s · tampon=${cap / (1024 * 1024)} Mo · url=http://127.0.0.1:$port/session/$id/media"
        )
        return "http://127.0.0.1:$port/session/$id/media"
    }

    fun stop() {
        val id = currentSessionId
        if (id != null) {
            val s = sessions.remove(id)
            if (s != null) {
                s.active = false
                runCatching { s.currentCall?.cancel() }
                runCatching { s.writerThread?.interrupt() }
                runCatching { s.writerThread?.join(2000) }
                TimingLog.log(
                    "dvr: arrêt · session=$id · servi=${s.bytesServed / (1024 * 1024)} Mo" +
                        (if (s.overloaded) " · surcharge" else "") +
                        (s.downloadError?.let { " · erreur=$it" } ?: "")
                )
            }
        }
        currentSessionId = null
        // Fermer le serveur si plus aucune session.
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

    fun isHls(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains(".m3u8") || lower.contains("m3u8")
    }

    // ---------- Écriture amont ----------

    private fun writerLoop(client: okhttp3.OkHttpClient, session: SessionState) {
        try {
            val request = Request.Builder().url(session.config.upstreamUrl).build()
            val call = client.newCall(request)
            session.currentCall = call
            call.execute().use { response ->
                session.upstreamStatus = response.code
                if (!response.isSuccessful) {
                    session.downloadError = "HTTP ${response.code}"
                    session.finished = true
                    return
                }
                response.body?.contentType()?.toString()?.let { ct ->
                    if (ct.isNotBlank()) session.contentType = ct
                }
                session.sourceContentLength = response.body?.contentLength() ?: -1L
                val input = response.body?.byteStream() ?: run {
                    session.downloadError = "corps vide"
                    session.finished = true
                    return
                }
                val chunk = ByteArray(CHUNK)
                var backpressureStart = 0L
                while (session.active && sessions.containsValue(session)) {
                    val n = input.read(chunk)
                    if (n < 0) {
                        session.finished = true
                        break
                    }
                    if (n == 0) continue
                    var off = 0
                    while (off < n && running) {
                        // Politique de surcharge : si le consommateur est rattrapé,
                        // on applique une contre-pression bornée puis on arrête
                        // proprement au lieu de corrompre le flux.
                        if (session.hasConsumer) {
                            while (session.active && (session.writePos - session.consumerPos) >= session.capacity) {
                                if (backpressureStart == 0L) backpressureStart = System.currentTimeMillis()
                                if (System.currentTimeMillis() - backpressureStart >= OVERLOAD_BACKPRESSURE_MS) {
                                    session.overloaded = true
                                    totalOverloads++
                                    session.downloadError = "surcharge du tampon"
                                    session.finished = true
                                    TimingLog.log("dvr: surcharge · session=${session.config.id}")
                                    return
                                }
                                Thread.sleep(50)
                            }
                            backpressureStart = 0L
                        }
                        val pos = (session.writePos % session.capacity).toInt()
                        val space = session.capacity - pos
                        val toWrite = minOf(n - off, space)
                        System.arraycopy(chunk, off, session.buffer, pos, toWrite)
                        off += toWrite
                        session.writePos += toWrite
                    }
                }
            }
        } catch (e: Exception) {
            if (session.active) {
                session.downloadError = e.message
                session.upstreamStatus = 502
            }
            session.finished = true
        } finally {
            session.currentCall = null
            TimingLog.log(
                "dvr: écriture terminée · session=${session.config.id} · " +
                    "${session.writePos / (1024 * 1024)} Mo" +
                    (session.downloadError?.let { " · erreur=$it" } ?: "")
            )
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

    private fun serveClient(client: Socket) {
        client.use { c ->
            c.soTimeout = 15_000
            val req = readRequest(c.getInputStream()) ?: return
            c.soTimeout = 0
            val out = BufferedOutputStream(c.getOutputStream())
            val method = req.method
            val port = (server?.localPort ?: 0)

            // Validation de l'hôte (loopback uniquement).
            if (!validHost(req.headers, port)) {
                writeStatus(out, 400, "Bad Request", "text/plain", close = true)
                return
            }
            // Méthodes autorisées.
            if (method != "GET" && method != "HEAD") {
                writeStatus(out, 405, "Method Not Allowed", "text/plain", close = true)
                return
            }

            // Routage.
            val path = req.path.substringBefore("?")
            if (path == "/health") {
                writeStatus(out, 200, "OK", "text/plain", close = true, body = "ok")
                return
            }
            if (path == "/metrics") {
                val text = buildMetrics()
                writeStatus(out, 200, "OK", "text/plain", close = true, body = text)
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

            // Requête Range.
            val rangeHeader = req.headers["range"]
            var rangeStart: Long? = null
            var rangeEnd: Long? = null
            if (rangeHeader != null) {
                val rm = Regex("bytes=(\\d+)-(\\d*)", RegexOption.IGNORE_CASE).find(rangeHeader.trim())
                if (rm == null) {
                    writeStatus(out, 400, "Bad Request", "text/plain", close = true)
                    return
                }
                rangeStart = rm.groupValues[1].toLongOrNull()
                val endStr = rm.groupValues[2]
                if (endStr.isNotBlank()) rangeEnd = endStr.toLongOrNull()
                if (rangeStart == null) {
                    writeStatus(out, 416, "Range Not Satisfiable", "text/plain", close = true)
                    return
                }
            }

            // Attente de la première donnée (remplissage du retard).
            var waited = 0L
            if (rangeStart == null) {
                while (session.active && !session.finished && session.writePos < session.delayBytes) {
                    Thread.sleep(200)
                    waited += 200
                    if (waited > FIRST_FRAME_WAIT_MS) break
                }
            } else {
                while (session.active && !session.finished && rangeStart >= session.writePos) {
                    Thread.sleep(50)
                    waited += 50
                    if (waited > FIRST_FRAME_WAIT_MS) break
                }
            }

            // Erreur amont déjà connue : propagation du statut.
            if (session.finished && session.writePos == 0L && session.downloadError != null) {
                val code = if (session.upstreamStatus in 400..599) session.upstreamStatus else 502
                writeStatus(out, code, statusText(code), session.contentType, close = true)
                return
            }

            session.hasConsumer = true
            val oldest = (session.writePos - session.capacity).coerceAtLeast(0L)
            var start: Long = rangeStart ?: if (isLiveTs(session)) {
                (session.writePos - session.delayBytes).coerceAtLeast(0L)
            } else {
                0L
            }
            if (start < oldest) start = oldest
            if (rangeStart != null) rangeStart = start

            if (start > session.writePos) {
                val h = "HTTP/1.1 416 Range Not Satisfiable\r\n" +
                    "Content-Type: ${session.contentType}\r\n" +
                    "Content-Range: bytes */*\r\n" +
                    "Connection: close\r\n\r\n"
                out.write(h.toByteArray(Charsets.US_ASCII))
                out.flush()
                return
            }

            if (method == "HEAD") {
                val status = if (rangeStart != null) "206 Partial Content" else "200 OK"
                val h = "HTTP/1.1 $status\r\n" +
                    "Content-Type: ${session.contentType}\r\n" +
                    "Cache-Control: no-store\r\n" +
                    "Accept-Ranges: bytes\r\n" +
                    "Connection: close\r\n\r\n"
                out.write(h.toByteArray(Charsets.US_ASCII))
                out.flush()
                return
            }

            val status = if (rangeStart != null) "206 Partial Content" else "200 OK"
            val endForHeader = if (rangeEnd != null) {
                minOf(rangeEnd, session.writePos - 1).coerceAtLeast(start)
            } else {
                (session.writePos - 1).coerceAtLeast(start)
            }
            val totalStr = if (session.sourceContentLength > 0L) session.sourceContentLength.toString() else "*"
            val header = if (rangeStart != null) {
                "HTTP/1.1 $status\r\n" +
                    "Content-Type: ${session.contentType}\r\n" +
                    "Cache-Control: no-store\r\n" +
                    "Accept-Ranges: bytes\r\n" +
                    "Content-Range: bytes $start-$endForHeader/$totalStr\r\n" +
                    "Connection: close\r\n\r\n"
            } else {
                "HTTP/1.1 $status\r\n" +
                    "Content-Type: ${session.contentType}\r\n" +
                    "Cache-Control: no-store\r\n" +
                    "Accept-Ranges: bytes\r\n" +
                    "Connection: close\r\n\r\n"
            }
            out.write(header.toByteArray(Charsets.US_ASCII))
            out.flush()

            var readPos = start
            session.consumerPos = readPos
            while (sessions[session.config.id] === session) {
                val oldestNow = (session.writePos - session.capacity).coerceAtLeast(0L)
                if (readPos < oldestNow) {
                    readPos = oldestNow
                    session.consumerPos = readPos
                    TimingLog.log("dvr: lecteur rattrapé par l'anneau · saut en avant")
                }
                while (session.active && readPos >= session.writePos && !session.finished) {
                    Thread.sleep(50)
                }
                if (!session.active) break
                if (session.overloaded) break
                var available = (session.writePos - readPos).coerceAtLeast(0L).toInt().coerceAtMost(CHUNK)
                if (available <= 0) {
                    if (session.finished) break
                    continue
                }
                if (rangeEnd != null) {
                    val remaining = (rangeEnd - readPos + 1)
                    if (remaining <= 0) break
                    available = available.coerceAtMost(remaining.toInt().coerceAtMost(CHUNK))
                }
                val buf = session.buffer
                var off = 0
                var writeFailed = false
                while (off < available) {
                    val idx = ((readPos + off) % session.capacity).toInt()
                    val chunkLen = minOf(available - off, session.capacity - idx)
                    try {
                        out.write(buf, idx, chunkLen)
                        out.flush()
                    } catch (e: Exception) {
                        writeFailed = true
                        break
                    }
                    off += chunkLen
                }
                if (writeFailed) break
                readPos += available
                session.consumerPos = readPos
                session.bytesServed += available
                totalBytesServed += available
                if (rangeEnd != null && readPos > rangeEnd) break
                if (session.finished && readPos >= session.writePos) break
            }
            out.flush()
        }
    }

    private fun isLiveTs(session: SessionState): Boolean =
        session.config.streamType == StreamType.LIVE_TS ||
            session.contentType.contains("mp2t", ignoreCase = true) ||
            session.contentType.contains("mpeg", ignoreCase = true) ||
            session.sourceContentLength <= 0L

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
        sb.append("totalOverloads=$totalOverloads\n")
        sb.append("totalBytesServed=$totalBytesServed\n")
        for ((id, s) in sessions) {
            sb.append("session.$id.writePos=${s.writePos}\n")
            sb.append("session.$id.finished=${s.finished}\n")
            sb.append("session.$id.overloaded=${s.overloaded}\n")
            sb.append("session.$id.bytesServed=${s.bytesServed}\n")
        }
        return sb.toString()
    }
}
