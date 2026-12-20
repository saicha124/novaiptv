package com.novatv.player.util

import android.content.Context
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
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
     * Tentatives internes d'ExoPlayer avant d'abandonner un segment : au lieu
     * de remonter une erreur dès la première coupure réseau (puis d'afficher
     * « Lecture impossible » et de relancer tout le flux), le lecteur réessaie
     * le même segment avec un délai croissant. C'est ce qui absorbe les micro-
     * coupures des heures chargées (18 h–00 h).
     */
    private const val MEDIA_RETRY_COUNT = 6

    private fun retryPolicy(): DefaultLoadErrorHandlingPolicy =
        DefaultLoadErrorHandlingPolicy(MEDIA_RETRY_COUNT)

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
            .setLoadErrorHandlingPolicy(retryPolicy())
    }

    /**
     * Source média qui court-circuite [CacheDataSource] pour les adresses locales
     * (`127.0.0.1` / `localhost`). Les proxys [com.novatv.player.util.LiveDvr]
     * et [com.novatv.player.playback.PopcornProxy] gèrent déjà leur propre tampon
     * disque : les recacher dans SimpleCache doublait les écritures flash et
     * provoquait des erreurs 416.
     */
    private class LoopbackBypassDataSourceFactory(
        private val directFactory: DataSource.Factory,
        private val cachedFactory: DataSource.Factory
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = object : DataSource {
            private var delegate: DataSource? = null
            private val listeners = ArrayList<androidx.media3.datasource.TransferListener>()

            override fun addTransferListener(transferListener: androidx.media3.datasource.TransferListener) {
                listeners.add(transferListener)
                delegate?.addTransferListener(transferListener)
            }

            override fun open(dataSpec: androidx.media3.datasource.DataSpec): Long {
                val host = dataSpec.uri.host?.lowercase().orEmpty()
                val loopback = host == "127.0.0.1" || host == "localhost" || host == "::1"
                val chosen = if (loopback) directFactory.createDataSource()
                else cachedFactory.createDataSource()
                listeners.forEach { chosen.addTransferListener(it) }
                delegate = chosen
                return chosen.open(dataSpec)
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                delegate?.read(buffer, offset, length) ?: androidx.media3.common.C.RESULT_END_OF_INPUT

            override fun getUri(): android.net.Uri? = delegate?.uri

            override fun getResponseHeaders(): Map<String, List<String>> =
                delegate?.responseHeaders ?: emptyMap()

            override fun close() {
                delegate?.close()
                delegate = null
            }
        }
    }

    fun mediaSourceFactory(
        context: Context,
        cacheable: Boolean = false,
        liveBuffer: Boolean = false
    ): DefaultMediaSourceFactory {
        val repo = (context.applicationContext as App).repo
        val http = OkHttpDataSource.Factory(repo.mediaClient())
        val base: DataSource.Factory =
            DefaultDataSource.Factory(context.applicationContext, http)
        val dataSource: DataSource.Factory = when {
            cacheable -> {
                // Ce qui a déjà été lu vient du disque : moins de coupures, et la
                // reprise d'un film repart sans retélécharger le début.
                val cached = CacheDataSource.Factory()
                    .setCache(VodCache.get(context))
                    .setUpstreamDataSourceFactory(base)
                    .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
                LoopbackBypassDataSourceFactory(base, cached)
            }
            liveBuffer -> {
                // Tampon disque du direct (hors proxy DVR local qui a déjà son anneau).
                val cached = CacheDataSource.Factory()
                    .setCache(VodCache.live(context))
                    .setUpstreamDataSourceFactory(base)
                    .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
                LoopbackBypassDataSourceFactory(base, cached)
            }
            else -> base
        }
        return DefaultMediaSourceFactory(dataSource)
            .setLoadErrorHandlingPolicy(retryPolicy())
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
            .setLoadErrorHandlingPolicy(retryPolicy())
    }
}
