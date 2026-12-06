package com.novatv.player.util

import android.content.Context
import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.novatv.player.App
import java.io.File

/**
 * Cache disque des films et épisodes : ce qui a déjà été lu n'est pas
 * retéléchargé, ce qui supprime la plupart des coupures en VOD. Porté à
 * 2 Go, les titres les moins récemment lus étant évincés en premier.
 *
 * Le direct n'y passe jamais : un flux live n'a pas de fin et remplirait le
 * cache sans jamais resservir.
 *
 * Le préchargement ([prefetch]) met en cache les premiers mégaoctets d'un
 * titre dès l'ouverture de sa fiche, pour que la lecture démarre sans délai.
 */
@UnstableApi
object VodCache {

    /** Taille maximale du cache disque (2 Go). */
    const val MAX_BYTES = 2L * 1024L * 1024L * 1024L

    /** Taille préchargée par titre (8 Mo suffisent pour démarrer sans coupure). */
    const val PREFETCH_BYTES = 8L * 1024L * 1024L

    /**
     * Tampon disque du direct : les octets déjà lus restent sur le disque, donc
     * une relance après coupure repart sans re-télécharger le début, et un
     * programme en différé peut être rembobiné. Volontairement petit pour ne
     * pas user la mémoire flash des box et ne pas évincer les films.
     */
    const val LIVE_MAX_BYTES = 256L * 1024L * 1024L

    @Volatile
    private var cache: SimpleCache? = null

    @Volatile
    private var liveCache: SimpleCache? = null

    private fun dir(context: Context): File =
        File(context.applicationContext.filesDir, "vod-cache")

    fun get(context: Context): SimpleCache {
        cache?.let { return it }
        synchronized(this) {
            cache?.let { return it }
            val created = SimpleCache(
                dir(context),
                LeastRecentlyUsedCacheEvictor(MAX_BYTES),
                StandaloneDatabaseProvider(context.applicationContext)
            )
            cache = created
            return created
        }
    }

    /** Cache séparé du direct (voir [LIVE_MAX_BYTES]). */
    fun live(context: Context): SimpleCache {
        liveCache?.let { return it }
        synchronized(this) {
            liveCache?.let { return it }
            val created = SimpleCache(
                File(context.applicationContext.filesDir, "live-cache"),
                LeastRecentlyUsedCacheEvictor(LIVE_MAX_BYTES),
                StandaloneDatabaseProvider(context.applicationContext)
            )
            liveCache = created
            return created
        }
    }

    /** Taille occupée sur le disque, en octets (0 si le cache n'est pas ouvert). */
    fun size(context: Context): Long {
        val folder = dir(context)
        if (!folder.exists()) return 0L
        return folder.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    /** Vide le cache ; il sera rouvert à la prochaine lecture. */
    fun clear(context: Context) {
        synchronized(this) {
            runCatching { cache?.release() }
            cache = null
            runCatching { dir(context).deleteRecursively() }
            runCatching { liveCache?.release() }
            liveCache = null
            runCatching { File(context.applicationContext.filesDir, "live-cache").deleteRecursively() }
        }
    }

    /**
     * Précharge les premiers [maxBytes] octets de [url] dans le cache disque,
     * sans bloquer l'interface : à appeler depuis un fil d'arrière-plan.
     * Les erreurs sont absorbées (réseau, portail indisponible) : le cache
     * reste simplement vide et la lecture retéléchargera normalement.
     */
    fun prefetch(context: Context, url: String, maxBytes: Long = PREFETCH_BYTES) {
        if (url.isBlank()) return
        runCatching {
            val app = context.applicationContext as? App ?: return
            val repo = app.repo
            if (!repo.store.vodCache) return
            val cache = get(context)
            val http = OkHttpDataSource.Factory(repo.mediaClient())
            val upstream = DefaultDataSource.Factory(context.applicationContext, http)
            val cacheDataSource = CacheDataSource.Factory()
                .setCache(cache)
                .setUpstreamDataSourceFactory(upstream)
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
                .createDataSource()
            val dataSpec = androidx.media3.datasource.DataSpec.Builder()
                .setUri(Uri.parse(url))
                .setLength(maxBytes)
                .build()
            CacheWriter(cacheDataSource, dataSpec, ByteArray(64 * 1024), null).cache()
        }
    }
}