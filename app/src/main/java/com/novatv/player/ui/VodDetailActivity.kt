package com.novatv.player.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import coil.load
import com.novatv.player.App
import com.novatv.player.R
import com.novatv.player.data.Repo
import com.novatv.player.databinding.ActivityVodDetailBinding
import com.novatv.player.model.VodDetails
import com.novatv.player.model.VodEpisode
import com.novatv.player.model.VodItem
import com.novatv.player.model.VodSeason
import com.novatv.player.ui.adapter.SeasonShelfAdapter
import androidx.media3.exoplayer.offline.Download
import com.novatv.player.playback.EveningPrepItem
import com.novatv.player.playback.EveningPrepScheduler
import com.novatv.player.playback.PopcornProxy
import com.novatv.player.util.OfflineDownloads
import com.novatv.player.util.PreconnectHelper
import com.novatv.player.util.SpeedProbe
import com.novatv.player.util.VodCache
import com.novatv.player.util.detectLanguage
import com.novatv.player.util.openExternalPlayer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@androidx.media3.common.util.UnstableApi
class VodDetailActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_ITEM = "item"
        const val EXTRA_FROM_DOWNLOADS = "from_downloads"
    }

    private lateinit var binding: ActivityVodDetailBinding
    private val repo: Repo by lazy { (application as App).repo }

    private var item: VodItem? = null
    private var details: VodDetails? = null
    private var seasons: List<VodSeason> = emptyList()
    private var fromDownloads: Boolean = false
    private var preparingEvening: Boolean = false

    private lateinit var shelfAdapter: SeasonShelfAdapter

    private val downloadListener = object : androidx.media3.exoplayer.offline.DownloadManager.Listener {
        override fun onDownloadChanged(
            manager: androidx.media3.exoplayer.offline.DownloadManager,
            download: Download,
            finalException: Exception?
        ) {
            runOnUiThread {
                if (finalException != null) {
                    com.novatv.player.util.TimingLog.log(
                        "téléchargement: erreur ${finalException::class.simpleName} · ${finalException.message}"
                    )
                }
                updateDownloadButton()
                updatePlayButton()
                // À la fin d'un téléchargement, proposer la lecture ou la suppression.
                val current = item ?: return@runOnUiThread
                val target = targetEpisode(details)
                val id = target?.id ?: current.id
                if (download.request.id == id && download.state == Download.STATE_COMPLETED &&
                    !OfflineDownloads.isPrompted(this@VodDetailActivity, id)
                ) {
                    OfflineDownloads.markPrompted(this@VodDetailActivity, id)
                    AlertDialog.Builder(this@VodDetailActivity)
                        .setTitle("Téléchargement terminé")
                        .setMessage("${current.name} est prêt à être lu hors-ligne.")
                        .setPositiveButton("Lire") { _, _ ->
                            if (target != null) playEpisode(target) else playMain()
                        }
                        .setNegativeButton("Supprimer") { _, _ ->
                            binding.btnDownload.text = "Suppression…"
                            OfflineDownloads.remove(this@VodDetailActivity, id)
                        }
                        .setNeutralButton("Fermer", null)
                        .show()
                }
            }
        }

        override fun onDownloadRemoved(
            manager: androidx.media3.exoplayer.offline.DownloadManager,
            download: Download
        ) {
            runOnUiThread {
                updateDownloadButton()
                updatePlayButton()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityVodDetailBinding.inflate(layoutInflater)
        setContentView(binding.root)
        OfflineDownloads.downloadManager(this).addListener(downloadListener)

        val selected = intent.getSerializableExtra(EXTRA_ITEM) as? VodItem
        if (selected == null) {
            finish()
            return
        }
        item = selected
        fromDownloads = intent.getBooleanExtra(EXTRA_FROM_DOWNLOADS, false)

        binding.title.text = selected.name.orEmpty()
        val lang = selected.language.orEmpty().ifBlank { detectLanguage(selected.name.orEmpty() + " " + selected.category.orEmpty()) }
        binding.meta.text = listOf(lang, selected.year.orEmpty(), selected.rating.orEmpty(), selected.category.orEmpty())
            .filter { it.isNotBlank() }
            .joinToString(" · ")
        binding.backdrop.load(selected.poster.orEmpty().takeIf { it.isNotBlank() }) {
            placeholder(R.drawable.bg_poster)
            error(R.drawable.bg_poster)
        }

        shelfAdapter = SeasonShelfAdapter(
            fallbackImage = { details?.backdrop.orEmpty().ifBlank { item?.poster.orEmpty() } },
            onClick = { episode -> playEpisode(episode) }
        )
        binding.seasonList.layoutManager = LinearLayoutManager(this)
        binding.seasonList.adapter = shelfAdapter

        binding.btnPlay.setOnClickListener { playMain() }
        binding.btnDownload.setOnClickListener { downloadTarget() }
        binding.btnDownloadSeason.setOnClickListener { chooseSeasonDownload() }
        binding.btnPrepareEvening.setOnClickListener { onPrepareEveningClick() }
        binding.btnPrepareEvening.setOnLongClickListener {
            onPrepareEveningLongClick()
            true
        }
        binding.btnDownload.setOnLongClickListener {
            val current = item ?: return@setOnLongClickListener true
            val target = targetEpisode(details)
            val id = target?.id ?: current.id
            val existing = OfflineDownloads.getDownload(this, id)
            if (existing != null) {
                AlertDialog.Builder(this)
                    .setTitle("Téléchargement")
                    .setMessage("Supprimer ce téléchargement ?")
                    .setPositiveButton("Supprimer") { _, _ -> removeDownload(id) }
                    .setNegativeButton("Annuler", null)
                    .show()
            }
            true
        }
        binding.btnFavorite.setOnClickListener { toggleFavorite() }
        binding.btnTrailer.setOnClickListener { playTrailer() }
        binding.btnExternal.setOnClickListener { playExternal() }
        binding.btnMyList.setOnClickListener { toggleMyList() }
        binding.btnHistory.setOnClickListener { removeFromHistory() }
        binding.btnTrailer.visibility = View.GONE
        updateFavorite()
        updateMyList()
        updateDownloadButton()

        loadDetails()
    }

    override fun onDestroy() {
        OfflineDownloads.downloadManager(this).removeListener(downloadListener)
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        // Au retour du lecteur, le bouton et la vignette doivent refléter
        // l'épisode réellement vu (y compris après l'enchaînement automatique).
        updatePlayButton()
        updatePlayedHighlight()
        updateDownloadButton()
    }

    /** Encadre l'épisode déjà joué. */
    private fun updatePlayedHighlight() {
        val current = item ?: return
        if (seasons.isEmpty()) return
        val played = repo.store.lastEpisodeId(current.id)
        if (played.isBlank()) return
        shelfAdapter.markPlayed(played)
    }

    private fun loadDetails() {
        val current = item ?: return
        lifecycleScope.launch {
            binding.loading.visibility = View.VISIBLE
            try {
                val loaded = repo.vodDetails(current)
                details = loaded
                bind(loaded)
            } catch (_: Exception) {
                // Hors-ligne ou portail muet : on garde la fiche minimale.
            } finally {
                binding.loading.visibility = View.GONE
            }
        }
    }

    private fun bind(info: VodDetails) {
        val image = info.backdrop.ifBlank { item?.poster.orEmpty() }
        if (image.isNotBlank()) {
            binding.backdrop.load(image) {
                placeholder(R.drawable.bg_poster)
                error(R.drawable.bg_poster)
            }
        }

        binding.plot.text = info.plot
        binding.plot.visibility = if (info.plot.isBlank()) View.GONE else View.VISIBLE
        // Origine du texte : le résumé vient parfois d'IMDb, en anglais.
        val plotSource = if (info.plot.isBlank()) "" else info.plotSource
        binding.plotSource.text =
            if (plotSource.isBlank()) "" else "Source du texte : $plotSource"
        binding.plotSource.visibility =
            if (plotSource.isBlank()) View.GONE else View.VISIBLE
        binding.cast.text = if (info.cast.isBlank()) "" else "Avec : ${info.cast}"
        binding.cast.visibility = if (info.cast.isBlank()) View.GONE else View.VISIBLE
        binding.director.text = if (info.director.isBlank()) "" else "Réalisation : ${info.director}"
        binding.director.visibility = if (info.director.isBlank()) View.GONE else View.VISIBLE

        val meta = listOf(
            info.released,
            info.duration,
            info.rating.takeIf { it.isNotBlank() }?.let { "★ $it" } ?: "",
            info.genre
        ).filter { it.isNotBlank() }.joinToString(" · ")
        if (meta.isNotBlank()) binding.meta.text = meta

        updatePlayButton(info)
        updateDownloadButton()
        binding.btnTrailer.visibility =
            if (info.trailer.isNotBlank()) View.VISIBLE else View.GONE

        seasons = info.seasons
        if (seasons.isNotEmpty()) {
            binding.seasonList.visibility = View.VISIBLE
            val played = item?.let { repo.store.lastEpisodeId(it.id) }.orEmpty()
            shelfAdapter.submit(seasons, played)
            // La fiche s'ouvre sur la saison de l'épisode déjà joué.
            shelfAdapter.focus(played)
        } else {
            binding.seasonList.visibility = View.GONE
            binding.btnPlay.requestFocus()
        }
        // Préchargement léger désactivé sur Stalker et quand le proxy Popcorn
        // est actif : sinon la fiche consomme un second jeton create_link et
        // lance 200 Mo en parallèle de la lecture (coupures et 401/403).
        if (repo.store.sourceMode != com.novatv.player.data.Store.MODE_STALKER && !repo.store.vodCache) {
            lifecycleScope.launch(Dispatchers.IO) {
                val current = item ?: return@launch
                val url = if (seasons.isNotEmpty()) {
                    val target = seasons.flatMap { it.episodes }.firstOrNull()
                    if (target != null) repo.episodeUrl(target) else repo.vodUrl(current)
                } else {
                    repo.vodUrl(current)
                }
                if (url.isNotBlank()) VodCache.prefetch(this@VodDetailActivity, url, VodCache.PREFETCH_BYTES)
            }
        }
    }

    /** Téléchargement représentatif du titre (film ou série) pour la lecture hors-ligne. */
    private fun representativeDownload(): Download? {
        val current = item ?: return null
        return if (current.kind == VodItem.KIND_SERIES) {
            OfflineDownloads.getDownloadForItem(this, current)
        } else {
            OfflineDownloads.findDownload(this, current.id)
        }
    }

    /** Épisode visé par « Regarder » : le dernier lancé, sinon le premier. */
    private fun targetEpisode(info: VodDetails?): VodEpisode? {
        val flat = info?.seasons.orEmpty().flatMap { it.episodes }
        if (flat.isEmpty()) return null
        val last = item?.let { repo.store.lastEpisodeId(it.id) }.orEmpty()
        // Depuis la catégorie Téléchargements (ou hors-ligne), on joue l'épisode
        // effectivement téléchargé plutôt qu'un épisode non disponible.
        val downloaded = flat.firstOrNull { OfflineDownloads.isDownloadedAny(this, it.id) }
        return when {
            fromDownloads && downloaded != null -> downloaded
            last.isNotBlank() -> flat.firstOrNull { it.id == last } ?: flat.first()
            downloaded != null -> downloaded
            else -> flat.first()
        }
    }

    private fun updatePlayButton(info: VodDetails? = details) {
        val current = item ?: return
        val target = targetEpisode(info)
        // Titre déjà téléchargé : la lecture se fait depuis le disque, sans réseau.
        val offlineId = target?.id ?: representativeDownload()?.request?.id ?: current.id
        val offline = offlineDownload(offlineId) != null ||
            (target == null && representativeDownload()?.state == Download.STATE_COMPLETED)
        val resume = if (target != null) {
            repo.store.vodPosition(target.id)
        } else {
            repo.store.vodPosition(current.id)
        }
        val preparedBytes = preparedEveningTargetBytes()
        binding.btnPlay.text = when {
            offline -> "Lire hors ligne"
            preparedBytes > 0L -> {
                val mb = (preparedBytes / (1024L * 1024L)).coerceAtLeast(1L)
                "Lire ($mb Mo en cache)"
            }
            target != null && resume > 20_000L ->
                getString(R.string.resume_episode, target.season, target.number)
            target != null ->
                getString(R.string.watch_episode, target.season, target.number)
            resume > 0L -> getString(R.string.resume)
            else -> getString(R.string.play)
        }
    }

    /** Téléchargement terminé du film ou de l'épisode visé (lecture hors-ligne). */
    private fun offlineDownload(id: String): Download? =
        OfflineDownloads.findDownload(this, id)?.takeIf { it.state == Download.STATE_COMPLETED }

    /** Octets préchargés « Prêt ce soir » pour un identifiant de film ou d'épisode. */
    private fun preparedBytesFor(keyId: String): Long {
        if (keyId.isBlank()) return 0L
        return PopcornProxy.preparedEveningBytes(this, "vod:$keyId")
    }

    /** Octets préchargés « Prêt ce soir » pour le titre ou l'épisode visé. */
    private fun preparedEveningTargetBytes(): Long {
        val current = item ?: return 0L
        val target = targetEpisode(details)
        val keyId = target?.id ?: current.id
        return preparedBytesFor(keyId)
    }

    /** Met à jour le libellé du bouton de téléchargement selon l'état. */
    private fun updateDownloadButton() {
        binding.btnDownloadSeason.visibility =
            if (seasons.isEmpty()) View.GONE else View.VISIBLE
        if (!preparingEvening) {
            val current = item
            val target = targetEpisode(details)
            val keyId = target?.id ?: current?.id.orEmpty()
            val preparedBytes = preparedBytesFor(keyId)
            val preparedMb = (preparedBytes / (1024L * 1024L)).coerceAtLeast(1L)
            binding.btnPrepareEvening.text = if (preparedBytes > 0L) {
                val minutes = PopcornProxy.preparedEveningCoverageSec(this, "vod:$keyId") / 60L
                val cover = if (minutes >= 1L) " · ~$minutes min" else ""
                "✓ Prêt ce soir ($preparedMb Mo$cover · Lire)"
            } else {
                "Préparer ce soir (300 Mo)"
            }
        }
        val target = targetEpisode(details)
        val download = if (target != null) {
            OfflineDownloads.getDownload(this, target.id)
        } else {
            representativeDownload()
        }
        binding.btnDownload.text = when {
            download?.state == Download.STATE_COMPLETED -> "Supprimer"
            download != null &&
                (download.state == Download.STATE_DOWNLOADING ||
                    download.state == Download.STATE_QUEUED) -> {
                val bytes = if (download.contentLength > 0L) {
                    " · ${OfflineDownloads.formatBytes(download.getBytesDownloaded())}/${OfflineDownloads.formatBytes(download.contentLength)}"
                } else ""
                "Arrêter$bytes"
            }
            download?.state == Download.STATE_STOPPED -> {
                val bytes = if (download.contentLength > 0L) {
                    " · ${OfflineDownloads.formatBytes(download.getBytesDownloaded())}/${OfflineDownloads.formatBytes(download.contentLength)}"
                } else ""
                "Reprendre$bytes"
            }
            else -> "Télécharger"
        }
    }

    /** Appui long sur « Prêt ce soir » : lire le cache, l'effacer ou gérer la file. */
    private fun onPrepareEveningLongClick() {
        val current = item ?: return
        if (preparingEvening) {
            prepareForEveningTarget()
            return
        }
        val target = targetEpisode(details)
        val keyId = target?.id ?: current.id
        if (keyId.isBlank()) return
        val prepared = preparedBytesFor(keyId)
        val queue = repo.store.eveningPrepQueue()
        val queued = queue.any { it.vodId == keyId }
        if (prepared <= 0L && !queued) {
            prepareForEveningTarget()
            return
        }
        val mb = (prepared / (1024L * 1024L)).coerceAtLeast(1L)
        val actions = mutableListOf<String>()
        if (prepared > 0L) actions.add("Lire depuis le cache")
        if (prepared > 0L) actions.add("Vider le cache ($mb Mo)")
        if (queued) actions.add("Retirer de la file nocturne")
        AlertDialog.Builder(this)
            .setTitle("Prêt ce soir")
            .setItems(actions.toTypedArray()) { _, which ->
                when (actions[which]) {
                    "Lire depuis le cache" -> if (target != null) playEpisode(target) else playMain()
                    "Retirer de la file nocturne" -> {
                        repo.store.saveEveningPrepQueue(queue.filterNot { it.vodId == keyId })
                        Toast.makeText(this, "Retiré de la file nocturne", Toast.LENGTH_SHORT).show()
                        updateDownloadButton()
                    }
                    else -> clearEveningCache(keyId)
                }
            }
            .setNegativeButton("Fermer", null)
            .show()
    }

    /** Vide le cache « Prêt ce soir » du titre ou de l'épisode visé. */
    private fun clearEveningCache(keyId: String) {
        val freed = PopcornProxy.clearEveningPrep(this, "vod:$keyId")
        repo.store.saveEveningPrepQueue(
            repo.store.eveningPrepQueue().filterNot { it.vodId == keyId }
        )
        updateDownloadButton()
        updatePlayButton()
        val mb = freed / (1024L * 1024L)
        Toast.makeText(
            this,
            if (mb > 0L) "Cache vidé · $mb Mo libérés" else "Cache vidé",
            Toast.LENGTH_SHORT
        ).show()
    }

    /** Bouton « Prêt ce soir » : lance la lecture depuis le cache, ou ouvre la préparation. */
    private fun onPrepareEveningClick() {
        if (preparingEvening) {
            PopcornProxy.cancelEveningPrep()
            preparingEvening = false
            updateDownloadButton()
            Toast.makeText(this, "Préparation soirée annulée", Toast.LENGTH_SHORT).show()
            return
        }
        if (preparedEveningTargetBytes() > 0L) {
            val target = targetEpisode(details)
            if (target != null) playEpisode(target) else playMain()
            return
        }
        prepareForEveningTarget()
    }

    /** Pré-télécharge 300 Mo maintenant ou planifie la préparation pendant les heures creuses (03h–11h). */
    private fun prepareForEveningTarget() {
        if (preparingEvening) {
            PopcornProxy.cancelEveningPrep()
            preparingEvening = false
            updateDownloadButton()
            Toast.makeText(this, "Préparation soirée annulée", Toast.LENGTH_SHORT).show()
            return
        }
        val current = item ?: return
        val target = targetEpisode(details)
        val keyId = target?.id ?: current.id
        if (keyId.isBlank()) return
        details?.url?.takeIf { it.isNotBlank() }?.let { PreconnectHelper.warmUrl(it) }
        val queueSize = repo.store.eveningPrepQueue().size
        val options = mutableListOf(
            "Préparer maintenant (tout le film si la place le permet)",
            "Planifier cette nuit (03h–11h · Wi-Fi)"
        )
        if (queueSize > 0) {
            options.add("Vider la file nocturne ($queueSize)")
        }
        AlertDialog.Builder(this)
            .setTitle("Regarder ce soir sans coupure")
            .setItems(options.toTypedArray()) { _, which ->
                when (which) {
                    0 -> startImmediateEveningPrep(current, target, keyId)
                    1 -> {
                        val title = if (target != null) {
                            "${current.name.orEmpty()} · S${target.season}E${target.number}"
                        } else {
                            current.name.orEmpty()
                        }
                        repo.store.enqueueEveningPrep(
                            EveningPrepItem(
                                vodId = keyId,
                                title = title,
                                cmd = (target?.cmd ?: current.cmd).orEmpty(),
                                episodeNumber = target?.number ?: 0,
                                directUrl = if (target == null) details?.url.orEmpty() else "",
                                targetBytes = Long.MAX_VALUE
                            )
                        )
                        EveningPrepScheduler.schedule(this@VodDetailActivity)
                        Toast.makeText(
                            this@VodDetailActivity,
                            "Planifié pour les heures creuses (03h–11h)",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    2 -> {
                        repo.store.saveEveningPrepQueue(emptyList())
                        EveningPrepScheduler.cancel(this@VodDetailActivity)
                        Toast.makeText(this@VodDetailActivity, "File nocturne vidée", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun startImmediateEveningPrep(
        current: VodItem,
        target: VodEpisode?,
        keyId: String
    ) {
        preparingEvening = true
        binding.btnPrepareEvening.text = "Arrêter (0 Mo)"
        lifecycleScope.launch {
            val url = if (target != null) {
                repo.episodeUrl(target)
            } else {
                repo.vodUrl(current).ifBlank { details?.url.orEmpty() }
            }
            if (url.isBlank()) {
                preparingEvening = false
                updateDownloadButton()
                Toast.makeText(this@VodDetailActivity, R.string.vod_no_play, Toast.LENGTH_SHORT).show()
                return@launch
            }
            var lastUiAt = 0L
            val prepTitle = if (target != null) {
                "${current.name.orEmpty()} · S${target.season}E${target.number}".trim()
            } else {
                current.name.orEmpty()
            }
            val saved = withContext(Dispatchers.IO) {
                PopcornProxy.prepareForEvening(
                    context = this@VodDetailActivity,
                    url = url,
                    cacheKey = "vod:$keyId",
                    targetBytes = Long.MAX_VALUE,
                    title = prepTitle,
                    vodId = keyId,
                    cmd = (target?.cmd ?: current.cmd).orEmpty(),
                    poster = current.poster.orEmpty().ifBlank { target?.image.orEmpty() }
                ) { done, goal ->
                    val now = System.currentTimeMillis()
                    if (now - lastUiAt >= 500L) {
                        lastUiAt = now
                        val dm = done / (1024L * 1024L)
                        val gm = goal / (1024L * 1024L)
                        runOnUiThread {
                            if (preparingEvening) {
                                binding.btnPrepareEvening.text = "Arrêter ($dm/$gm Mo)"
                            }
                        }
                    }
                }
            }
            preparingEvening = false
            val mb = saved / (1024L * 1024L)
            updateDownloadButton()
            Toast.makeText(
                this@VodDetailActivity,
                if (mb > 0L) "Prêt pour ce soir : $mb Mo en cache" else "Préparation interrompue",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    /** Lance le téléchargement du film ou de l'épisode visé. */
    private fun downloadTarget() {
        val current = item ?: return
        val target = targetEpisode(details)
        val id = if (target != null) {
            target.id
        } else {
            representativeDownload()?.request?.id ?: current.id
        }
        val existing = OfflineDownloads.getDownload(this, id)
            ?: if (target == null) representativeDownload() else null
        // Arrêter un téléchargement en cours.
        if (existing != null &&
            (existing.state == Download.STATE_DOWNLOADING ||
                existing.state == Download.STATE_QUEUED)
        ) {
            binding.btnDownload.text = "Arrêt…"
            OfflineDownloads.stop(this, id)
            Toast.makeText(this, "Téléchargement arrêté", Toast.LENGTH_SHORT).show()
            updateDownloadButton()
            return
        }
        // Reprendre un téléchargement arrêté.
        if (existing?.state == Download.STATE_STOPPED) {
            binding.btnDownload.text = "Reprise…"
            OfflineDownloads.resume(this, id)
            Toast.makeText(this, "Téléchargement repris", Toast.LENGTH_SHORT).show()
            updateDownloadButton()
            return
        }
        // Un titre déjà présent peut être supprimé depuis le même bouton,
        // après confirmation (la place libérée ne se récupère pas).
        if (existing?.state == Download.STATE_COMPLETED) {
            AlertDialog.Builder(this)
                .setTitle("Supprimer le téléchargement")
                .setMessage("${current.name.orEmpty()} ne sera plus lisible hors-ligne.")
                .setPositiveButton("Supprimer") { _, _ -> removeDownload(id) }
                .setNegativeButton("Annuler", null)
                .show()
            return
        }
        binding.btnDownload.text = "Téléchargement…"
        lifecycleScope.launch {
            val url = if (target != null) {
                repo.episodeUrl(target)
            } else {
                repo.vodUrl(current).ifBlank { details?.url.orEmpty() }
            }
            if (url.isBlank()) {
                Toast.makeText(this@VodDetailActivity, R.string.vod_no_play, Toast.LENGTH_SHORT)
                    .show()
                updateDownloadButton()
                return@launch
            }
            if (target != null) {
                // Libellés « S1E2 » de tous les épisodes connus : les listes de
                // téléchargements affichent « Série · S1E2 » au lieu d'un id brut.
                OfflineDownloads.recordEpisodes(
                    this@VodDetailActivity,
                    current.id,
                    listOf(target) + details?.seasons.orEmpty().flatMap { season -> season.episodes }
                )
            }
            val estimated = withContext(Dispatchers.IO) {
                SpeedProbe.contentLength(repo.mediaClient(), url)
            }
            freeSpaceFor(estimated) {
                OfflineDownloads.download(this@VodDetailActivity, url, id, current)
                Toast.makeText(
                    this@VodDetailActivity,
                    "Téléchargement lancé",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    /** Choix de la saison à télécharger, avec estimation de la taille. */
    private fun chooseSeasonDownload() {
        val info = details ?: return
        if (info.seasons.isEmpty()) return
        val labels = info.seasons.map { season ->
            "Saison ${season.number} · ${season.episodes.size} épisode(s)"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Télécharger une saison")
            .setItems(labels) { _, which ->
                prepareSeasonDownload(info.seasons[which])
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    /** Résout les liens de la saison, estime la taille, puis met tout en file. */
    private fun prepareSeasonDownload(season: VodSeason) {
        val current = item ?: return
        if (season.episodes.isEmpty()) return
        binding.btnDownloadSeason.text = "Préparation…"
        lifecycleScope.launch {
            val resolved = withContext(Dispatchers.IO) {
                season.episodes.mapNotNull { episode ->
                    val url = runCatching { repo.episodeUrl(episode) }.getOrDefault("")
                    if (url.isBlank()) null else episode to url
                }
            }
            binding.btnDownloadSeason.text = "Télécharger la saison"
            if (resolved.isEmpty()) {
                Toast.makeText(this@VodDetailActivity, R.string.vod_no_play, Toast.LENGTH_SHORT)
                    .show()
                return@launch
            }
            val firstSize = withContext(Dispatchers.IO) {
                SpeedProbe.contentLength(repo.mediaClient(), resolved.first().second)
            }
            val estimated = if (firstSize > 0L) firstSize * resolved.size else 0L
            val sizeText = if (estimated > 0L) {
                "≈ ${OfflineDownloads.formatBytes(estimated)}"
            } else {
                "taille inconnue"
            }
            AlertDialog.Builder(this@VodDetailActivity)
                .setTitle("Saison ${season.number}")
                .setMessage(
                    "${resolved.size} épisode(s) · $sizeText\n" +
                        "Espace libre : ${OfflineDownloads.formatBytes(OfflineDownloads.freeSpaceBytes(this@VodDetailActivity))}\n\n" +
                        "Les épisodes sont ajoutés à la file de téléchargement."
                )
                .setPositiveButton("Télécharger") { _, _ ->
                    freeSpaceFor(estimated) {
                        OfflineDownloads.recordEpisodes(
                            this@VodDetailActivity,
                            current.id,
                            season.episodes
                        )
                        resolved.forEach { (episode, url) ->
                            OfflineDownloads.download(
                                this@VodDetailActivity,
                                url,
                                episode.id,
                                current
                            )
                        }
                        Toast.makeText(
                            this@VodDetailActivity,
                            "${resolved.size} épisode(s) en file",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
                .setNegativeButton("Annuler", null)
                .show()
        }
    }

    /**
     * Espace avant téléchargement : propose de supprimer les titres terminés
     * les plus anciens quand la place manque, au lieu d'échouer en cours de route.
     */
    private fun freeSpaceFor(neededBytes: Long, onReady: () -> Unit) {
        val margin = 300L * 1024L * 1024L
        val free = OfflineDownloads.freeSpaceBytes(this)
        if (neededBytes <= 0L || free >= neededBytes + margin) {
            onReady()
            return
        }
        val missing = neededBytes + margin - free
        val completed = OfflineDownloads.allDownloads(this)
            .filter { it.state == Download.STATE_COMPLETED }
        val reclaimable = completed.sumOf { it.contentLength.coerceAtLeast(0L) }
        if (reclaimable <= 0L) {
            Toast.makeText(
                this,
                "Espace insuffisant : ${OfflineDownloads.formatBytes(free)} libres",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Espace insuffisant")
            .setMessage(
                "Il manque ${OfflineDownloads.formatBytes(missing)}.\n\n" +
                    "Supprimer les téléchargements terminés les plus anciens " +
                    "(${completed.size}) pour continuer ?"
            )
            .setPositiveButton("Libérer et continuer") { _, _ ->
                val removed = OfflineDownloads.deleteOldestCompleted(this, missing)
                Toast.makeText(this, "$removed téléchargement(s) supprimé(s)", Toast.LENGTH_SHORT)
                    .show()
                if (OfflineDownloads.freeSpaceBytes(this) >= neededBytes + margin / 2) {
                    onReady()
                } else {
                    Toast.makeText(this, "Espace encore insuffisant", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    /** Efface un téléchargement et met à jour les boutons de la fiche. */
    private fun removeDownload(id: String) {
        binding.btnDownload.text = "Suppression…"
        OfflineDownloads.remove(this, id)
        Toast.makeText(this, "Téléchargement supprimé", Toast.LENGTH_SHORT).show()
        updateDownloadButton()
        updatePlayButton()
    }

    private fun playMain() {
        val info = details
        val current = item ?: return
        // Série téléchargée ouverte depuis l'écran « Téléchargements » (ou hors
        // ligne) : on joue directement l'épisode disponible sur le disque, sans
        // dépendre des saisons du portail.
        if (current.kind == VodItem.KIND_SERIES &&
            (info == null || info.seasons.isEmpty() ||
                (fromDownloads && representativeDownload()?.state == Download.STATE_COMPLETED))
        ) {
            val download = representativeDownload()
            if (download != null && download.state == Download.STATE_COMPLETED) {
                val label = OfflineDownloads.episodeLabel(this, download.request.id)
                val title = if (label.isNotBlank()) {
                    "${current.name} · $label"
                } else {
                    current.name.orEmpty()
                }
                repo.store.addVodRecent(current)
                startActivity(
                    Intent(this, PlayerActivity::class.java)
                        .putExtra(PlayerActivity.EXTRA_URL, download.request.uri.toString())
                        .putExtra(PlayerActivity.EXTRA_TITLE, title)
                        .putExtra(PlayerActivity.EXTRA_VOD_ID, download.request.id)
                        .putExtra(PlayerActivity.EXTRA_SERIES_ID, current.id)
                        .putExtra(PlayerActivity.EXTRA_POSTER, current.poster.orEmpty())
                        .putExtra(PlayerActivity.EXTRA_START_MS, repo.store.vodPosition(download.request.id))
                )
                return
            }
        }
        if (info != null && info.seasons.isNotEmpty()) {
            val target = targetEpisode(info)
            if (target != null) {
                playEpisode(target)
            } else {
                Toast.makeText(this, R.string.no_episode, Toast.LENGTH_SHORT).show()
            }
            return
        }
        repo.store.addVodRecent(current)
        lifecycleScope.launch {
            // Téléchargé : on joue depuis le disque, sans demander de lien au portail.
            val prepared = preparedBytesFor(current.id)
            // Hors-ligne avec cache prêt : ne pas attendre le portail (timeouts).
            val resolved = if (prepared > 0L && !PopcornProxy.hasNetwork()) {
                ""
            } else {
                runCatching { repo.vodUrl(current) }.getOrDefault("")
                    .ifBlank { details?.url.orEmpty() }
            }
            val url = offlineDownload(current.id)?.request?.uri?.toString()
                ?: resolved.ifBlank { if (prepared > 0L) "popcorn://vod:${current.id}" else "" }
            if (url.isBlank()) {
                Toast.makeText(this@VodDetailActivity, R.string.vod_no_play, Toast.LENGTH_SHORT)
                    .show()
                return@launch
            }
            val intent = Intent(this@VodDetailActivity, PlayerActivity::class.java)
                .putExtra(PlayerActivity.EXTRA_URL, url)
                .putExtra(PlayerActivity.EXTRA_TITLE, current.name)
                .putExtra(PlayerActivity.EXTRA_VOD_ID, current.id)
                .putExtra(PlayerActivity.EXTRA_POSTER, current.poster.orEmpty())
                // Le cmd du film permet de redemander un lien frais si le CDN
                // refuse la lecture (401), comme pour un épisode.
                .putExtra(PlayerActivity.EXTRA_EPISODE_CMD, current.cmd)
                .putExtra(PlayerActivity.EXTRA_START_MS, repo.store.vodPosition(current.id))
            if (prepared > 0L) intent.putExtra(PlayerActivity.EXTRA_OFFLINE_CACHE, true)
            startActivity(intent)
        }
    }

    /** Ouvre le titre (ou le premier épisode) dans VLC / MX Player. */
    private fun playExternal() {
        val current = item ?: return
        val episode = targetEpisode(details)
        lifecycleScope.launch {
            val url = if (episode != null) {
                repo.episodeUrl(episode)
            } else {
                repo.vodUrl(current).ifBlank { details?.url.orEmpty() }
            }
            if (url.isBlank()) {
                Toast.makeText(this@VodDetailActivity, R.string.vod_no_play, Toast.LENGTH_SHORT)
                    .show()
                return@launch
            }
            val title = if (episode != null) {
                "${current.name} · S${episode.season}E${episode.number}".trim()
            } else {
                current.name
            }
            openExternalPlayer(this@VodDetailActivity, url, title)
        }
    }

    private fun playTrailer() {
        val trailer = details?.trailer.orEmpty()
        if (trailer.isBlank()) {
            Toast.makeText(this, R.string.trailer_unavailable, Toast.LENGTH_SHORT).show()
            return
        }
        startActivity(
            Intent(this, PlayerActivity::class.java)
                .putExtra(PlayerActivity.EXTRA_URL, trailer)
                .putExtra(PlayerActivity.EXTRA_TITLE, "${item?.name.orEmpty()} · Bande annonce")
        )
    }

    private fun playEpisode(episode: VodEpisode) {
        val current = item ?: return
        repo.store.addVodRecent(current)
        // La fiche rouvrira sur cet épisode : bouton « Regarder » et reprise.
        repo.store.setLastEpisode(current.id, episode.id)
        updatePlayButton()
        val base = item?.name.orEmpty()
        lifecycleScope.launch {
            // Téléchargé : on joue depuis le disque, sans demander de lien au portail.
            val downloaded = offlineDownload(episode.id)
            if (downloaded == null) binding.loading.visibility = View.VISIBLE
            val prepared = preparedBytesFor(episode.id)
            val resolved = if (downloaded == null &&
                !(prepared > 0L && !PopcornProxy.hasNetwork())
            ) {
                runCatching { repo.episodeUrl(episode) }.getOrDefault("")
            } else ""
            val offlineCache = prepared > 0L && resolved.isBlank()
            val url = downloaded?.request?.uri?.toString()
                ?: resolved.ifBlank { if (prepared > 0L) "popcorn://vod:${episode.id}" else "" }
            // Pas de réseau : l'épisode suivant n'est proposé que s'il est téléchargé.
            val follow = if (downloaded == null && !offlineCache) nextEpisode(episode) else null
            binding.loading.visibility = View.GONE
            if (url.isBlank()) {
                Toast.makeText(this@VodDetailActivity, R.string.vod_no_play, Toast.LENGTH_SHORT)
                    .show()
                return@launch
            }
            val intent = Intent(this@VodDetailActivity, PlayerActivity::class.java)
                .putExtra(PlayerActivity.EXTRA_URL, url)
                .putExtra(
                    PlayerActivity.EXTRA_TITLE,
                    "$base · S${episode.season}E${episode.number} ${episode.title}".trim()
                )
                .putExtra(PlayerActivity.EXTRA_VOD_ID, episode.id)
                .putExtra(PlayerActivity.EXTRA_START_MS, repo.store.vodPosition(episode.id))
                .putExtra(PlayerActivity.EXTRA_EPISODE_CMD, episode.cmd)
                .putExtra(
                    PlayerActivity.EXTRA_POSTER,
                    current.poster.orEmpty().ifBlank { episode.image }
                )
                .putExtra(PlayerActivity.EXTRA_EPISODE_NUMBER, episode.number)
                .putExtra(PlayerActivity.EXTRA_SERIES_ID, current.id)
            if (prepared > 0L) intent.putExtra(PlayerActivity.EXTRA_OFFLINE_CACHE, true)
            // Le lien de l'épisode suivant est résolu par le lecteur au moment de
            // le jouer : le demander ici consommerait un appel de trop et
            // périmerait le lien de l'épisode en cours (401 du stockage).
            if (repo.store.vodAutoplayNext && follow != null &&
                (follow.cmd.isNotBlank() || follow.url.isNotBlank())
            ) {
                intent.putExtra(
                    PlayerActivity.EXTRA_NEXT_URL,
                    if (follow.cmd.isBlank()) follow.url else ""
                )
                intent.putExtra(PlayerActivity.EXTRA_NEXT_CMD, follow.cmd)
                intent.putExtra(PlayerActivity.EXTRA_NEXT_NUMBER, follow.number)
                intent.putExtra(PlayerActivity.EXTRA_NEXT_ID, follow.id)
                intent.putExtra(
                    PlayerActivity.EXTRA_NEXT_TITLE,
                    "$base · S${follow.season}E${follow.number} ${follow.title}".trim()
                )
            }
            startActivity(intent)
        }
    }

    private fun nextEpisode(episode: VodEpisode): VodEpisode? {
        val flat = seasons.flatMap { it.episodes }
        val index = flat.indexOfFirst { it.id == episode.id }
        if (index < 0 || index + 1 >= flat.size) return null
        return flat[index + 1]
    }

    private fun updateFavorite() {
        val current = item ?: return
        val favorite = repo.store.isVodFavorite(current.id)
        binding.btnFavorite.text = if (favorite) "★ Favori" else getString(R.string.favorite)
    }

    private fun toggleFavorite() {
        val current = item ?: return
        repo.store.toggleVodFavorite(current)
        updateFavorite()
    }

    private fun updateMyList() {
        val current = item ?: return
        val added = repo.store.myList.contains(current.id)
        binding.btnMyList.text =
            getString(if (added) R.string.remove_my_list else R.string.add_my_list)
    }

    private fun toggleMyList() {
        val current = item ?: return
        val list = repo.store.myList
        val added = if (list.contains(current.id)) {
            list.remove(current.id)
            false
        } else {
            list.add(current.id)
            true
        }
        repo.store.myList = list
        updateMyList()
        Toast.makeText(
            this,
            if (added) R.string.my_list_added else R.string.my_list_removed,
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun removeFromHistory() {
        val current = item ?: return
        repo.store.removeVodRecent(current.id)
        repo.store.vodPositions.keys
            .filter { key -> key == current.id || key.startsWith("${current.id}:") }
            .forEach { key -> repo.store.setVodPosition(key, 0L) }
        seasons.forEach { season ->
            season.episodes.forEach { episode -> repo.store.setVodPosition(episode.id, 0L) }
        }
        Toast.makeText(this, R.string.history_removed, Toast.LENGTH_SHORT).show()
    }
}
