package com.novatv.player.util

import android.content.Context
import com.novatv.player.App

import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import okhttp3.Call
import okhttp3.Request
import kotlin.concurrent.thread

@androidx.media3.common.util.UnstableApi
object LiveDvr {

    const val BYTES_PER_SEC = 1_100_000L
    private const val MARGIN_SEC = 60L
    private const val CHUNK = 64 * 1024
    private const val FIRST_FRAME_WAIT_MS = 60_000L

    @Volatile
    private var running = false
    @Volatile
    private var server: ServerSocket? = null
    @Volatile
    private var buffer: ByteArray? = null
    @Volatile
    private var capacity = 0
    @Volatile
    private var writePos = 0L
    @Volatile
    private var finished = false
    @Volatile
    private var downloadError: String? = null
    @Volatile
    private var delayBytes = 0L
    @Volatile
    private var contentType = "video/mp2t"
    @Volatile
    private var sourceContentLength = -1L

    @Volatile
    private var writerThread: Thread? = null
    @Volatile
    private var acceptThread: Thread? = null
    @Volatile
    private var currentCall: Call? = null

    val isActive: Boolean get() = running
    val writePosBytes: Long get() = writePos
    val isFinished: Boolean get() = finished

    fun start(context: Context, sourceUrl: String, delaySec: Int): String {
        if (sourceUrl.isBlank()) return ""
        stop()
        val repo = (context.applicationContext as? App)?.repo ?: return ""
        val client = repo.mediaClient()
        val delay = delaySec.coerceIn(30, 300)
        delayBytes = delay * BYTES_PER_SEC
        // Budget mémoire pour le tampon DVR : on borne la taille à la mémoire
        // réelle de l'appareil, comme pour la réserve ExoPlayer, afin d'éviter
        // les OOM lors du zapping de chaînes. Le retard demandé (delayBytes)
        // doit toujours tenir dans le tampon, on ne le réduit donc jamais.
        val lowEnd = (context.applicationContext as? App)?.repo?.store?.let {
            it.lowEndMode || it.ecoMode
        } ?: false
        val divisor = if (lowEnd) 4L else 3L
        val wantedCapacity = (delay + MARGIN_SEC) * BYTES_PER_SEC
        val heapBudget = (Runtime.getRuntime().maxMemory() / divisor)
            .coerceAtLeast(delayBytes)
        val boundedCapacity = minOf(wantedCapacity, heapBudget)
            .coerceAtLeast(delayBytes)
        // Allocation défensive : si même la taille bornée échoue, on réduit
        // progressivement (sans jamais descendre sous delayBytes).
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
            // Dernier recours : allocation exacte du retard.
            try {
                buf = ByteArray(delayBytes.toInt())
                cap = delayBytes
            } catch (e: OutOfMemoryError) {
                running = false
                TimingLog.log("dvr: impossible d'allouer le tampon · ${e.message}")
                return ""
            }
        }
        capacity = cap.toInt()
        buffer = buf
        writePos = 0L
        finished = false
        downloadError = null
        running = true
        contentType = "video/mp2t"
        sourceContentLength = -1L

        val sock = ServerSocket()
        sock.reuseAddress = true
        try {
            sock.bind(InetSocketAddress("127.0.0.1", 0))
        } catch (e: Exception) {
            running = false
            runCatching { sock.close() }
            TimingLog.log("dvr: impossible d'ouvrir le port local · ${e.message}")
            return ""
        }
        server = sock
        val port = sock.localPort
        val localUrl = "http://127.0.0.1:$port/"

        writerThread = thread(name = "LiveDvr-writer", isDaemon = true) {
            writerLoop(client, sourceUrl, buf, capacity)
        }
        acceptThread = thread(name = "LiveDvr-accept", isDaemon = true) {
            acceptLoop(sock)
        }

