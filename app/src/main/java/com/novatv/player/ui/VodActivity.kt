package com.novatv.player.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import android.widget.Toast
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import com.novatv.player.App
import com.novatv.player.R
import com.novatv.player.data.Repo
import com.novatv.player.data.Stalker
import com.novatv.player.data.Store
import com.novatv.player.databinding.ActivityVodBinding
import com.novatv.player.model.GroupItem
import com.novatv.player.model.VodCategory
import com.novatv.player.model.VodItem
import com.novatv.player.ui.adapter.DownloadAdapter
import com.novatv.player.ui.adapter.DownloadRow
import com.novatv.player.ui.adapter.GroupAdapter
import com.novatv.player.ui.adapter.PosterAdapter
import androidx.media3.exoplayer.offline.Download
import com.novatv.player.util.OfflineDownloads
import com.novatv.player.util.TimingLog
import com.novatv.player.util.normalizeName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

@androidx.media3.common.util.UnstableApi
class VodActivity : AppCompatActivity() {

    companion object {
        /** Fiches interrogées au plus pour les affiches d'une liste affichée. */
        private const val POSTER_LOOKUP_MAX = 24
        /** Recherches d'affiche menées en même temps. */
        private const val POSTER_LOOKUP_PARALLEL = 2

        const val EXTRA_KIND = "kind"

        /** Catégorie à ouvrir dès l'arrivée sur l'écran. */
        const val EXTRA_CATEGORY = "category"

        /** Genre demandé : mots-clés séparés par « | ». La liste montre les films qui en portent un. */
        const val EXTRA_GENRE = "genre"

        /** Nom du genre affiché dans le compteur (« Action », « Comédie »…). */
        const val EXTRA_GENRE_LABEL = "genre_label"

        /** Catégorie synthétique des titres téléchargés hors-ligne. */
        const val CATEGORY_DOWNLOADS = "dl"

        /** Catégorie synthétique des titres ajoutés à « Ma liste ». */
        const val CATEGORY_MYLIST = "ml"

        /** Catégorie synthétique des films ou séries mis en favori. */
        const val CATEGORY_FAVORITES = "fav"
        private const val FAVORITES = CATEGORY_FAVORITES
        /** Catégorie synthétique des titres téléchargés hors-ligne. */
        private const val DOWNLOADS = CATEGORY_DOWNLOADS
        /** Catégorie synthétique des titres ajoutés à « Ma liste ». */
        private const val MYLIST = CATEGORY_MYLIST
    }

    private lateinit var binding: ActivityVodBinding
    private val repo: Repo by lazy { (application as App).repo }

    private lateinit var categoryAdapter: GroupAdapter
    private lateinit var posterAdapter: PosterAdapter
    private lateinit var downloadAdapter: DownloadAdapter

    private var kind = VodItem.KIND_MOVIE
    private var categories: List<VodCategory> = emptyList()
    private val counts = HashMap<String, Int>()
    private var currentCategory = ""
    private var items: List<VodItem> = emptyList()
    private var query = ""
    private var sortMode = 0
    /** Catégorie demandée par l'appelant, ouverte dès les catégories chargées. */
    private var pendingCategory: String? = null
    /** Mots-clés du genre demandé : la grille liste tous les films qui en portent un. */
    private var genreFilter: List<String> = emptyList()
    /** Nom du genre demandé, pour le compteur de titres. */
    private var genreLabel = ""
    /**
     * Écran ouvert par l'entrée de menu « Téléchargements » : sa grille
     * mélange les films et les séries déjà téléchargés.
     */
    private var downloadsMixed = false
    /**
     * Écran ouvert par l'entrée de menu « Ma liste » : sa grille mélange les
     * films et les séries ajoutés à « Ma liste ».
     */
    private var myListMixed = false
    private var loadJob: Job? = null
    private val progressHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val progressTick = object : Runnable {
        override fun run() {
            if (currentCategory == DOWNLOADS) {
                renderDownloads()
                progressHandler.postDelayed(this, 1000L)
            }
        }
    }

    private val downloadListener = object : androidx.media3.exoplayer.offline.DownloadManager.Listener {
        override fun onDownloadChanged(
            manager: androidx.media3.exoplayer.offline.DownloadManager,
            download: Download,
            finalException: Exception?
        ) {
            runOnUiThread {
                if (finalException != null) {
                    TimingLog.log(
                        "téléchargement: erreur ${finalException::class.simpleName} · ${finalException.message}"
                    )
                }
                if (currentCategory == DOWNLOADS) {
                    lifecycleScope.launch {
                        items = downloadedItems()
                        counts[DOWNLOADS] = items.size
                        buildCategories()
                        renderDownloads()
                        // À la fin d'un téléchargement, proposer la lecture ou la suppression.
                        if (download.state == Download.STATE_COMPLETED &&
                            !OfflineDownloads.isPrompted(this@VodActivity, download.request.id)
                        ) {
                            OfflineDownloads.markPrompted(this@VodActivity, download.request.id)
                            val matched = items.firstOrNull { it.id == download.request.id }
                            androidx.appcompat.app.AlertDialog.Builder(this@VodActivity)
                                .setTitle("Téléchargement terminé")
                                .setMessage("${matched?.name ?: "Le titre"} est prêt à être lu hors-ligne.")
                                .setPositiveButton("Lire") { _, _ ->
                                    val intent = android.content.Intent(this@VodActivity, VodDetailActivity::class.java)
                                    if (matched != null) intent.putExtra(VodDetailActivity.EXTRA_ITEM, matched)
                                    intent.putExtra(VodDetailActivity.EXTRA_FROM_DOWNLOADS, true)
                                    startActivity(intent)
                                }
                                .setNegativeButton("Supprimer") { _, _ ->
                                    OfflineDownloads.remove(this@VodActivity, download.request.id)
                                }
                                .setNeutralButton("Fermer", null)
                                .show()
                        }
                    }
                } else {
                    posterAdapter.notifyDataSetChanged()
                }
            }
        }

        override fun onDownloadRemoved(
            manager: androidx.media3.exoplayer.offline.DownloadManager,
            download: Download
        ) {
            runOnUiThread {
                OfflineDownloads.clearPrompted(this@VodActivity, download.request.id)
                if (currentCategory == DOWNLOADS) {
                    lifecycleScope.launch {
                        items = downloadedItems()
                        counts[DOWNLOADS] = items.size
                        buildCategories()
                        renderDownloads()
                    }
                } else {
                    posterAdapter.notifyDataSetChanged()
                }
            }
        }
    }

