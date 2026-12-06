package com.novatv.player.util

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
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
import com.novatv.player.data.Store
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.novatv.player.model.VodEpisode
import com.novatv.player.model.VodItem
import java.io.File
import java.util.concurrent.Executors

@UnstableApi
object OfflineDownloads {

    private var cache: SimpleCache? = null
    private var dbProvider: StandaloneDatabaseProvider? = null
    private var manager: DownloadManager? = null

    private const val CACHE_DIR = "offline-downloads"
    private const val SERIES_MAP_PREF = "novatv_download_series_map"
    private const val EPISODE_LABEL_PREF = "novatv_download_episode_labels"
    private const val DOWNLOADED_ITEMS_PREF = "novatv_downloaded_vod_items"
    private const val CHANNEL_ID = "novatv_downloads"
    private val gson = Gson()

    fun downloadCache(context: Context): SimpleCache {
        cache?.let { return it }
        synchronized(this) {
            cache?.let { return it }
            val appContext = context.applicationContext
            val created = SimpleCache(
                storageDir(appContext),
                NoOpCacheEvictor(),
                databaseProvider(appContext)
            )
            cache = created
            return created
        }
    }

    /**
     * Dossier des fichiers hors-ligne : mémoire interne de l'application, ou
     * dossier propre à l'application sur une clé USB (`Android/data/...`), qui
     * ne demande aucun droit et survit aux redémarrages.
     */
    fun storageDir(context: Context): File {
        val appContext = context.applicationContext
        val external = runCatching {
            (appContext as App).repo.store.downloadStorage == "external"
        }.getOrDefault(false)
        val root = if (external) {
            val dirs = appContext.getExternalFilesDirs(null)
            dirs.getOrNull(1) ?: appContext.getExternalFilesDir(null) ?: appContext.filesDir
        } else {
            appContext.filesDir
        }
        return File(root, CACHE_DIR)
    }

    /** Vrai si un support externe (clé USB) est monté pour les téléchargements. */
    fun externalStorageAvailable(context: Context): Boolean =
        context.applicationContext.getExternalFilesDirs(null).getOrNull(1) != null

    /** Libère le cache et le gestionnaire (changement de support de stockage). */
    fun releaseStorage() {
        synchronized(this) {
            runCatching { manager?.release() }
            manager = null
            runCatching { cache?.release() }
            cache = null
        }
    }

    /** Vrai si au moins un téléchargement est connu (pour bloquer un changement de support). */
    fun hasDownloads(context: Context): Boolean = allDownloads(context).isNotEmpty()

    /**
     * Vérifie qu'un téléchargement annoncé complet a bien ses données sur le
     * disque. Si elles manquent (fichier effacé, cache reconstruit), la fiche
     * est retirée pour proposer un nouveau téléchargement au lieu d'une lecture
     * qui échoue.
     */
    fun verify(context: Context, contentId: String): Boolean {
        if (contentId.isBlank()) return false
        val download = getDownload(context, contentId) ?: return false
        if (download.state != Download.STATE_COMPLETED) return false
        val cache = downloadCache(context)
        val key = download.request.customCacheKey ?: download.request.uri.toString()
        val length = download.contentLength.coerceAtLeast(1L)
        val cached = runCatching {
            cache.isCached(key, 0L, length) ||
                cache.getCachedSpans(key).isNotEmpty() ||
                cache.keys.any { it.contains(contentId) }
        }.getOrDefault(false)
        if (!cached) remove(context, contentId)
        return cached
    }

