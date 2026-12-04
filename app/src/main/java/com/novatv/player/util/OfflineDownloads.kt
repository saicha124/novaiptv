package com.novatv.player.util

import android.app.Notification
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadHelper
import androidx.media3.exoplayer.offline.DownloadManager
import androidx.media3.exoplayer.offline.DownloadNotificationHelper
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.media3.exoplayer.offline.DownloadService
import com.novatv.player.App
import com.novatv.player.R
import java.io.File
import java.util.concurrent.Executors

/**
 * Téléchargements hors-ligne des films et épisodes via Media3.
 *
 * Un cache dédié ([downloadCache]) conserve les contenus complets sans
 * éviction : un titre téléchargé reste lisible sans réseau. Le cache de
 * streaming habituel ([VodCache]) reste indépendant.
 */
@UnstableApi
object OfflineDownloads {

    private var cache: SimpleCache? = null
    private var dbProvider: StandaloneDatabaseProvider? = null
    private var manager: DownloadManager? = null

    private const val CACHE_DIR = "offline-downloads"

    fun downloadCache(context: Context): SimpleCache {
        cache?.let { return it }
        synchronized(this) {
            cache?.let { return it }
            val appContext = context.applicationContext
            val created = SimpleCache(
                File(appContext.filesDir, CACHE_DIR),
                NoOpCacheEvictor(),
                databaseProvider(appContext)
            )
            cache = created
            return created
        }
    }

    fun databaseProvider(context: Context): StandaloneDatabaseProvider {
        dbProvider?.let { return it }
        synchronized(this) {
            dbProvider?.let { return it }
            val created = StandaloneDatabaseProvider(context.applicationContext)
            dbProvider = created
            return created
        }
    }

    fun downloadManager(context: Context): DownloadManager {
        manager?.let { return it }
        synchronized(this) {
            manager?.let { return it }
            val appContext = context.applicationContext
            val repo = (appContext as App).repo
            val created = DownloadManager(
                appContext,
                databaseProvider(appContext),
                downloadCache(appContext),
                OkHttpDataSource.Factory(repo.mediaClient()),
                Executors.newSingleThreadExecutor()
            ).apply {
                maxParallelDownloads = 2
            }
            manager = created
            return created
        }
    }

    /** Vrai si le titre a été entièrement téléchargé. */
    fun isDownloaded(context: Context, contentId: String): Boolean {
        if (contentId.isBlank()) return false
        val download = downloadManager(context).downloadIndex.getDownload(contentId)
        return download != null && download.state == Download.STATE_COMPLETED
    }

    /** Renvoie le téléchargement associé (pour rejouer avec les bons flux). */
    fun getDownload(context: Context, contentId: String): Download? {
        if (contentId.isBlank()) return null
        return downloadManager(context).downloadIndex.getDownload(contentId)
    }

    /**
     * Lance le téléchargement d'un titre. Pour les flux adaptatifs (HLS), le
     * [DownloadHelper] choisit les pistes par défaut avant d'enregistrer la
     * requête ; pour un fichier direct, la requête est tout de même créée.
     */
    fun download(context: Context, url: String, contentId: String = url) {
        if (url.isBlank() || contentId.isBlank()) return
        val appContext = context.applicationContext
        val repo = (appContext as App).repo
        val renderers = DefaultRenderersFactory(appContext)
        val upstream = OkHttpDataSource.Factory(repo.mediaClient())
        val mediaItem = MediaItem.fromUri(url)
        val helper = DownloadHelper.forMediaItem(appContext, mediaItem, renderers, upstream)
        helper.prepare(object : DownloadHelper.Callback {
            override fun onPrepared(helper: DownloadHelper) {
                val request = helper.getDownloadRequest(contentId, null)
                DownloadService.sendAddDownload(
                    appContext,
                    NovaDownloadService::class.java,
                    request,
                    false
                )
                helper.release()
            }

            override fun onPrepareError(helper: DownloadHelper, error: java.io.IOException) {
                helper.release()
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    android.widget.Toast.makeText(
                        appContext,
                        "Échec du téléchargement (lien expiré ?)",
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                }
            }
        })
    }

    /** Supprime un téléchargement (et ses données sur le disque). */
    fun remove(context: Context, contentId: String) {
        if (contentId.isBlank()) return
        val appContext = context.applicationContext
        DownloadService.sendRemoveDownload(
            appContext,
            NovaDownloadService::class.java,
            contentId,
            false
        )
    }
}