        TimingLog.log("dvr: démarré · retard=${delay}s · tampon=${capacity / (1024 * 1024)} Mo · url=$localUrl")
        return localUrl
    }

    fun stop() {
        running = false
        runCatching { currentCall?.cancel() }
        currentCall = null
        runCatching { server?.close() }
        // On attend la fin des fils avant de libérer le tampon, pour qu'aucun
        // gros tableau ne reste référencé lors de la prochaine allocation (évite
        // les OOM lors du zapping de chaînes).
        writerThread?.interrupt()
        acceptThread?.interrupt()
        runCatching { writerThread?.join(2000) }
        runCatching { acceptThread?.join(2000) }
        writerThread = null
        acceptThread = null
        server = null
        buffer = null
        writePos = 0L
        finished = false
        downloadError = null
    }

    private fun writerLoop(client: okhttp3.OkHttpClient, sourceUrl: String, buf: ByteArray, cap: Int) {
        try {
            val request = Request.Builder().url(sourceUrl).build()
            val call = client.newCall(request)
            currentCall = call
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    downloadError = "HTTP ${response.code}"
                    finished = true
                    return
                }
                response.body?.contentType()?.toString()?.let { ct ->
                    if (ct.isNotBlank()) contentType = ct
                }
                sourceContentLength = response.body?.contentLength() ?: -1L
                val input = response.body?.byteStream() ?: run {
                    downloadError = "corps vide"
                    finished = true
                    return
                }
                val chunk = ByteArray(CHUNK)
                while (running) {
                    val n = input.read(chunk)
                    if (n < 0) {
                        finished = true
                        break
                    }
                    if (n == 0) continue
                    var off = 0
                    while (off < n && running) {
                        val pos = (writePos % cap).toInt()
                        val space = cap - pos
                        val toWrite = minOf(n - off, space)
                        System.arraycopy(chunk, off, buf, pos, toWrite)
                        off += toWrite
                        writePos += toWrite
                    }
                }
            }
        } catch (e: Exception) {
            if (running) downloadError = e.message
            finished = true
        } finally {
            currentCall = null
        }
        TimingLog.log("dvr: écriture terminée · ${writePos / (1024 * 1024)} Mo" +
            (downloadError?.let { " · erreur=$it" } ?: ""))
    }

    private fun acceptLoop(sock: ServerSocket) {
        while (running && !sock.isClosed) {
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
        val parts = requestLine.split(" ", limit = 3)
        if (parts.size < 2) return null
        val method = parts[0]
        val path = parts[1]
        val headers = LinkedHashMap<String, String>()
        var count = 0
        while (count < 256) {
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

    private fun serveClient(client: Socket) {
        client.use { c ->
            c.soTimeout = 15_000
            val req = readRequest(c.getInputStream()) ?: return
            c.soTimeout = 0
            val out = BufferedOutputStream(c.getOutputStream())
            val method = req.method.uppercase()
            val rangeHeader = req.headers["range"]

            var rangeStart: Long? = null
            var rangeEnd: Long? = null
            if (rangeHeader != null) {
                val m = Regex("bytes=(\\d+)-(\\d*)", RegexOption.IGNORE_CASE).find(rangeHeader.trim())
                if (m != null) {
                    rangeStart = m.groupValues[1].toLongOrNull()
                    val endStr = m.groupValues[2]
                    if (endStr.isNotBlank()) rangeEnd = endStr.toLongOrNull()
                }
            }

            // Flux live (pas de taille connue / TS) : démarrage avec retard de
            // delayBytes pour garder un tampon en avance. Flux VOD (taille connue
            // ou conteneur fichier) : démarrage à l'octet 0 pour conserver les
            // en-têtes du conteneur, le tampon restant en avance.
            val liveMode = (sourceContentLength <= 0L) ||
                contentType.contains("mp2t", ignoreCase = true) ||
                contentType.contains("mpeg", ignoreCase = true)

            var waited = 0L
            if (rangeStart == null) {
                if (liveMode) {
                    while (running && !finished && writePos < delayBytes) {
                        Thread.sleep(200)
                        waited += 200
                        if (waited > FIRST_FRAME_WAIT_MS) break
                    }
                } else {
                    while (running && !finished && writePos == 0L) {
                        Thread.sleep(200)
                        waited += 200
                        if (waited > FIRST_FRAME_WAIT_MS) break
                    }
                }
            }
            if (rangeStart != null) {
                while (running && !finished && rangeStart >= writePos) {
                    Thread.sleep(50)
                    waited += 50
                    if (waited > FIRST_FRAME_WAIT_MS) break
                }
            }

            val oldest = (writePos - capacity).coerceAtLeast(0L)
            var start: Long = rangeStart ?: if (liveMode) {
                (writePos - delayBytes).coerceAtLeast(0L)
            } else {
                0L
            }
            // Une plage demandée avant le plus vieil octet encore disponible
            // (déjà écrasé par l'anneau) est ramenée au plus vieil octet
            // disponible plutôt que de refuser la requête : le lecteur reprend
            // alors au plus loin possible dans le tampon.
            if (start < oldest) start = oldest
            if (rangeStart != null) rangeStart = start

            if (start > writePos) {
                val h = "HTTP/1.1 416 Range Not Satisfiable\r\n" +
                    "Content-Type: $contentType\r\n" +
                    "Content-Range: bytes */*\r\n" +
                    "Connection: close\r\n\r\n"
                out.write(h.toByteArray(Charsets.US_ASCII))
                out.flush()
                return
            }

            if (method == "HEAD") {
                val status = if (rangeStart != null) "206 Partial Content" else "200 OK"
                val h = "HTTP/1.1 $status\r\n" +
                    "Content-Type: $contentType\r\n" +
                    "Cache-Control: no-store\r\n" +
                    "Accept-Ranges: bytes\r\n" +
                    "Connection: close\r\n\r\n"
                out.write(h.toByteArray(Charsets.US_ASCII))
                out.flush()
                return
            }

            val status = if (rangeStart != null) "206 Partial Content" else "200 OK"
            val endForHeader = if (rangeEnd != null) {
                minOf(rangeEnd, writePos - 1).coerceAtLeast(start)
            } else {
                (writePos - 1).coerceAtLeast(start)
            }
            val totalStr = if (sourceContentLength > 0L) sourceContentLength.toString() else "*"
            val header = if (rangeStart != null) {
                "HTTP/1.1 $status\r\n" +
                    "Content-Type: $contentType\r\n" +
                    "Cache-Control: no-store\r\n" +
                    "Accept-Ranges: bytes\r\n" +
                    "Content-Range: bytes $start-$endForHeader/$totalStr\r\n" +
                    "Connection: close\r\n\r\n"
            } else {
                "HTTP/1.1 $status\r\n" +
                    "Content-Type: $contentType\r\n" +
                    "Cache-Control: no-store\r\n" +
                    "Accept-Ranges: bytes\r\n" +
                    "Connection: close\r\n\r\n"
            }
            out.write(header.toByteArray(Charsets.US_ASCII))
            out.flush()

            var readPos = start
            while (running) {
                val oldestNow = (writePos - capacity).coerceAtLeast(0L)
                if (readPos < oldestNow) {
                    readPos = oldestNow
                    TimingLog.log("dvr: lecteur rattrapé par l'anneau · saut en avant")
                }
                while (running && readPos >= writePos && !finished) {
                    Thread.sleep(50)
                }
                if (!running) break
                var available = (writePos - readPos).coerceAtLeast(0L).toInt().coerceAtMost(CHUNK)
                if (available <= 0) {
                    if (finished) break
                    continue
                }
                if (rangeEnd != null) {
                    val remaining = (rangeEnd - readPos + 1)
                    if (remaining <= 0) break
                    available = available.coerceAtMost(remaining.toInt().coerceAtMost(CHUNK))
                }
                val buf = buffer ?: break
                var off = 0
                while (off < available) {
                    val idx = ((readPos + off) % capacity).toInt()
                    val chunk = minOf(available - off, capacity - idx)
                    out.write(buf, idx, chunk)
                    off += chunk
                }
                readPos += available
                out.flush()
                if (rangeEnd != null && readPos > rangeEnd) break
                if (finished && readPos >= writePos) break
            }
            out.flush()
        }
    }

    fun isHls(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains(".m3u8") || lower.contains("m3u8")
    }
}
