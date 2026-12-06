package com.novatv.player.util

import android.content.Context
import com.novatv.player.App

import java.io.BufferedOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import okhttp3.Request
import kotlin.concurrent.thread

/**
 * Tampon local de type DVR : télécharge un flux live en continu dans un fichier
 * circulaire et le ressert au lecteur avec un retard configurable (90 s par
 * défaut). Les données déjà lues sont écrasées par l'anneau, donc le disque
 * reste borné. Une coupure réseau n'interrompt plus la lecture : le lecteur
 * continue de lire ce qui est déjà dans le tampon pendant que le téléchargement
 * reprend.
 *
 * Limité aux flux directs (TS progressif). Les flux HLS (.m3u8) ne sont pas
 * proxifiés en v1 : ils gardent le comportement précédent.
 */
@androidx.media3.common.util.UnstableApi
object LiveDvr {

    /** Débit estimé d'un flux HD (octets/s). */
    private const val BYTES_PER_SEC = 1_100_000L
    /** Marge au-delà du retard, pour absorber les variations de débit. */
    private const val MARGIN_SEC = 60L
    /** Taille des chunks lus/écrits. */
    private const val CHUNK = 64 * 1024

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

    private var writerThread: Thread? = null
    private var acceptThread: Thread? = null

    /** Vrai si un DVR est actuellement actif. */
    val isActive: Boolean get() = running

    /**
     * Démarre le tampon sur [sourceUrl] avec un retard de [delaySec] secondes.
     * Renvoie l'URL locale à donner au lecteur, ou "" en cas d'échec.
     */
    fun start(context: Context, sourceUrl: String, delaySec: Int): String {
        if (sourceUrl.isBlank()) return ""
        stop()
        val repo = (context.applicationContext as? App)?.repo ?: return ""
        val client = repo.mediaClient()
        val delay = delaySec.coerceIn(30, 300)
        delayBytes = delay * BYTES_PER_SEC
        capacity = ((delay + MARGIN_SEC) * BYTES_PER_SEC).toInt()
        buffer = ByteArray(capacity)
        writePos = 0L
        finished = false
        downloadError = null
        running = true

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
            writerLoop(client, sourceUrl)
        }
        acceptThread = thread(name = "LiveDvr-accept", isDaemon = true) {
            acceptLoop(sock, delayBytes)
        }

        TimingLog.log("dvr: démarré · retard=${delay}s · tampon=${capacity / (1024 * 1024)} Mo · url=$localUrl")
        return localUrl
    }

    /** Arrête le tampon et libère les ressources. */
    fun stop() {
        running = false
        runCatching { server?.close() }
        server = null
        writerThread?.interrupt()
        acceptThread?.interrupt()
        writerThread = null
        acceptThread = null
        buffer = null
        writePos = 0L
        finished = false
        downloadError = null
    }

    private fun writerLoop(client: okhttp3.OkHttpClient, sourceUrl: String) {
        try {
            val request = Request.Builder().url(sourceUrl).build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    downloadError = "HTTP ${response.code}"
                    finished = true
                    return
                }
                val input = response.body?.byteStream() ?: run {
                    downloadError = "corps vide"
                    finished = true
                    return
                }
                val buf = ByteArray(CHUNK)
                while (running) {
                    val n = input.read(buf)
                    if (n < 0) {
                        finished = true
                        break
                    }
                    if (n == 0) continue
                    var off = 0
                    while (off < n && running) {
                        val pos = (writePos % capacity).toInt()
                        val space = capacity - pos
                        val toWrite = minOf(n - off, space)
                        System.arraycopy(buf, off, buffer!!, pos, toWrite)
                        off += toWrite
                        writePos += toWrite
                    }
                }
            }
        } catch (e: Exception) {
            if (running) downloadError = e.message
            finished = true
        }
        TimingLog.log("dvr: écriture terminée · ${writePos / (1024 * 1024)} Mo" +
            (downloadError?.let { " · erreur=$it" } ?: ""))
    }

    private fun acceptLoop(sock: ServerSocket, delay: Long) {
        while (running && !sock.isClosed) {
            val client = runCatching { sock.accept() }.getOrNull() ?: break
            thread(name = "LiveDvr-serve", isDaemon = true) {
                runCatching { serveClient(client, delay) }
            }
        }
    }

    private fun serveClient(client: Socket, delay: Long) {
        client.use { c ->
            c.soTimeout = 0
            val input = c.getInputStream()
            // Lire la requête HTTP (on l'ignore, on sert tout le tampon).
            readRequest(input)
            val out = BufferedOutputStream(c.getOutputStream())
            val contentType = "video/mp2t"
            val header = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: $contentType\r\n" +
                "Cache-Control: no-store\r\n" +
                "Connection: close\r\n\r\n"
            out.write(header.toByteArray(Charsets.US_ASCII))
            out.flush()

            // Attendre que le tampon ait accumulé le retard demandé.
            var waited = 0L
            while (running && writePos < delay && !finished) {
                Thread.sleep(200)
                waited += 200
                if (waited > 60_000L) break
            }

            // Point de départ avec retard.
            var readPos = (writePos - delay).coerceAtLeast(0L)
            while (running) {
                // Attendre des données disponibles.
                while (running && readPos >= writePos && !finished) {
                    Thread.sleep(50)
                }
                if (!running) break
                val available = (writePos - readPos).toInt().coerceAtMost(CHUNK)
                if (available <= 0) {
                    if (finished) break
                    continue
                }
                var off = 0
                val buf = buffer ?: break
                while (off < available) {
                    val idx = ((readPos + off) % capacity).toInt()
                    val chunk = minOf(available - off, capacity - idx)
                    out.write(buf, idx, chunk)
                    off += chunk
                }
                readPos += available
                out.flush()
                // Si le flux est terminé et qu'on a tout lu, sortir.
                if (finished && readPos >= writePos) break
            }
            out.flush()
        }
    }

    private fun readRequest(input: java.io.InputStream) {
        val head = StringBuilder()
        var last4 = ""
        while (head.length < 8192) {
            val b = runCatching { input.read() }.getOrNull() ?: break
            if (b < 0) break
            val ch = b.toChar()
            head.append(ch)
            last4 = (last4 + ch).takeLast(4)
            if (last4 == "\r\n\r\n") break
        }
    }

    /** Vrai si l'URL ressemble à un flux HLS (non proxifié en v1). */
    fun isHls(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains(".m3u8") || lower.contains("m3u8")
    }
}
