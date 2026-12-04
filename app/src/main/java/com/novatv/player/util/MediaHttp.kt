package com.novatv.player.util

import android.content.Context
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.novatv.player.App
import com.novatv.player.util.OfflineDownloads

/**
 * Sources média HTTP du lecteur. Le client utilisé est celui de [com.novatv.player.data.Repo]
 * dédié à la lecture : sans `callTimeout`, avec les en-têtes MAG/Stalker appliqués
 * à chaque requête (User-Agent, MAC, jeton). Sans eux, les portails Stalker
 * répondent 401/403 et ExoPlayer affiche « Lecture impossible » /
 * `BAD_HTTP_STATUS`.
 */
object MediaHttp {

    /**
     * Source média pour un titre téléchargé hors-ligne : lecture depuis le cache
     * dédié, sans écriture et sans dépendre du réseau.
     */
    @androidx.media3.common.util.UnstableApi
    fun offlineMediaSourceFactory(context: Context): DefaultMediaSourceFactory {
        val repo = (context.applicationContext as App).repo
        val http = OkHttpDataSource.Factory(repo.mediaClient())
        val dataSource = CacheDataSource.Factory()
            .setCache(OfflineDownloads.downloadCache(context))
            .setUpstreamDataSourceFactory(http)
            .setCacheWriteDataSinkFactory(null)
        return DefaultMediaSourceFactory(dataSource)
    }

    fun mediaSourceFactory(context: Context, cacheable: Boolean = false): DefaultMediaSourceFactory {
        val repo = (context.applicationContext as App).repo
        val http = OkHttpDataSource.Factory(repo.mediaClient())
        var dataSource: DataSource.Factory =
            DefaultDataSource.Factory(context.applicationContext, http)
        if (cacheable) {
            // Ce qui a déjà été lu vient du disque : moins de coupures, et la
            // reprise d'un film repart sans retélécharger le début.
            dataSource = CacheDataSource.Factory()
                .setCache(VodCache.get(context))
                .setUpstreamDataSourceFactory(dataSource)
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        }
        return DefaultMediaSourceFactory(dataSource)
    }

    /**
     * Variante du multi-écrans : le client autorise beaucoup plus de requêtes
     * simultanées par hôte, sinon les segments des quatre flux se bloquent
     * mutuellement et chaque tuile se fige au bout de quelques secondes.
     */
    fun fanoutMediaSourceFactory(context: Context): DefaultMediaSourceFactory {
        val repo = (context.applicationContext as App).repo
        val http = OkHttpDataSource.Factory(repo.mediaFanoutClient())
        val dataSource = DefaultDataSource.Factory(context.applicationContext, http)
        return DefaultMediaSourceFactory(dataSource)
    }
}