    /** IPTV dont les catégories sont actuellement affichées. */
    private var loadedPlaylistId: String = ""
    private var searchJob: Job? = null
    private var searchResults: List<VodItem> = emptyList()
    private var searchScanned = 0
    private var searchTotal = 0

    /**
     * L'utilisateur a choisi une catégorie : le focus doit passer à la grille dès
     * que ses premiers titres arrivent (avant, la grille était encore vide et le
     * focus retombait sur ★ Favoris, en tête de liste).
     */
    private var focusGridWhenReady = false

    /**
     * Recherche d'affiche limitée : au plus [POSTER_LOOKUP_MAX] fiches par
     * liste affichée, et au plus [POSTER_LOOKUP_PARALLEL] en même temps. Sans
     * ces bornes, une grande grille envoyait une rafale de requêtes au portail.
     */
    private var posterLookups = 0
    private var posterLookupPending = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityVodBinding.inflate(layoutInflater)
        setContentView(binding.root)

        kind = intent.getStringExtra(EXTRA_KIND) ?: VodItem.KIND_MOVIE
        pendingCategory = intent.getStringExtra(EXTRA_CATEGORY)
        genreFilter = intent.getStringExtra(EXTRA_GENRE).orEmpty()
            .split("|")
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter { it.isNotBlank() }
        genreLabel = intent.getStringExtra(EXTRA_GENRE_LABEL).orEmpty()
            .ifBlank { "ce genre" }
        downloadsMixed = pendingCategory == DOWNLOADS
        myListMixed = pendingCategory == MYLIST
        updateTitle()

        categoryAdapter = GroupAdapter(onClick = { item ->
            val id = item.key.removePrefix("c:")
            if (id != currentCategory) {
                focusGridWhenReady = true
                rememberCategory(id)
                openCategory(id)
            }
        })
        binding.categoryList.layoutManager = LinearLayoutManager(this)
        binding.categoryList.adapter = categoryAdapter

        posterAdapter = PosterAdapter(
            onLongClick = { item ->
                // Dans les téléchargements, un appui long permet de supprimer
                // le film ou la série, même si le téléchargement est incomplet.
                if (currentCategory == DOWNLOADS) {
                    showDownloadActions(item)
                    true
                } else {
                    false
                }
            },
            // Corbeille visible sur chaque affiche (écran « Téléch. »).
            onDelete = { item -> confirmRemoveDownload(item) },
            // Affiche absente de la liste : cherchée sur la fiche du titre.
            // Le nombre de fiches interrogées est borné, et elles sont
            // demandées par petits groupes, pour ne pas surcharger le portail.
            resolvePoster = { item, done ->
                if (posterLookups >= POSTER_LOOKUP_MAX ||
                    posterLookupPending >= POSTER_LOOKUP_PARALLEL
                ) {
                    done("")
                } else {
                    posterLookups++
                    posterLookupPending++
                    lifecycleScope.launch {
                        try {
                            done(repo.posterFor(item))
                        } finally {
                            posterLookupPending--
                        }
                    }
                }
            },
            // Une capture 16:9 du portail est remplacée par l'affiche de la fiche.
            needsPoster = { item ->
                val poster = item.poster.orEmpty()
                poster.isBlank() ||
                    (repo.store.sourceMode == Store.MODE_STALKER && Stalker.isScreenshot(poster))
            },
            onClick = { item -> openDetail(item) }
        )
        binding.posterGrid.layoutManager = GridLayoutManager(this, 6)
        binding.posterGrid.adapter = posterAdapter

        downloadAdapter = DownloadAdapter(
            onOpen = { row -> openDownload(row) },
            onCancel = { row -> cancelDownload(row) },
            onRetry = { row -> retryDownload(row) },
            onDelete = { row -> confirmRemoveDownloadRow(row) }
        )
        binding.downloadList.layoutManager = LinearLayoutManager(this)
        binding.downloadList.adapter = downloadAdapter
        OfflineDownloads.downloadManager(this).addListener(downloadListener)

        binding.vodSearch.doAfterTextChanged { text ->
            val typed = text?.toString().orEmpty()
            if (typed == query) return@doAfterTextChanged
            query = typed
            if (query.isBlank()) {
                searchJob?.cancel()
                searchResults = emptyList()
                // Liste d'un genre : la vider de sa recherche la recharge.
                if (genreFilter.isNotEmpty()) startGenreFilter() else render()
            } else {
                startSearch()
            }
        }
        binding.vodSort.setOnClickListener { chooseSort() }