    /**
     * Supprime les téléchargements terminés les plus anciens jusqu'à libérer
     * [neededBytes]. Renvoie le nombre de titres retirés.
     */
    fun deleteOldestCompleted(context: Context, neededBytes: Long): Int {
        if (neededBytes <= 0L) return 0
        var freed = 0L
        var count = 0
        allDownloads(context)
            .filter { it.state == Download.STATE_COMPLETED }
            .sortedBy { it.updateTimeMs }
            .forEach { download ->
                if (freed >= neededBytes) return@forEach
                freed += download.contentLength.coerceAtLeast(0L)
                remove(context, download.request.id)
                count++
            }
        return count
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
                // Un seul téléchargement à la fois par défaut : deux flux
                // simultanés saturent la box et coupent la lecture en cours.
                maxParallelDownloads = runCatching {
                    repo.store.downloadParallel
                }.getOrDefault(1)
            }
            manager = created
            return created
        }
    }

    /** Crée le canal de notification utilisé par le service de téléchargement. */
    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Téléchargements hors-ligne",
            NotificationManager.IMPORTANCE_LOW
        )
        nm.createNotificationChannel(channel)
    }

    /** Vrai si le titre a été entièrement téléchargé. */
    fun isDownloaded(context: Context, contentId: String): Boolean {
        if (contentId.isBlank()) return false
        val download = runCatching { downloadManager(context).downloadIndex.getDownload(contentId) }.getOrNull()
        return download != null && download.state == Download.STATE_COMPLETED
    }

    /** Vrai si un téléchargement complet existe pour ce titre (recherche tolérante). */
    fun isDownloadedAny(context: Context, contentId: String): Boolean {
        val d = findDownload(context, contentId)
        return d != null && d.state == Download.STATE_COMPLETED
    }

    /** Téléchargements actuellement en cours/connus du gestionnaire (avec progression live). */
    fun currentDownloads(context: Context): List<Download> {
        return runCatching { downloadManager(context).currentDownloads }.getOrNull().orEmpty()
    }

    /** Renvoie le téléchargement associé (pour rejouer avec les bons flux). */
    fun getDownload(context: Context, contentId: String): Download? {
        if (contentId.isBlank()) return null
        // Progression live : on privilégie les téléchargements en cours du gestionnaire.
        val live = currentDownloads(context).firstOrNull { it.request.id == contentId }
        if (live != null) return live
        return runCatching { downloadManager(context).downloadIndex.getDownload(contentId) }.getOrNull()
    }

    /**
     * Recherche tolérante d'un téléchargement : par id direct, puis parmi tous
     * les téléchargements liés à une série (seriesOf == contentId) ou dont
     * l'identifiant contient le contentId. Évite les échecs de lecture hors
     * ligne quand l'id du titre ne correspond pas exactement à l'id du
     * téléchargement.
     */
    fun findDownload(context: Context, contentId: String): Download? {
        if (contentId.isBlank()) return null
        val direct = getDownload(context, contentId)
        if (direct != null) return direct
        val all = allDownloads(context)
        // Série : tout téléchargement dont la série parente est contentId.
        val bySeries = all.firstOrNull { seriesOf(context, it.request.id) == contentId }
        if (bySeries != null) return bySeries
        // Repli : identifiant qui contient le contentId (anciens téléchargements).
        return all.firstOrNull { it.request.id.contains(contentId) || contentId.contains(it.request.id) }
    }

    /** Tous les téléchargements connus du gestionnaire. */
    fun allDownloads(context: Context): List<Download> {
        val result = LinkedHashMap<String, Download>()
        // Téléchargements terminés / historiques (base de données).
        runCatching {
            val cursor = downloadManager(context).downloadIndex.getDownloads()
            cursor.use {
                while (it.moveToNext()) {
                    val d = it.getDownload()
                    result[d.request.id] = d
                }
            }
        }
        // Téléchargements en cours : progression live, écrase l'entrée persistée.
        currentDownloads(context).forEach { d -> result[d.request.id] = d }
        return result.values.toList()
    }

    /** Téléchargements filtrés par état. */
    fun downloadsByState(context: Context, vararg states: Int): List<Download> {
        val wanted = states.toSet()
        return allDownloads(context).filter { it.state in wanted }
    }

    // ---------------------------------------------------------------- série

    private fun seriesPrefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(SERIES_MAP_PREF, Context.MODE_PRIVATE)

    /** Mémorise l'association épisode → série pour la progression et la lecture. */
    fun recordSeries(context: Context, seriesId: String, episodeId: String) {
        if (seriesId.isBlank() || episodeId.isBlank()) return
        seriesPrefs(context).edit().putString(episodeId, seriesId).apply()
    }

    /** Série parente d'un épisode téléchargé (ou vide). */
    fun seriesOf(context: Context, episodeId: String): String =
        seriesPrefs(context).getString(episodeId, "").orEmpty()

    private fun episodeLabelPrefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(EPISODE_LABEL_PREF, Context.MODE_PRIVATE)

    /**
     * Mémorise l'association et le libellé court (« S1E2 ») de chaque épisode
     * connu, pour que les listes de téléchargements affichent « Série · S1E2 »
     * plutôt que l'identifiant technique du fournisseur.
     */
    fun recordEpisodes(context: Context, seriesId: String, episodes: List<VodEpisode>) {
        if (seriesId.isBlank() || episodes.isEmpty()) return
        val prefs = episodeLabelPrefs(context)
        val series = seriesPrefs(context).edit()
        val labels = prefs.edit()
        episodes.forEach { episode ->
            if (episode.id.isBlank()) return@forEach
            series.putString(episode.id, seriesId)
            if (episode.season > 0 && episode.number > 0) {
                labels.putString(episode.id, "S${episode.season}E${episode.number}")
            }
        }
        series.apply()
        labels.apply()
    }

    /** Libellé court d'un épisode téléchargé (« S1E2 », ou vide si inconnu). */
    fun episodeLabel(context: Context, episodeId: String): String =
        episodeLabelPrefs(context).getString(episodeId, "").orEmpty()

    /** Épisodes déjà associés à une série. */
    fun episodesOfSeries(context: Context, seriesId: String): List<String> =
        seriesPrefs(context).all.filterValues { it == seriesId }.keys.toList()

    /**
     * Téléchargement représentatif d'un titre pour l'affichage dans une grille :
     * film → par son id ; série → le premier téléchargement actif/complet de
     * ses épisodes connus.
     */
    fun getDownloadForItem(context: Context, item: VodItem): Download? {
        return if (item.kind == VodItem.KIND_SERIES) {
            val episodes = episodesOfSeries(context, item.id)
            val candidates = (episodes + item.id).distinct()
            candidates.firstNotNullOfOrNull { getDownload(context, it) }
                ?: findDownload(context, item.id)
        } else {
            getDownload(context, item.id) ?: findDownload(context, item.id)
        }
    }

    /** Ensemble des ids de séries ayant au moins un téléchargement. */
    fun seriesDownloadIds(context: Context): Set<String> =
        allDownloads(context).mapNotNullTo(HashSet()) { seriesOf(context, it.request.id).takeIf { s -> s.isNotBlank() } }

    // ---------------------------------------------------------------- titres téléchargés persistés

    private fun downloadedItemsPrefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(DOWNLOADED_ITEMS_PREF, Context.MODE_PRIVATE)

    /** Tous les VodItem persistés comme téléchargés (tout état). */
    fun downloadedVodItemsAll(context: Context): List<VodItem> {
        val raw = downloadedItemsPrefs(context).getString("items", "").orEmpty()
        if (raw.isBlank()) return emptyList()
        return runCatching {
            gson.fromJson<List<VodItem>>(raw, object : TypeToken<List<VodItem>>() {}.type)
        }.getOrNull().orEmpty()
    }

    /** Titres téléchargés persistés, filtrés par type (film/série). */
    fun downloadedVodItems(context: Context, kind: String): List<VodItem> =
        downloadedVodItemsAll(context).filter { it.kind == kind }

    /** Mémorise un titre au démarrage de son téléchargement. */
    fun recordDownloadedItem(context: Context, item: VodItem?) {
        if (item == null || item.id.isBlank()) return
        val list = downloadedVodItemsAll(context).toMutableList()
        list.removeAll { it.id == item.id }
        list.add(item)
        downloadedItemsPrefs(context).edit()
            .putString("items", gson.toJson(list))
            .apply()
    }

    /** Retire un titre persisté (et son marqueur d'invite) à la suppression. */
    fun forgetDownloadedItem(context: Context, contentId: String) {
        if (contentId.isBlank()) return
        val seriesId = seriesOf(context, contentId)
        val targetIds = if (seriesId.isNotBlank()) setOf(seriesId, contentId) else setOf(contentId)
        val list = downloadedVodItemsAll(context).filterNot { it.id in targetIds }
        downloadedItemsPrefs(context).edit()
            .putString("items", gson.toJson(list))
            .apply()
    }

    // ---------------------------------------------------------------- invite de fin de téléchargement

    private fun promptedPrefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences("novatv_download_prompted", Context.MODE_PRIVATE)

    /** Vrai si l'invite « Lire / Supprimer » a déjà été affichée pour ce titre. */
    fun isPrompted(context: Context, contentId: String): Boolean {
        if (contentId.isBlank()) return false
        return promptedPrefs(context).getBoolean(contentId, false)
    }

    /** Marque le titre comme déjà proposé (pour ne pas réafficher l'invite). */
    fun markPrompted(context: Context, contentId: String) {
        if (contentId.isBlank()) return
        promptedPrefs(context).edit().putBoolean(contentId, true).apply()
    }

    /** Efface le marqueur (par ex. après suppression, pour réinviter au prochain téléchargement). */
    fun clearPrompted(context: Context, contentId: String) {
        if (contentId.isBlank()) return
        promptedPrefs(context).edit().remove(contentId).apply()
    }

    /**
     * Lance le téléchargement d'un titre. Pour les flux adaptatifs (HLS), le
     * [DownloadHelper] choisit les pistes par défaut avant d'enregistrer la
     * requête ; pour un fichier direct, la requête est tout de même créée.
     */
    fun download(context: Context, url: String, contentId: String = url, item: VodItem? = null) {
        if (url.isBlank() || contentId.isBlank()) return
        val appContext = context.applicationContext
        val app = appContext as App
        // Wi-Fi uniquement : sur le réseau mobile, le téléchargement n'est pas
        // lancé (le réglage évite de consommer le forfait de l'abonnement).
        if (app.repo.store.downloadWifiOnly && !isOnWifi(appContext)) {
            android.widget.Toast.makeText(
                appContext,
                "Téléchargement en attente d'un réseau Wi-Fi",
                android.widget.Toast.LENGTH_SHORT
            ).show()
            return
        }
        val repo = app.repo
        val renderers = DefaultRenderersFactory(appContext)
        val upstream = OkHttpDataSource.Factory(repo.mediaClient())
        val mediaItem = MediaItem.fromUri(url)
        // Le titre est mémorisé dès le départ pour que la catégorie
        // « Téléchargements » l'affiche avec sa barre de progression.
        recordDownloadedItem(appContext, item)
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

    /**
     * Reprend les téléchargements interrompus par l'arrêt de l'application.
     *
     * Le service de téléchargement ne redémarre pas tout seul après la fin du
     * processus : les téléchargements restent alors bloqués en file. Démarrer le
     * service suffit à les reprendre (ceux arrêtés volontairement, dont le
     * `stopReason` n'est pas nul, restent arrêtés).
     */
    fun resumePending(context: Context) {
        val appContext = context.applicationContext
        // Wi-Fi uniquement : on ne relance rien sur le réseau mobile ; la file
        // repartira au prochain démarrage sur un réseau Wi-Fi.
        if ((appContext as App).repo.store.downloadWifiOnly && !isOnWifi(appContext)) return
        val pending = runCatching {
            allDownloads(appContext).any {
                it.stopReason == Download.STOP_REASON_NONE &&
                    (it.state == Download.STATE_DOWNLOADING || it.state == Download.STATE_QUEUED)
            }
        }.getOrDefault(false)
        if (!pending) return
        runCatching { DownloadService.start(appContext, NovaDownloadService::class.java) }
    }

    /** Arrête (met en pause) un téléchargement en cours sans le supprimer. */
    fun stop(context: Context, contentId: String) {
        if (contentId.isBlank()) return
        val appContext = context.applicationContext
        DownloadService.sendSetStopReason(
            appContext,
            NovaDownloadService::class.java,
            contentId,
            1,
            false
        )
    }

    /** Reprend un téléchargement précédemment arrêté. */
    fun resume(context: Context, contentId: String) {
        if (contentId.isBlank()) return
        val appContext = context.applicationContext
        DownloadService.sendSetStopReason(
            appContext,
            NovaDownloadService::class.java,
            contentId,
            0,
            false
        )
    }

    /** Vrai si la connexion active est un réseau Wi-Fi (ou filaire). */
    fun isOnWifi(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return true
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    // Cache court pour éviter de reparcourir le dossier à chaque rendu.
    @Volatile private var cachedSizeBytes: Long = -1L
    @Volatile private var cachedSizeAt: Long = 0L

    /** Espace disque occupé par les téléchargements hors-ligne. */
    fun cacheSizeBytes(context: Context): Long {
        val now = System.currentTimeMillis()
        if (cachedSizeBytes >= 0L && now - cachedSizeAt < 2_000L) return cachedSizeBytes
        val computed = runCatching {
            storageDir(context)
                .walkTopDown()
                .filter { it.isFile }
                .sumOf { it.length() }
        }.getOrDefault(0L)
        cachedSizeBytes = computed
        cachedSizeAt = now
        return computed
    }

    /** Espace disque encore disponible pour l'application. */
    fun freeSpaceBytes(context: Context): Long =
        runCatching { storageDir(context).usableSpace }.getOrDefault(0L)

    /** Formate un nombre d'octets en unité lisible (o, Ko, Mo, Go). */
    fun formatBytes(bytes: Long): String {
        if (bytes < 0) return "0 o"
        val units = arrayOf("o", "Ko", "Mo", "Go", "To")
        var value = bytes.toDouble()
        var idx = 0
        while (value >= 1024 && idx < units.lastIndex) {
            value /= 1024
            idx++
        }
        return if (idx == 0) "${bytes} o" else String.format(java.util.Locale.FRANCE, "%.1f %s", value, units[idx])
    }

    /**
     * Supprime tous les téléchargements d'un titre, quel que soit son état
     * (en cours, arrêté, échoué ou terminé). Pour une série, tous ses épisodes
     * connus sont retirés.
     */
    fun removeItem(context: Context, item: VodItem) {
        val appContext = context.applicationContext
        val ids = if (item.kind == VodItem.KIND_SERIES) {
            val episodes = episodesOfSeries(appContext, item.id)
            val linked = allDownloads(appContext)
                .map { it.request.id }
                .filter { seriesOf(appContext, it) == item.id }
            // Téléchargements dont l'identifiant est directement celui du titre
            // (anciens téléchargements ou téléchargement sans épisode associé).
            val direct = allDownloads(appContext)
                .map { it.request.id }
                .filter { it == item.id }
            (episodes + linked + direct + item.id).distinct()
        } else {
            // On retire aussi tout téléchargement dont l'identifiant correspond
            // au titre, au cas où le titre aurait été téléchargé sous un autre id.
            val direct = allDownloads(appContext)
                .map { it.request.id }
                .filter { it == item.id }
            (direct + item.id).distinct()
        }
        ids.forEach { remove(appContext, it) }
        forgetDownloadedItem(appContext, item.id)
    }

    /** Supprime un téléchargement (et ses données sur le disque). */
    fun remove(context: Context, contentId: String) {
        if (contentId.isBlank()) return
        val appContext = context.applicationContext
        clearPrompted(appContext, contentId)
        forgetDownloadedItem(appContext, contentId)
        episodeLabelPrefs(appContext).edit().remove(contentId).apply()
        DownloadService.sendRemoveDownload(
            appContext,
            NovaDownloadService::class.java,
            contentId,
            false
        )
    }
}
