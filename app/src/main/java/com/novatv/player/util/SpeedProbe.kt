package com.novatv.player.util

import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * Mesure rapide du débit réel d'un flux avant de le lancer.
 *
 * Une requête `Range` de 512 Ko maximum, coupée au bout de [budgetMs] : on
 * obtient un ordre de grandeur du débit sans télécharger tout le film. Sert à
 * choisir une définition adaptée en heures chargées au lieu de laisser le
 * tampon se vider.
 */
object SpeedProbe {

    data class Result(val kbps: Long, val bytes: Long, val elapsedMs: Long) {
        val usable: Boolean get() = kbps > 0
    }

    private const val SAMPLE_BYTES = 512 * 1024
    private const val MAX_SAMPLE_MS = 2_500L

    /**
     * Mesure le débit sur [url]. Renvoie 0 si le flux refuse la requête ou ne
     * répond pas dans le budget (on garde alors la qualité automatique).
     */
    fun measure(
        client: OkHttpClient,
        url: String,
        budgetMs: Long = 1_800L
    ): Result {
        if (url.isBlank()) return Result(0, 0, 0)
        val started = System.currentTimeMillis()
        var total = 0L
        val request = Request.Builder()
            .url(url)
            .header("Range", "bytes=0-${SAMPLE_BYTES - 1}")
            .build()
        return runCatching {
            client.newBuilder()
                .callTimeout(budgetMs + 700L, TimeUnit.MILLISECONDS)
                .readTimeout(budgetMs + 500L, TimeUnit.MILLISECONDS)
                .build()
                .newCall(request)
                .execute()
                .use { response ->
                    if (!response.isSuccessful && response.code != 206) {
                        return Result(0, 0, System.currentTimeMillis() - started)
                    }
                    val body = response.body ?: return Result(0, 0, 0)
                    body.byteStream().use { stream ->
                        val buffer = ByteArray(64 * 1024)
                        while (System.currentTimeMillis() - started < budgetMs &&
                            total < SAMPLE_BYTES
                        ) {
                            val read = stream.read(buffer)
                            if (read <= 0) break
                            total += read
                        }
                    }
                    val elapsed = (System.currentTimeMillis() - started).coerceAtLeast(1L)
                    if (total < 16 * 1024L) return Result(0, total, elapsed)
                    // bits / milliseconde = kb/s
                    val kbps = (total * 8L) / elapsed
                    Result(kbps.coerceAtLeast(1L), total, elapsed)
                }
        }.getOrElse { Result(0, total, System.currentTimeMillis() - started) }
    }

    /** Taille annoncée par le serveur (Content-Length ou Content-Range), 0 si inconnue. */
    fun contentLength(client: OkHttpClient, url: String): Long {
        if (url.isBlank()) return 0L
        val head = runCatching {
            client.newBuilder()
                .callTimeout(4, TimeUnit.SECONDS)
                .build()
                .newCall(Request.Builder().url(url).head().build())
                .execute()
                .use { response ->
                    val length = response.header("Content-Length")?.toLongOrNull() ?: 0L
                    if (length > 0L) return@use length
                    response.header("Content-Range")
                        ?.substringAfterLast('/')
                        ?.toLongOrNull()
                        ?: 0L
                }
        }.getOrDefault(0L)
        if (head > 0L) return head
        return runCatching {
            client.newBuilder()
                .callTimeout(4, TimeUnit.SECONDS)
                .build()
                .newCall(
                    Request.Builder().url(url).header("Range", "bytes=0-0").build()
                )
                .execute()
                .use { response ->
                    response.header("Content-Range")
                        ?.substringAfterLast('/')
                        ?.toLongOrNull()
                        ?: 0L
                }
        }.getOrDefault(0L)
    }

    /** Définition conseillée pour un débit mesuré (index Store.QUALITY_*). */
    fun qualityFor(kbps: Long): Int = when {
        kbps <= 0L -> 0
        kbps < 2_200L -> 3   // 480p
        kbps < 4_500L -> 2   // 720p
        kbps < 9_000L -> 1   // 1080p
        else -> 0            // automatique : le flux décide
    }

    fun qualityLabel(quality: Int): String = when (quality) {
        1 -> "1080p"
        2 -> "720p"
        3 -> "480p"
        else -> "automatique"
    }
}