        loadedPlaylistId = repo.store.activePlaylistId
        loadCategories()
    }

    override fun onResume() {
        super.onResume()
        // Source IPTV changée pendant que l'écran était en arrière-plan :
        // on recharge les catégories (bouquets) de la nouvelle source.
        val activeId = repo.store.activePlaylistId
        if (activeId != loadedPlaylistId) {
            loadedPlaylistId = activeId
            categories = emptyList()
            items = emptyList()
            currentCategory = ""
            counts.clear()
            loadCategories()
            return
        }
        // Un favori retiré depuis la fiche disparaît de la liste au retour.
        if (currentCategory == FAVORITES) {
            lifecycleScope.launch {
                items = favoriteItems()
                counts[FAVORITES] = items.size
                buildCategories()
                render()
            }
            return
        }
        if (currentCategory == DOWNLOADS) {
            lifecycleScope.launch {
                items = downloadedItems()
                counts[DOWNLOADS] = items.size
                buildCategories()
                render()
            }
            return
        }
        if (currentCategory == MYLIST) {
            lifecycleScope.launch {
                items = myListItems()
                counts[MYLIST] = items.size
                buildCategories()
                render()
            }
            return
        }
    }

    override fun onDestroy() {
        progressHandler.removeCallbacks(progressTick)
        OfflineDownloads.downloadManager(this).removeListener(downloadListener)
        super.onDestroy()
    }

    private fun chooseSort() {
        val labels = arrayOf("Ordre du fournisseur", "Nom (A → Z)", "Année (récent d'abord)", "Note (meilleure d'abord)")
        AlertDialog.Builder(this)
            .setTitle("Trier les titres")
            .setSingleChoiceItems(labels, sortMode) { dialog, which ->
                sortMode = which
                render()
                dialog.dismiss()
            }
            .show()
    }

    /**
     * Liste les catégories du catalogue. Les titres ne sont téléchargés qu'à
     * l'ouverture d'une catégorie, ce qui évite d'attendre les 5 600 pages du
     * catalogue complet.
     */
    private fun loadCategories() {
        val playlistId = repo.store.activePlaylistId
        lifecycleScope.launch {
            binding.loadingPane.visibility = View.VISIBLE
            binding.loadingText.text = getString(R.string.loading)
            categories = repo.vodCategories(kind) { status ->
                runOnUiThread { binding.loadingText.text = status }
            }
            TimingLog.log(
                "VodActivity: loadCategories kind=$kind categories=${categories.size} sourceMode=${repo.store.sourceMode}"
            )
            // Catégories d'une autre IPTV arrivées après un changement de source :
            // on ne les affiche pas et on recharge celles de la source active.
            if (repo.store.activePlaylistId != playlistId) {
                binding.loadingPane.visibility = View.GONE
                categories = emptyList()
                loadCategories()
                return@launch
            }
            // Repli : si le portail ne renvoie aucune catégorie, on dérive les
            // catégories du catalogue déjà en cache pour ne pas laisser l'écran vide.
            if (categories.isEmpty()) {
                val cached = withContext(Dispatchers.IO) { repo.store.loadVod(kind) }
                val derived = cached.map { it.category.orEmpty() }.filter { it.isNotBlank() }.distinct().sorted()
                if (derived.isNotEmpty()) {
                    categories = derived.map { VodCategory(it, it) }
                    TimingLog.log("VodActivity: categories derived from cache = ${categories.size}")
                }
            }
            binding.loadingPane.visibility = View.GONE
            // Entrée de menu « Téléchargements » : on saute directement sur la
            // catégorie hors-ligne, même sans catégorie de catalogue.
            // Liste filtrée sur un genre : tous les films qui portent un des
            // mots-clés, dans l'ordre du portail.
            if (genreFilter.isNotEmpty()) {
                buildCategories()
                startGenreFilter()
                loadCounts()
                return@launch
            }
            val requested = pendingCategory
            if (requested != null) {
                pendingCategory = null
                buildCategories()
                openCategory(requested)
                loadCounts()
                return@launch
            }
            if (categories.isEmpty()) {
                binding.vodCount.text = ""
                binding.emptyPane.visibility = View.VISIBLE
                binding.emptyTitle.text = getString(R.string.vod_empty_title)
                val cachedSize = withContext(Dispatchers.IO) { repo.store.loadVod(kind).size }
                binding.emptyText.text =
                    getString(R.string.vod_empty_text) +
                        " (source=${repo.store.sourceMode}, catalogue en cache : $cachedSize)"
                return@launch
            }
            buildCategories()
            when {
                categories.size == 1 -> openCategory(categories.first().id)
                else -> openCategory(categories.first().id)
            }
            loadCounts()
        }
    }

    /** Interroge `total_items` de chaque catégorie pour afficher les compteurs. */
    private fun loadCounts() {
        val ids = categories.map { it.id }
        if (ids.size <= 1) return
        lifecycleScope.launch {
            val result = repo.vodCategoryCounts(kind, ids)
            if (result.isEmpty()) return@launch
            counts.putAll(result)
            buildCategories()
            render()
        }
    }

    private suspend fun buildCategories() {
        val favorites = favoriteItems()
        val groups = ArrayList<GroupItem>()
        groups.add(
            GroupItem(
                key = "c:$FAVORITES",
                title = if (favorites.isEmpty()) "★ Favoris" else "★ Favoris (${favorites.size})",
                kind = GroupItem.Kind.FAVORITES
            )
        )
        if (myListMixed) {
            val myList = myListItems()
            groups.add(
                GroupItem(
                    key = "c:$MYLIST",
                    title = if (myList.isEmpty()) "📋 Ma liste" else "📋 Ma liste (${myList.size})",
                    kind = GroupItem.Kind.GROUP
                )
            )
        }
        // Catégorie réservée au menu principal : elle ne doit pas apparaître
        // dans les catégories Films et Séries.
        if (downloadsMixed) {
            val downloaded = downloadedItems()
            groups.add(
                GroupItem(
                    key = "c:$DOWNLOADS",
                    title = if (downloaded.isEmpty()) {
                        "⬇ Téléchargements"
                    } else {
                        "⬇ Téléchargements (${downloaded.size})"
                    },
                    kind = GroupItem.Kind.GROUP
                )
            )
        }
        categories.mapTo(groups) { category ->
            val count = counts[category.id] ?: 0
            GroupItem(
                key = "c:${category.id}",
                title = if (count > 0) "${category.name} ($count)" else category.name,
                kind = GroupItem.Kind.GROUP
            )
        }
        val keepGridFocus = binding.posterGrid.hasFocus() || binding.downloadList.hasFocus()
        categoryAdapter.submit(groups, if (currentCategory.isBlank()) "" else "c:$currentCategory")
        updateCountsLabel()
        // `submit` reconstruit la liste et rend ses vues : sans ce rétablissement,
        // la sélection retombait sur le premier élément, ★ Favoris.
        if (keepGridFocus) {
            val target = if (currentCategory == DOWNLOADS) binding.downloadList else binding.posterGrid
            target.post { target.requestFocus() }
        }
    }

    /** Donne le focus à la grille dès qu'elle contient des titres. */
    private fun focusGridIfReady() {
        if (currentCategory == DOWNLOADS) {
            if (downloadAdapter.itemCount == 0) return
            if (!focusGridWhenReady && !binding.downloadList.hasFocus()) return
            focusGridWhenReady = false
            binding.downloadList.post { binding.downloadList.requestFocus() }
            return
        }
        if (items.isEmpty()) return
        if (!focusGridWhenReady && !binding.posterGrid.hasFocus()) return
        focusGridWhenReady = false
        binding.posterGrid.post { binding.posterGrid.requestFocus() }
    }

    /** Films ou séries favoris, selon l'onglet ouvert. */
    private suspend fun favoriteItems(): List<VodItem> = withContext(Dispatchers.IO) {
        repo.store.favoriteVod.filter { it.kind == kind }
    }

    /** Titres téléchargés hors-ligne, selon l'onglet ouvert. */
    private suspend fun downloadedItems(): List<VodItem> = withContext(Dispatchers.IO) {
        // L'entrée « Téléchargements » réunit films et séries ; les onglets
        // Films et Séries ne montrent que les téléchargements de leur type.
        val kinds = if (downloadsMixed) {
            listOf(VodItem.KIND_MOVIE, VodItem.KIND_SERIES)
        } else {
            listOf(kind)
        }
        // Une seule lecture du gestionnaire de téléchargements : évite les
        // requêtes SQLite répétées sur le fil principal (lenteur sur box TV).
        val allDownloads = OfflineDownloads.allDownloads(this@VodActivity)
        val downloadIds = allDownloads.mapTo(HashSet()) { it.request.id }
        val seriesIds = allDownloads.mapNotNullTo(HashSet()) {
            OfflineDownloads.seriesOf(this@VodActivity, it.request.id).takeIf { s -> s.isNotBlank() }
        }
        val result = ArrayList<VodItem>()
        val seen = HashSet<String>()
        kinds.forEach { currentKind ->
            val cached = repo.store.loadCachedVod(currentKind, repo.store.activePlaylistId)
            val ids = if (currentKind == VodItem.KIND_SERIES) {
                // Téléchargements hérités (sans association épisode→série) : on montre
                // aussi tout titre dont l'id correspond directement à un téléchargement.
                downloadIds + seriesIds
            } else {
                downloadIds
            }
            cached.filter { it.id in ids }.forEach { item ->
                if (seen.add(item.id)) result.add(item)
            }
            // Titres persistés au démarrage du téléchargement : toujours affichés,
            // même s'ils ne sont pas dans le catalogue mis en cache.
            OfflineDownloads.downloadedVodItems(this@VodActivity, currentKind)
                .filter { persisted ->
                    persisted.id in downloadIds ||
                        (persisted.kind == VodItem.KIND_SERIES && persisted.id in seriesIds) ||
                        allDownloads.any { d ->
                            OfflineDownloads.seriesOf(this@VodActivity, d.request.id) == persisted.id
                        }
                }
                .forEach { item ->
                    if (seen.add(item.id)) result.add(item)
                }
        }
        result
    }

    /** Titres ajoutés à « Ma liste », selon l'onglet ouvert. */
    private suspend fun myListItems(): List<VodItem> = withContext(Dispatchers.IO) {
        val ids = repo.store.myList
        val kinds = if (myListMixed) {
            listOf(VodItem.KIND_MOVIE, VodItem.KIND_SERIES)
        } else {
            listOf(kind)
        }
        val result = ArrayList<VodItem>()
        val seen = HashSet<String>()
        kinds.forEach { currentKind ->
            val cached = repo.store.loadCachedVod(currentKind, repo.store.activePlaylistId)
            cached.filter { it.id in ids }.forEach { item ->
                if (seen.add(item.id)) result.add(item)
            }
        }
        result
    }

    /**
     * Titre de l'écran : « Téléchargements » tant que la catégorie hors-ligne de
     * l'entrée de menu est ouverte, sinon le titre normal (Films ou Séries).
     */
    private fun updateTitle() {
        val downloads = downloadsMixed && currentCategory == DOWNLOADS
        binding.downloadHeaderIcon.visibility = if (downloads) View.VISIBLE else View.GONE
        binding.vodTitle.textSize = if (downloads) 26f else 20f
        binding.vodCount.textSize = if (downloads) 14f else 12f
        binding.vodTitle.text = when {
            downloads -> "Téléchargements"
            myListMixed && currentCategory == MYLIST -> "Ma liste"
            kind == VodItem.KIND_SERIES -> getString(R.string.series_title)
            else -> getString(R.string.movies_title)
        }
    }

    /** Ouvre la fiche d'un film ou d'une série depuis la grille. */
    private fun openDetail(item: VodItem) {
        val intent = Intent(this, VodDetailActivity::class.java)
        intent.putExtra(VodDetailActivity.EXTRA_ITEM, item)
        if (currentCategory == DOWNLOADS) {
            intent.putExtra(VodDetailActivity.EXTRA_FROM_DOWNLOADS, true)
        }
        startActivity(intent)
    }

    /**
     * Gestion d'un téléchargement depuis la catégorie « Téléchargements » :
     * lire, mettre en pause ou reprendre, ou supprimer le titre et ses fichiers.
     */
    private fun showDownloadActions(item: VodItem) {
        lifecycleScope.launch {
            val downloads = withContext(Dispatchers.IO) {
                val all = OfflineDownloads.allDownloads(this@VodActivity)
                if (item.kind == VodItem.KIND_SERIES) {
                    val episodes = OfflineDownloads
                        .episodesOfSeries(this@VodActivity, item.id)
                        .toHashSet()
                    all.filter {
                        it.request.id == item.id ||
                            it.request.id in episodes ||
                            OfflineDownloads.seriesOf(this@VodActivity, it.request.id) == item.id
                    }
                } else {
                    all.filter {
                        it.request.id == item.id ||
                            OfflineDownloads.seriesOf(this@VodActivity, it.request.id) == item.id
                    }
                }
            }
            val running = downloads.filter {
                it.state == Download.STATE_DOWNLOADING || it.state == Download.STATE_QUEUED
            }
            val stopped = downloads.filter {
                it.state == Download.STATE_STOPPED || it.state == Download.STATE_FAILED
            }
            val labels = ArrayList<String>(4)
            val actions = ArrayList<() -> Unit>(4)
            labels += "▶ Lire"
            actions += { openDetail(item) }
            labels += "🔎 Vérifier le téléchargement"
            actions += { verifyDownloads(downloads.map { it.request.id }) }
            if (running.isNotEmpty() && downloads.size > 1) {
                labels += "⏸ Tout mettre en pause"
                actions += {
                    val ids = OfflineDownloads.allDownloads(this@VodActivity)
                        .filter {
                            it.state == Download.STATE_DOWNLOADING ||
                                it.state == Download.STATE_QUEUED
                        }
                        .map { it.request.id }
                    ids.forEach { OfflineDownloads.stop(this@VodActivity, it) }
                    Toast.makeText(
                        this@VodActivity,
                        "${ids.size} téléchargement(s) en pause",
                        Toast.LENGTH_SHORT
                    ).show()
                    refreshDownloadGrid()
                }
            }
            if (stopped.isNotEmpty() && downloads.size > 1) {
                labels += "▶ Tout reprendre"
                actions += {
                    val ids = OfflineDownloads.allDownloads(this@VodActivity)
                        .filter {
                            it.state == Download.STATE_STOPPED ||
                                it.state == Download.STATE_FAILED
                        }
                        .map { it.request.id }
                    ids.forEach { OfflineDownloads.resume(this@VodActivity, it) }
                    Toast.makeText(
                        this@VodActivity,
                        "${ids.size} téléchargement(s) repris",
                        Toast.LENGTH_SHORT
                    ).show()
                    refreshDownloadGrid()
                }
            }
            if (running.isNotEmpty()) {
                labels += "⏸ Mettre en pause"
                actions += {
                    running.forEach { OfflineDownloads.stop(this@VodActivity, it.request.id) }
                    android.widget.Toast.makeText(
                        this@VodActivity,
                        "Téléchargement mis en pause",
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                    refreshDownloadGrid()
                }
            }
            if (stopped.isNotEmpty()) {
                labels += "▶ Reprendre"
                actions += {
                    stopped.forEach { OfflineDownloads.resume(this@VodActivity, it.request.id) }
                    android.widget.Toast.makeText(
                        this@VodActivity,
                        "Téléchargement repris",
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                    refreshDownloadGrid()
                }
            }
            labels += "🗑 Supprimer"
            actions += { confirmRemoveDownload(item) }
            AlertDialog.Builder(this@VodActivity)
                .setTitle(item.name.orEmpty().ifBlank { "Téléchargement" })
                .setItems(labels.toTypedArray()) { _, which ->
                    actions.getOrNull(which)?.invoke()
                }
                .setNegativeButton("Annuler", null)
                .show()
        }
    }

    /**
     * Vérifie que les fichiers sont bien présents : un téléchargement dont les
     * données ont disparu est retiré pour être proposé de nouveau.
     */
    private fun verifyDownloads(ids: List<String>) {
        val missing = ids.count { !OfflineDownloads.verify(this, it) }
        if (missing == 0) {
            Toast.makeText(this, "Fichiers vérifiés : tout est lisible", Toast.LENGTH_SHORT)
                .show()
        } else {
            Toast.makeText(
                this,
                "$missing fichier(s) incomplet(s) : relancez le téléchargement",
                Toast.LENGTH_LONG
            ).show()
            refreshDownloadGrid()
        }
    }

    /** Recharge la grille des téléchargements après une pause ou une reprise. */
    private fun refreshDownloadGrid() {
        lifecycleScope.launch {
            items = downloadedItems()
            counts[DOWNLOADS] = items.size
            buildCategories()
            render()
        }
    }

    /**
     * Demande confirmation puis supprime tous les téléchargements d'un titre
     * (film ou série), quel que soit l'état du téléchargement.
     */
    private fun confirmRemoveDownload(item: VodItem) {
        val isSeries = item.kind == VodItem.KIND_SERIES
        val message = if (isSeries) {
            "Supprimer les téléchargements de cette série ? Les fichiers hors-ligne seront effacés."
        } else {
            "Supprimer ce téléchargement ? Les fichiers hors-ligne seront effacés."
        }
        AlertDialog.Builder(this)
            .setTitle(item.name.orEmpty().ifBlank { "Téléchargement" })
            .setMessage(message)
            .setPositiveButton("Supprimer") { _, _ ->
                OfflineDownloads.removeItem(this, item)
                // Suppression optimiste : on retire le titre de la grille tout de
                // suite, même si le service de téléchargement n'a pas encore
                // confirmé la suppression sur le disque.
                items = items.filterNot { it.id == item.id }
                counts[DOWNLOADS] = items.size
                lifecycleScope.launch { buildCategories() }
                render()
                android.widget.Toast.makeText(this, "Téléchargement supprimé", android.widget.Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    /**
     * La catégorie choisie ici devient celle du rail de l'accueil : en revenant
     * sur l'accueil, le rail Films ou Séries affiche la même catégorie.
     */
    private fun rememberCategory(id: String) {
        if (id == FAVORITES || id == DOWNLOADS || id.isBlank()) return
        if (kind == VodItem.KIND_SERIES) repo.store.homeSeriesCategory = id
        else repo.store.homeMovieCategory = id
    }

    private fun openCategory(id: String) {
        searchJob?.cancel()
        // Une catégorie choisie quitte la liste filtrée sur un genre.
        genreFilter = emptyList()
        if (query.isNotBlank()) {
            query = ""
            binding.vodSearch.setText("")
        }
        currentCategory = id
        updateTitle()
        items = emptyList()
        categoryAdapter.setSelected("c:$id")
        loadJob?.cancel()
        if (id == FAVORITES) {
            lifecycleScope.launch {
                val favorites = favoriteItems()
                items = favorites
                counts[id] = favorites.size
                binding.loadingPane.visibility = View.GONE
                buildCategories()
                render()
                focusGridIfReady()
            }
            return
        }
        if (id == MYLIST) {
            lifecycleScope.launch {
                val myList = myListItems()
                items = myList
                counts[id] = myList.size
                binding.loadingPane.visibility = View.GONE
                buildCategories()
                render()
                focusGridIfReady()
            }
            return
        }
        if (id == DOWNLOADS) {
            lifecycleScope.launch {
                val downloaded = downloadedItems()
                items = downloaded
                counts[id] = downloaded.size
                binding.loadingPane.visibility = View.GONE
                buildCategories()
                render()
                focusGridIfReady()
                progressHandler.removeCallbacks(progressTick)
                progressHandler.post(progressTick)
            }
            return
        }
        progressHandler.removeCallbacks(progressTick)
        val playlistId = repo.store.activePlaylistId
        loadJob = lifecycleScope.launch {
            binding.loadingPane.visibility = View.VISIBLE
            binding.loadingText.text = getString(R.string.loading)
            val name = categories.firstOrNull { it.id == id }?.name.orEmpty()
            // Première page rendue dès qu'elle arrive ; les pages suivantes ne
            // relancent pas le rendu pour ne pas ralentir le portail.
            val list = repo.loadVodCategory(
                kind,
                id,
                name,
                                    onPartial = { partial ->
                        runOnUiThread {
                            if (currentCategory != id || items.isNotEmpty() || partial.isEmpty() ||
                                repo.store.activePlaylistId != playlistId
                            ) return@runOnUiThread
                        items = partial
                        counts[id] = partial.size
                        binding.loadingPane.visibility = View.GONE
                        render()
                        focusGridIfReady()
                    }
                }
            ) { status ->
                runOnUiThread { binding.loadingText.text = status }
            }
            if (currentCategory != id || repo.store.activePlaylistId != playlistId) return@launch
            binding.loadingPane.visibility = View.GONE
            // Un portail qui abandonne en fin de pagination ne doit pas vider la
            // grille déjà remplie par la première page.
            if (list.isNotEmpty() || items.isEmpty()) {
                items = list
                counts[id] = list.size
            }
            buildCategories()
            render()
            if (list.isEmpty() && items.isEmpty()) {
                showEmpty("Catégorie indisponible", "Le portail n'a renvoyé aucun titre. Rouvrez la catégorie pour réessayer.")
            }
            focusGridIfReady()
        }
    }

    private fun updateCountsLabel() {
        if (currentCategory == DOWNLOADS) {
            val available = OfflineDownloads.downloadsByState(this, Download.STATE_COMPLETED).size
            binding.vodCount.text = if (query.isNotBlank()) {
                "${downloadAdapter.itemCount} résultat(s) dans les téléchargements"
            } else {
                "$available élément(s) disponible(s) hors-ligne"
            }
            return
        }
        if (genreFilter.isNotEmpty() && query.isBlank()) {
            binding.vodCount.text = when {
                searchScanned == 0 -> "Recherche des films « $genreLabel »…"
                searchScanned < searchTotal ->
                    "Recherche… $searchScanned/$searchTotal catégories · " +
                        "${searchResults.size} films"
                else -> "${searchResults.size} film(s) · $genreLabel"
            }
            return
        }
        if (categories.isEmpty()) {
            binding.vodCount.text = ""
            return
        }
        if (query.isNotBlank()) {
            binding.vodCount.text = when {
                currentCategory == DOWNLOADS ->
                    "${searchResults.size} résultat(s) dans les téléchargements"
                searchScanned == 0 -> "Recherche dans le catalogue…"
                searchScanned < searchTotal ->
                    "Recherche… $searchScanned/$searchTotal catégories · " +
                        "${searchResults.size} résultats"
                else -> "${searchResults.size} résultat(s) · $searchTotal catégories"
            }
            return
        }
        if (currentCategory == MYLIST) {
            binding.vodCount.text = if (items.isEmpty()) {
                "Aucun titre dans ma liste"
            } else {
                "${items.size} titre(s) dans ma liste"
            }
            return
        }
        val known = categories.count { counts.containsKey(it.id) }
        val total = categories.sumOf { counts[it.id] ?: 0 }
        binding.vodCount.text = when {
            categories.size == 1 -> "${items.size} titres"
            known == categories.size -> "$total titres · ${categories.size} catégories"
            else -> "${categories.size} catégories"
        }
    }

    /**
     * Recherche sur tout le catalogue : chaque catégorie est lue à son tour
     * (puis gardée en cache disque) et les résultats s'affichent au fur et à mesure.
     */
    private fun startSearch() {
        searchJob?.cancel()
        searchResults = emptyList()
        val needle = normalizeName(query)
        if (needle.isEmpty()) {
            render()
            return
        }
        // Écran « Téléchargements » : la recherche porte sur les titres
        // hors-ligne, films et séries confondus, et non sur le catalogue.
        if (currentCategory == DOWNLOADS) {
            searchJob = null
            lifecycleScope.launch {
                val local = downloadedItems()
                searchScanned = local.size
                searchTotal = local.size
                searchResults = local.filter { normalizeName(it.name.orEmpty()).contains(needle) }
                render()
            }
            return
        }
        if (currentCategory == MYLIST) {
            searchJob = null
            lifecycleScope.launch {
                val local = myListItems()
                searchScanned = local.size
                searchTotal = local.size
                searchResults = local.filter { normalizeName(it.name.orEmpty()).contains(needle) }
                render()
            }
            return
        }
        val catalog = categories
        searchScanned = 0
        searchTotal = catalog.size
        render()
        searchJob = lifecycleScope.launch {
            val found = LinkedHashMap<String, VodItem>()
            for (category in catalog) {
                val list = if (category.id == currentCategory && items.isNotEmpty()) {
                    items
                } else {
                    repo.loadVodCategory(kind, category.id, category.name)
                }
                if (!isActive) return@launch
                list.forEach { item ->
                    if (normalizeName(item.name.orEmpty()).contains(needle)) found[item.id] = item
                }
                searchScanned++
                searchResults = found.values.toList()
                render()
            }
        }
    }

    /** Vrai si le titre ou sa catégorie porte un mot-clé du genre demandé. */
    private fun matchesGenre(item: VodItem): Boolean {
        val text = (item.name.orEmpty() + " " + item.category.orEmpty()).lowercase(Locale.ROOT)
        return genreFilter.any { text.contains(it) }
    }

    /**
     * Liste filtrée sur un genre : tous les films du catalogue qui portent un
     * des mots-clés, dans l'ordre du portail. Le cache disque donne tout de
     * suite les premiers titres ; les catégories complètent ensuite.
     */
    private fun startGenreFilter() {
        searchJob?.cancel()
        searchResults = emptyList()
        val catalog = categories
        searchScanned = 0
        searchTotal = catalog.size
        render()
        searchJob = lifecycleScope.launch {
            val found = LinkedHashMap<String, VodItem>()
            val cached = withContext(Dispatchers.IO) { repo.cachedVod(kind) }
            if (!isActive) return@launch
            cached.filter { matchesGenre(it) }.forEach { found[it.id] = it }
            if (found.isNotEmpty()) {
                searchResults = found.values.toList()
                render()
            }
            for (category in catalog) {
                val list = repo.loadVodCategory(kind, category.id, category.name)
                if (!isActive) return@launch
                list.filter { matchesGenre(it) }.forEach { found[it.id] = it }
                searchScanned++
                searchResults = found.values.toList()
                render()
            }
        }
    }

    private fun render() {
        // Nouvelle liste : nouveau quota de recherche d'affiches.
        posterLookups = 0
        if (currentCategory == DOWNLOADS) {
            renderDownloads()
            return
        }
        binding.downloadList.visibility = View.GONE
        binding.posterGrid.visibility = View.VISIBLE
        // Corbeille sur les affiches uniquement dans l'écran « Téléch. ».
        posterAdapter.showDelete = false
        val genreOnly = genreFilter.isNotEmpty() && query.isBlank()
        val searching = query.isNotBlank() || genreOnly
        val list = sort(if (searching) searchResults else items)
        posterAdapter.submit(list)
        updateCountsLabel()
        val searchDone = searchTotal > 0 && searchScanned >= searchTotal
        when {
            // Un écran hors-ligne (Téléchargements, Ma liste, Favoris) doit
            // s'afficher même si le portail n'a renvoyé aucune catégorie.
            categories.isEmpty() && currentCategory != FAVORITES &&
                currentCategory != DOWNLOADS && currentCategory != MYLIST -> return
            searching -> if (list.isEmpty()) showEmpty(
                if (searchDone) "Aucun résultat" else "Recherche…",
                when {
                    genreOnly && searchDone ->
                        "Aucun film ne porte le genre « $genreLabel »."
                    genreOnly ->
                        "Recherche des films du genre « $genreLabel » dans le catalogue."
                    currentCategory == DOWNLOADS && searchDone ->
                        "Aucun téléchargement ne correspond à « $query »."
                    currentCategory == DOWNLOADS -> "Recherche dans les téléchargements."
                    searchDone ->
                        "Aucun titre ne correspond à « $query » dans les $searchTotal catégories."
                    else -> "Recherche sur les $searchTotal catégories du catalogue."
                }
            ) else binding.emptyPane.visibility = View.GONE
            currentCategory.isBlank() -> showEmpty(
                "Choisissez une catégorie",
                "Le catalogue est chargé catégorie par catégorie, à la demande, pour rester rapide."
            )
            currentCategory == FAVORITES && list.isEmpty() -> showEmpty(
                "Aucun favori",
                "Ajoutez un film ou une série à vos favoris depuis sa fiche : il apparaîtra ici."
            )
            list.isEmpty() -> showEmpty("Aucun titre", "Cette catégorie ne contient aucun titre.")
            else -> binding.emptyPane.visibility = View.GONE
        }
    }

    private fun sort(list: List<VodItem>): List<VodItem> = when (sortMode) {
        1 -> list.sortedBy { it.name.orEmpty().lowercase(Locale.ROOT) }
        2 -> list.sortedByDescending { it.year.orEmpty().toIntOrNull() ?: 0 }
        3 -> list.sortedByDescending { it.rating.orEmpty().toDoubleOrNull() ?: 0.0 }
        else -> list
    }

    private fun showEmpty(title: String, text: String) {
        binding.emptyPane.visibility = View.VISIBLE
        binding.emptyTitle.text = title
        binding.emptyText.text = text
    }

    // ------------------------------------------------------------ téléchargements

    /**
     * Écran « Téléchargements » : liste verticale des transferts (en cours,
     * en pause, échoués, terminés) avec progression et actions, comme sur la
     * maquette, au lieu de la grille d'affiches du catalogue.
     */
    private fun renderDownloads() {
        binding.downloadHeaderIcon.visibility = View.VISIBLE
        binding.posterGrid.visibility = View.GONE
        binding.downloadList.visibility = View.VISIBLE
        val needle = normalizeName(query)
        val rows = downloadRows().filter { row ->
            needle.isEmpty() || normalizeName(row.title).contains(needle)
        }
        downloadAdapter.submit(rows)
        updateCountsLabel()
        val hasDownloads = OfflineDownloads.allDownloads(this).isNotEmpty()
        if (rows.isEmpty()) {
            showEmpty(
                if (hasDownloads) "Aucun résultat" else "Aucun téléchargement",
                if (hasDownloads) {
                    "Aucun téléchargement ne correspond à « $query »."
                } else {
                    "Les films et séries téléchargés apparaîtront ici, avec leur progression."
                }
            )
        } else {
            binding.emptyPane.visibility = View.GONE
        }
    }

    /** Convertit les transferts du gestionnaire en lignes affichables. */
    private fun downloadRows(): List<DownloadRow> {
        val downloads = OfflineDownloads.allDownloads(this)
        val persisted = OfflineDownloads.downloadedVodItemsAll(this).associateBy { it.id }
        val knownItems = items.associateBy { it.id }
        val rows = downloads.map { download ->
            val id = download.request.id
            val seriesId = OfflineDownloads.seriesOf(this, id)
            val item = knownItems[id] ?: knownItems[seriesId]
                ?: persisted[id] ?: persisted[seriesId]
            val baseName = item?.name.orEmpty().ifBlank { id }
            val label = if (seriesId.isNotBlank()) OfflineDownloads.episodeLabel(this, id) else ""
            val title = if (label.isBlank()) baseName else "$baseName · $label"

            val total = download.contentLength.coerceAtLeast(0L)
            val received = download.getBytesDownloaded().coerceAtLeast(0L)
            val percent = when {
                download.getPercentDownloaded() > 0f -> download.getPercentDownloaded().toInt()
                total > 0L -> ((received * 100) / total).toInt()
                else -> 0
            }.coerceIn(0, 100)
            val bytes = if (total > 0L) {
                "${OfflineDownloads.formatBytes(received)} / ${OfflineDownloads.formatBytes(total)}"
            } else {
                OfflineDownloads.formatBytes(received)
            }
            val state = download.state
            val status = when (state) {
                Download.STATE_DOWNLOADING -> "Téléchargement en cours… $percent % · $bytes"
                Download.STATE_QUEUED -> "En attente… $bytes"
                Download.STATE_STOPPED -> "En pause · $bytes"
                Download.STATE_FAILED -> "Échec du téléchargement · $bytes"
                Download.STATE_COMPLETED -> "Disponible hors-ligne · $bytes"
                else -> "Suppression…"
            }
            DownloadRow(
                id = id,
                title = title,
                status = status,
                progress = percent,
                showProgress = state == Download.STATE_DOWNLOADING ||
                    state == Download.STATE_QUEUED || state == Download.STATE_STOPPED,
                error = state == Download.STATE_FAILED,
                completed = state == Download.STATE_COMPLETED,
                showCancel = state == Download.STATE_DOWNLOADING ||
                    state == Download.STATE_QUEUED,
                showRetry = state == Download.STATE_STOPPED || state == Download.STATE_FAILED
            )
        }
        // Transferts actifs d'abord, puis en pause, échoués et terminés.
        return rows.sortedBy { row ->
            when {
                row.showCancel -> 0
                row.error -> 2
                row.completed -> 3
                else -> 1
            }
        }
    }

    /** Ouvre la fiche du film ou de la série correspondant au téléchargement. */
    private fun openDownload(row: DownloadRow) {
        val seriesId = OfflineDownloads.seriesOf(this, row.id)
        val target = items.firstOrNull { it.id == seriesId }
            ?: items.firstOrNull { it.id == row.id }
            ?: OfflineDownloads.downloadedVodItemsAll(this)
                .firstOrNull { it.id == seriesId || it.id == row.id }
        if (target != null) {
            openDetail(target)
        } else {
            Toast.makeText(this, "Fiche indisponible hors-ligne", Toast.LENGTH_SHORT).show()
        }
    }

    /** Arrête (met en pause) un téléchargement depuis la liste. */
    private fun cancelDownload(row: DownloadRow) {
        OfflineDownloads.stop(this, row.id)
        Toast.makeText(this, "Téléchargement mis en pause", Toast.LENGTH_SHORT).show()
        binding.downloadList.postDelayed({
            if (currentCategory == DOWNLOADS) renderDownloads()
        }, 300L)
    }

    /** Reprend un téléchargement arrêté ou échoué. */
    private fun retryDownload(row: DownloadRow) {
        OfflineDownloads.resume(this, row.id)
        Toast.makeText(this, "Téléchargement repris", Toast.LENGTH_SHORT).show()
        binding.downloadList.postDelayed({
            if (currentCategory == DOWNLOADS) renderDownloads()
        }, 300L)
    }

    /** Supprime un seul téléchargement (film ou épisode) depuis la liste. */
    private fun confirmRemoveDownloadRow(row: DownloadRow) {
        AlertDialog.Builder(this)
            .setTitle(row.title)
            .setMessage("Supprimer ce téléchargement ? Les fichiers hors-ligne seront effacés.")
            .setPositiveButton("Supprimer") { _, _ ->
                OfflineDownloads.remove(this, row.id)
                Toast.makeText(this, "Téléchargement supprimé", Toast.LENGTH_SHORT).show()
                binding.downloadList.postDelayed({
                    if (currentCategory == DOWNLOADS) renderDownloads()
                }, 200L)
            }
            .setNegativeButton("Annuler", null)
            .show()
    }
}
