package com.novatv.player.data

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Enregistre un flux live dans un fichier `.ts`.
 * - Flux HLS : suit la playlist et concatène les segments au fur et à mesure.
 * - Flux continu (MPEG-TS / HTTP progressif) : copie le flux jusqu'à l'arrêt.
 */
class Recorder(private val http: OkHttpClient) {

    private val stopFlag = AtomicBoolean(false)

    @Volatile
    var bytesWritten: Long = 0L
        private set

    fun stop() {
        stopFlag.set(true)
    }

    fun record(
        url: String,
        target: File,
        endTime: Long,
        onProgress: (Long) -> Unit = {}
    ): Boolean {
        stopFlag.set(false)
        bytesWritten = 0L
        return try {
            val head = fetchText(url, 300_000)
            val ok = if (head != null && head.contains("#EXTM3U")) {
                recordHls(url, head, target, endTime, onProgress)
            } else {
                recordDirect(url, target, endTime, onProgress)
            }
            ok && target.exists() && target.length() > 0
        } catch (error: Throwable) {
            target.exists() && target.length() > 0
        }
    }

    private fun recordHls(
        url: String,
        firstPlaylist: String,
        target: File,
        endTime: Long,
        onProgress: (Long) -> Unit
    ): Boolean {
        var playlistUrl = url
        var pending = firstPlaylist
        if (pending.contains("#EXT-X-STREAM-INF")) {
            val variant = pending.lineSequence()
                .map { it.trim() }
                .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
            if (variant != null) {
                playlistUrl = resolve(url, variant)
                fetchText(playlistUrl)?.let { pending = it }
            }
        }

        val seen = LinkedHashSet<String>()
        var targetDuration = 6
        while (!stopFlag.get() && System.currentTimeMillis() < endTime) {
            var playlist = pending
            if (playlist.isBlank()) {
                playlist = fetchText(playlistUrl) ?: break
            }
            pending = ""
            targetDuration = Regex("#EXT-X-TARGETDURATION:\\s*(\\d+)")
                .find(playlist)?.groupValues?.get(1)?.toIntOrNull() ?: targetDuration
            val segments = playlist.lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") }
                .map { resolve(playlistUrl, it) }
                .toList()
            for (segment in segments) {
                if (stopFlag.get()) break
                if (seen.contains(segment)) continue
                if (append(segment, target)) {
                    seen.add(segment)
                    onProgress(bytesWritten)
                }
            }
            if (seen.size > 400) {
                val iterator = seen.iterator()
                repeat(200) {
                    if (iterator.hasNext()) {
                        iterator.next()
                        iterator.remove()
                    }
                }
            }
            if (playlist.contains("#EXT-X-ENDLIST")) break
            Thread.sleep((targetDuration * 1000L / 2).coerceIn(1000L, 8000L))
        }
        return target.length() > 0
    }

    private fun append(segmentUrl: String, target: File): Boolean {
        val request = Request.Builder()
            .url(segmentUrl)
            .header("User-Agent", M3u.USER_AGENT)
            .build()
        return try {
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return false
                val body = response.body ?: return false
                val input = body.byteStream()
                FileOutputStream(target, true).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (!stopFlag.get()) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        bytesWritten += read
                    }
                    output.flush()
                }
                true
            }
        } catch (error: Throwable) {
            false
        }
    }

    private fun recordDirect(
        url: String,
        target: File,
        endTime: Long,
        onProgress: (Long) -> Unit
    ): Boolean {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", M3u.USER_AGENT)
            .build()
        return try {
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return false
                val body = response.body ?: return false
                val input = body.byteStream()
                FileOutputStream(target, true).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var lastReport = 0L
                    while (!stopFlag.get() && System.currentTimeMillis() < endTime) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        bytesWritten += read
                        val now = System.currentTimeMillis()
                        if (now - lastReport > 3000) {
                            output.flush()
                            lastReport = now
                            onProgress(bytesWritten)
                        }
                    }
                    output.flush()
                }
                true
            }
        } catch (error: Throwable) {
            false
        }
    }

    private fun fetchText(url: String, maxBytes: Int = 512_000): String? {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", M3u.USER_AGENT)
            .build()
        return try {
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val body = response.body ?: return null
                val input = body.byteStream()
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(16 * 1024)
                while (out.size() < maxBytes) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    out.write(buffer, 0, read)
                }
                out.toString("UTF-8")
            }
        } catch (error: Throwable) {
            null
        }
    }

    private fun resolve(base: String, relative: String): String {
        if (relative.startsWith("http://") || relative.startsWith("https://")) return relative
        return base.toHttpUrlOrNull()?.resolve(relative)?.toString() ?: relative
    }
}
