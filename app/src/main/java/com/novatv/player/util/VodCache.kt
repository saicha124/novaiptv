package com.novatv.player.util

import android.content.Context
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import java.io.File

/**
 * Cache disque des films et épisodes : ce qui a déjà été lu n'est pas
 * retéléchargé, ce qui supprime la plupart des coupures en VOD. Limité à
 * 800 Mo, les titres les moins récemment lus étant évincés en premier.
 *
 * Le direct n'y passe jamais : un flux live n'a pas de fin et remplirait le
 * cache sans jamais resservir.
 */
object VodCache {

    const val MAX_BYTES = 800L * 1024L * 1024L

    @Volatile
    private var cache: SimpleCache? = null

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
        }
    }
}
