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
 * Le cache va d'abord sur une clé USB ou une carte si elle est inscriptible
 * et dispose d'assez de place ; sinon il reste sur le stockage interne. Le
 * répertoire choisi est revérifié à chaque ouverture : si la clé est retirée,
 * le cache est rouvert sur le stockage interne au lieu de planter.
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

    /** Pré-tampon silencieux hors pointe : 65 Mo (guide §2.4). */
    const val PREFETCH_OFFPEAK_BYTES = 65L * 1024L * 1024L

    /** Pré-tampon silencieux de 18 h à 00 h : 200 Mo, environ 2 à 3 min d'avance. */
    const val PREFETCH_PEAK_BYTES = 200L * 1024L * 1024L

    /** Vrai entre 18 h et 23 h 59 : les serveurs brident le plus à ces heures. */
    fun isPeakHours(): Boolean {
        val hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        return hour in 18..23
    }

    /**
     * Tampon disque du direct : les octets déjà lus restent sur le disque, donc
     * une relance après coupure repart sans re-télécharger le début, et un
     * programme en différé peut être rembobiné. Volontairement petit pour ne
     * pas user la mémoire flash des box et ne pas évincer les films.
     */
    const val LIVE_MAX_BYTES = 128L * 1024L * 1024L

    /** Place libre exigée sur un volume avant d'y placer le cache (512 Mo). */
    private const val MIN_FREE_BYTES = 512L * 1024L * 1024L

    @Volatile
    private var cache: SimpleCache? = null

    @Volatile
    private var liveCache: SimpleCache? = null

    /** Répertoire réellement utilisé par le cache VOD ouvert. */
    @Volatile
    private var activeDir: File? = null

    private fun internalDir(context: Context, name: String): File =
        File(context.applicationContext.filesDir, name)

    /**
     * Premier volume amovible (clé USB, carte) inscriptible et assez libre.
     * L'entrée 0 de getExternalFilesDirs() est le stockage interne : ignorée.
     */
    private fun externalDir(context: Context, name: String): File? {
        val dirs = runCatching {
            context.applicationContext.getExternalFilesDirs(null)
        }.getOrNull() ?: return null
        for (index in 1 until dirs.size) {
            val base = dirs[index] ?: continue
            val volume = base.parentFile ?: continue
            if (!volume.canWrite()) continue
            if (volume.usableSpace < MIN_FREE_BYTES) continue
            return File(base, name)
        }
        return null
    }

    /** Cache USB si disponible, sinon stockage interne. */
    private fun pickDir(context: Context, name: String): File =
        externalDir(context, name) ?: internalDir(context, name)

    fun get(context: Context): SimpleCache = synchronized(this) {
        val current = cache
        // Le volume du cache ouvert peut avoir été retiré : on vérifie encore
        // qu'il est inscriptible avant de le réutiliser.
        if (current != null && activeDir?.canWrite() == true) return current
        if (current != null) {
            runCatching { current.release() }
            cache = null
        }
        val dir = pickDir(context, "vod-cache")
        runCatching { if (!dir.exists()) dir.mkdirs() }
        val created = SimpleCache(
            dir,
            LeastRecentlyUsedCacheEvictor(MAX_BYTES),
            StandaloneDatabaseProvider(context.applicationContext)
        )
        activeDir = dir
        cache = created
        created
    }

    /** Cache séparé du direct (voir [LIVE_MAX_BYTES]), toujours en interne. */
    fun live(context: Context): SimpleCache {
        liveCache?.let { return it }
        synchronized(this) {
            liveCache?.let { return it }
            val created = SimpleCache(
                internalDir(context, "live-cache"),
                LeastRecentlyUsedCacheEvictor(LIVE_MAX_BYTES),
                StandaloneDatabaseProvider(context.applicationContext)
            )
            liveCache = created
            return created
        }
    }

    /** Taille occupée sur le disque, en octets (0 si le cache n'est pas ouvert). */
    fun size(context: Context): Long {
        val folder = activeDir ?: pickDir(context, "vod-cache")
        if (!folder.exists()) return 0L
        return folder.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    /** Vide le cache ; il sera rouvert à la prochaine lecture. */
    fun clear(context: Context) {
        synchronized(this) {
            runCatching { cache?.release() }
            cache = null
            activeDir = null
            runCatching { internalDir(context, "vod-cache").deleteRecursively() }
            runCatching { externalDir(context, "vod-cache")?.deleteRecursively() }
            runCatching { liveCache?.release() }
            liveCache = null
            runCatching { internalDir(context, "live-cache").deleteRecursively() }
        }
    }

    /**
     * Efface la copie en cache d'une adresse. Utilisé après une erreur 416 :
     * la copie locale ne correspond plus au fichier servi, il faut la jeter
     * pour repartir de l'origine au lieu de renvoyer la même plage.
     */
    fun removeResource(context: Context, url: String) {
        if (url.isBlank()) return
        runCatching { get(context).removeResource(url) }
    }

    /**
     * Octets déjà écrits dans le cache disque pour [url] à partir de
     * [fromBytes] (0 si le cache est fermé). La position sert à la reprise :
     * on mesure l'avance à partir de l'endroit où la lecture va repartir.
     */
    fun cachedBytes(context: Context, url: String, fromBytes: Long = 0L): Long {
        if (url.isBlank()) return 0L
        return runCatching {
            get(context).getCachedBytes(url, fromBytes.coerceAtLeast(0L), Long.MAX_VALUE)
        }.getOrDefault(0L)
    }

    /**
     * Précharge les premiers [maxBytes] octets de [url] dans le cache disque,
     * sans bloquer l'interface : à appeler depuis un fil d'arrière-plan.
     * Les erreurs sont absorbées (réseau, portail indisponible) : le cache
     * reste simplement vide et la lecture retéléchargera normalement.
     */
    fun prefetch(
        context: Context,
        url: String,
        maxBytes: Long = PREFETCH_BYTES,
        fromBytes: Long = 0L
    ) {
        if (url.isBlank()) return
        runCatching {
            val app = context.applicationContext as? App ?: return
            val repo = app.repo
            if (!repo.store.vodCache) return
            val cache = get(context)
            val http = OkHttpDataSource.Factory(repo.mediaFanoutClient())
            val upstream = DefaultDataSource.Factory(context.applicationContext, http)
            val cacheDataSource = CacheDataSource.Factory()
                .setCache(cache)
                .setUpstreamDataSourceFactory(upstream)
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
                .createDataSource()
            val dataSpec = androidx.media3.datasource.DataSpec.Builder()
                .setUri(Uri.parse(url))
                .setPosition(fromBytes.coerceAtLeast(0L))
                .setLength(maxBytes)
                .build()
            CacheWriter(cacheDataSource, dataSpec, ByteArray(64 * 1024), null).cache()
        }
    }
}
