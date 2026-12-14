package com.novatv.player.ui

import android.app.Dialog
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.graphics.drawable.GradientDrawable
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.media3.exoplayer.offline.Download
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.novatv.player.App
import com.novatv.player.R
import com.novatv.player.data.Charts
import com.novatv.player.data.FrenchFilter
import com.novatv.player.data.GenreProbe
import com.novatv.player.data.PlaylistConfig
import com.novatv.player.data.Repo
import com.novatv.player.data.Synopsis
import com.novatv.player.data.DailyFrenchMovie
import com.novatv.player.data.Store
import com.novatv.player.databinding.ActivityMainBinding
import com.novatv.player.databinding.DialogSourcePickerBinding
import com.novatv.player.model.Channel
import com.novatv.player.model.GroupItem
import com.novatv.player.model.Program
import com.novatv.player.model.VodCategory
import com.novatv.player.model.VodDetails
import com.novatv.player.model.VodItem
import com.novatv.player.ui.adapter.ChannelAdapter
import com.novatv.player.ui.adapter.ChannelRow
import com.novatv.player.ui.adapter.DownloadAdapter
import com.novatv.player.ui.adapter.DownloadRow
import com.novatv.player.ui.adapter.GroupAdapter
import com.novatv.player.ui.adapter.SourceCard
import com.novatv.player.ui.adapter.SourceCardAdapter
import com.novatv.player.util.OfflineDownloads
import com.novatv.player.util.Parental
import com.novatv.player.util.Screen
import com.novatv.player.util.TimingLog
import com.novatv.player.util.dp
import com.novatv.player.util.formatClock
import com.novatv.player.util.formatDuration
import com.novatv.player.util.formatTime
import com.novatv.player.util.normalizeName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private companion object {
        /** Les rails « par catégorie » changent de catégorie et de tirage toutes les 15 minutes. */
        const val RAIL_SLOT_MS = 15 * 60 * 1000L
        /** Assez de titres pour trouver les nouveautés de l'année sur un portail. */
        const val HOME_VOD_LIMIT = 60
        /** Nouvel essai après un portail muet, sans marteler le serveur chaque minute. */
        const val RAIL_RETRY_MS = 60 * 1000L
        /** Une rangée d'accueil montre au moins trois vignettes, sinon elle disparaît. */
        const val MIN_RAIL_CARDS = 2
        /** Nombre de titres affichés dans les rails « Top film/série du moment ». */
        const val TOP_LIMIT = 20

        /** En dessous de ce nombre, une rangée de genre est complétée par le portail. */
        const val GENRE_FILL = 20
        /** Catégories du portail lues au plus hors genre, pour les rails de genre. */
        const val PORTAL_CATEGORY_LIMIT = 30
        /** Essais du repli portail par quart d'heure, tant qu'une rangée reste courte. */
        const val PORTAL_FILL_TRIES = 3
        /**
         * Genres réels, sans accents ni majuscules : seule une catégorie du
         * portail qui en porte un peut devenir une rangée de genre. « 4K »,
         * « BOLLYWOOD » ou « |FR| AFRICAIN » n'en sont pas.
         */
        val GENRE_WORDS = listOf(
            "action", "animation", "arts martiaux", "aventure", "biopic",
            "catastrophe", "comedie", "crime", "documentaire", "drame",
            "espionnage", "famille", "familial", "fantastique", "fantasy",
            "guerre", "histoire", "historique", "horreur", "musical",
            "mystere", "peplum", "policier", "romance", "science fiction",
            "sci fi", "thriller", "western"
        )
        /** Durée maximale de la lecture des catégories du portail (2 minutes). */
        const val PORTAL_LOAD_MS = 120_000L
        /** Rails de genre ajoutés depuis les catégories du portail, au plus. */
        const val PORTAL_GENRE_RAILS = 8
        /** Films gardés par rangée venue du portail, pour le calcul suivant. */
        const val PORTAL_ITEMS_KEEP = 300
        /** Rails de l'accueil, dans l'ordre d'affichage, pour la personnalisation. */
        val HOME_RAILS = listOf(
            "resume" to "Reprendre la lecture",
            "live" to "En ce moment à la TV (chaînes françaises)",
            "recent_movies" to "Nouveautés Films",
            "top_movies" to "🔥 Top film du moment",
            "movie_category" to "🎲 Films Aléatoires par Catégorie (20 films · 15 min)",
            "genre_action" to "🎲 Action (20 films aléatoires · dynamique)",
            "genre_comedy" to "🎲 Comédie (20 films aléatoires · dynamique)",
            "genre_thriller" to "🎲 Thriller (20 films aléatoires · dynamique)",
            "genre_animation" to "🎲 Animation (20 films aléatoires · dynamique)",
            "genre_scifi" to "🎲 Science-fiction (20 films aléatoires · dynamique)",
            "genre_drama" to "🎲 Drame (20 films aléatoires · dynamique)",
            "recent_series" to "Nouveautés Séries",
            "top_series" to "🔥 Top séries du moment",
            "series_category" to "🎲 Séries Aléatoires par Catégorie (20 séries · 15 min)",
            "evening" to "Ce soir à la TV (Prime-Time 21h)",
            "sport" to "⚽ Chaînes Sport en direct"
        )
        /** Un nom de chaîne ou de bouquet de sport. */
        val SPORT_MARK = Regex(
            "(?i)(sport|foot|tennis|rugby|basket|formule|\\bf1\\b|nba|ufc|handball|athl|catch)"
        )
        /** Catégorie du portail qui porte déjà un classement : Top 100, Top Films… */
        val TOP_CATEGORY = Regex("(?i)(?<!\\p{L})(top|best|hit|populaire|populaires)(?!\\p{L})")
        /** Vignettes au maximum dans les rangées du soir. */
        const val MAX_RAIL_CARDS = 24
        /** Repli de l'onglet TV : 0 tout visible, 1 menu replié, 2 catégories repliées. */
        const val MAX_PANE_LEVEL = 2
        /** Marqueur de langue française en mot entier : VF, VOSTFR, FRENCH, FRANÇAIS, FR. */
        val FRENCH_MARK = Regex("(?i)(?<!\\p{L})(vf|vff|vostfr|french|fran[cç]ais|fr)(?!\\p{L})")
        /** Code d'origine du portail entre crochets, barres ou parenthèses : [TN], |FR|, (DZ). */
        val ORIGIN_TAG = Regex("(?i)[\\[(|]([a-z]{2})[\\])|]")
        /** Écritures non latines : un titre sans marque française vient d'ailleurs. */
        val NON_LATIN = Regex(
            "[\\u0590-\\u05FF\\u0600-\\u06FF\\u0750-\\u077F\\u0400-\\u04FF" +
                "\\u0900-\\u097F\\u0E00-\\u0E7F\\u3040-\\u30FF\\u4E00-\\u9FFF\\uAC00-\\uD7AF]"
        )
        /** Code d'origine qui n'est pas la France (Tunisie, Algérie, Maroc, Égypte…). */
        val FOREIGN_CODES = setOf(
            "tn", "dz", "ma", "eg", "sy", "lb", "jo", "iq", "sa", "ae", "kw", "qa", "bh",
            "om", "ye", "ps", "tr", "en", "us", "uk", "gb", "es", "it", "de", "pt", "nl",
            "be", "ch", "ru", "pl", "ro", "gr", "in", "pk", "bd", "ir", "af", "cn", "hk",
            "tw", "jp", "kr", "th", "vn", "id", "my", "ph", "mx", "br", "cl", "co", "pe",
            "ve", "au", "ca", "se", "no", "dk", "fi", "cz", "hu", "bg", "hr", "rs", "si",
            "sk", "ua", "lt", "lv", "ee", "is", "ie", "za", "ng", "ke", "sn", "ci", "cm",
            "ht", "al", "mk", "ba", "me", "by", "kz", "uz", "az", "ge", "am", "ar"
        )
        /** Langues françaises déjà rencontrées dans le champ langue du portail. */
        val FRENCH_LANGS = setOf("fr", "vf", "vff", "vostfr", "french", "français", "francais")

        /** Année d'un titre : précompilée pour éviter une compilation par carte. */
        val YEAR_REGEX = Regex("(?:19|20)\\d{2}")
        /** « Sport FR (8) » → « Sport FR » : compte déjà dans l'en-tête. */
        val GROUP_COUNT_REGEX = Regex("\\s*\\(\\d+\\)$")
    }

    /**
     * Mesure explicite d'un clic sur un bouquet : chaque étape est horodatée
     * depuis le clic, jusqu'à la première image réellement dessinée.
     */
    private class BouquetTrace(private val group: String) {
        private val start = System.currentTimeMillis()
        private val steps = StringBuilder()

        fun mark(stage: String) {
            val ms = System.currentTimeMillis() - start
            steps.append(' ').append(stage).append('=').append(ms).append("ms")
            TimingLog.log("bouquet[$group] $stage en $ms ms")
        }

        fun finish(stage: String, count: Int) {
            val ms = System.currentTimeMillis() - start
            TimingLog.log(
                "bouquet[$group] TERMINÉ : $stage à $ms ms ($count chaînes) |$steps"
            )
        }
    }

    private lateinit var binding: ActivityMainBinding
    private val repo: Repo by lazy { (application as App).repo }

    private lateinit var groupAdapter: GroupAdapter
    private lateinit var channelAdapter: ChannelAdapter

    /** Mini-player de l'onglet TV : aperçu muet de la chaîne survolée. */
    private lateinit var preview: ChannelPreview

    private var currentGroupKey = "all"
    private var searchActive = false

    /** Onglet TV en grille adaptative plutôt qu'en rangées de programmes. */
    private var gridMode = false

    /**
     * Repli progressif de l'onglet TV : choisir une catégorie range le menu
     * principal, choisir une chaîne range aussi la colonne des catégories.
     * Le retour les rouvre dans l'ordre inverse.
     */
    private var paneLevel = 0
    private var baseList: List<Channel> = emptyList()

    /**
     * Catégorie à laquelle appartient réellement [baseList]. Elle n'est écrite
     * qu'en même temps que la liste : pendant le chargement d'un bouquet, la
     * liste affichée est encore celle du bouquet précédent et ne doit jamais
     * être prise pour celle du bouquet demandé (sinon le lecteur recevait la
     * mauvaise liste).
     */
    private var baseListKey = "all"

    /** Chronométrage du dernier clic sur un bouquet (clic → chaînes affichées). */
    private var bouquetTrace: BouquetTrace? = null


    /** IPTV dont les données sont actuellement chargées à l'écran. */
    private var loadedPlaylistId: String = ""
    /**
     * Catalogue films de l'IPTV active. Une seule liste existe : celle gardée
     * par Repo. L'écran ne fait que la lire, donc une Mi Box ne garde pas deux
     * copies du catalogue en mémoire.
     */
    private fun filmCatalog(): List<VodItem> = repo.cachedVod(VodItem.KIND_MOVIE)

    private fun seriesCatalog(): List<VodItem> = repo.cachedVod(VodItem.KIND_SERIES)

    /** Rails lourds (Top 100, genres) calculés sur le cache, hors du fil principal. */
    /** Rails « récents » alimentés par TMDB, calculés hors du fil principal. */
    /** Rangées de genre que le repli sur les catégories du portail a remplies. */
    /** Source et quart d'heure du repli des genres sur le portail. */
    /** Essais du repli portail déjà faits dans ce quart d'heure. */
    /** Lecture du portail des genres en cours. */

    /** Film unique de « À l'affiche », tiré une fois par démarrage, et sa description. */
    /** Fond large TMDB du film du jour, quand il existe. */
    /** Note TMDB du film du jour, quand elle existe. */
    /** Origine du résumé du bandeau (« IMDb en anglais », « Wikipédia… »). */
    /** Une recherche de description est en cours : pas de doublon. */
    /** Films déjà essayés sans description : inutile de les redemander. */

    /** Vrai jusqu'au premier focus posé sur le bandeau, au lancement uniquement. */

    /** Rails « par catégorie » des films et des séries : même logique partagée. */

    /** Rails « Top 100 du moment », films et séries. */

    /** Rails de genre (Action, Comédie, Thriller, Animation, Science-fiction, Drame). */

    /** Rails de genre ajoutés depuis les catégories du portail, une par catégorie. */

    /** Tous les rails de genre affichés : fixes puis ceux du portail. */

    /** Rangée de l'accueil qui porte le focus, pour ne faire défiler que sur changement. */

    /** Puce de catégorie choisie, dont le focus doit revenir après reconstruction. */

    private val handler = Handler(Looper.getMainLooper())

    /** Panneau « Téléchargements » affiché dans le contenu, menu principal à gauche. */
    private var downloadsTab = false
    private lateinit var downloadAdapter: DownloadAdapter
    private val downloadTick = object : Runnable {
        override fun run() {
            if (!downloadsTab) return
            refreshDownloads()
            handler.postDelayed(this, 1000L)
        }
    }

    /** Job du dernier rafraîchissement de la liste : annulé si un nouveau arrive. */
    private var rowRefreshJob: Job? = null

    /** Job qui filtre et trie la catégorie hors du fil principal. */
    private var listLoadJob: Job? = null

    /** Vrai pendant un défilement : le rafraîchissement périodique attend. */
    private var listScrolling = false

    /** Job du chargement initial (réseau) : annulé à la pause pour ne pas laisser
     *  de processus tourner en arrière-plan. */
    private var dataLoadJob: Job? = null

    /** Une seule demande de fermeture à la fois (télécommande + geste de retour). */
    private var exitPrompt = false

    /** Empreinte des données affichées : évite de tout reconstruire au retour. */
    private var lastStamp = ""

    /** Faux tant que les catalogues du disque n'ont pas été relus. */
    private var homeSeeded = false

    /** Dernière tentative de chargement de l'aperçu VOD pour l'accueil (réessai si vide). */

    private val clockTick = object : Runnable {
        override fun run() {
            val clock = formatClock(System.currentTimeMillis())
            binding.clock.text = clock
                        handler.postDelayed(this, 20_000L)
        }
    }

    private val listTick = object : Runnable {
        override fun run() {
            // Pendant un défilement, on ne remplace pas les rangées : le diff
            // arrivait au milieu du geste et le défilement sautait.
            if (!searchActive && !listScrolling &&
                binding.channelList.scrollState == RecyclerView.SCROLL_STATE_IDLE
            ) {
                refreshChannelRows()
            }
            preview.refresh()
            handler.postDelayed(this, 60_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Journal de lecture directement dans Download : sur Android 8/9 (Mi Box
        // S), le droit d'écriture doit être accordé, sinon la copie automatique
        // reste cachée dans Android/data et l'export échoue.
        if (android.os.Build.VERSION.SDK_INT in 23..28 &&
            checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(
                arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE),
                9
            )
        }
        // Processus recréé sans être passé par le choix du profil : on y retourne,
        // pour ne jamais afficher les playlists d'un autre profil.
        if (Store.currentProfile.isBlank()) {
            startActivity(
                Intent(this, ProfileActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            )
            finish()
            return
        }
        val tCreate = System.currentTimeMillis()
        TimingLog.log("MainActivity.onCreate debut")
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        preview = ChannelPreview(this, repo, binding)
        // Clic sur le mini-lecteur : lance la chaîne affichée en plein écran.
        binding.previewVideoFrame.setOnClickListener { preview.currentChannel()?.let { play(it) } }
        binding.previewVideoFrame.isClickable = true
        binding.previewVideoFrame.isFocusable = true
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 7)
        }

        setupRail()
        setupLists()
        setupDownloads()
        // L'accueil s'affiche tout de suite ; les catalogues en cache sont relus
        // plus loin, hors du fil principal, sinon la transition reste figée.

        binding.searchInput.doAfterTextChanged { text ->
            applySearch(text?.toString().orEmpty())
        }

        binding.emptyAction.setOnClickListener { openSettings() }
        // Choix de la source (playlist) directement dans l'onglet TV : avec
        // plusieurs abonnements, on reste sur la catégorie choisie.
        binding.sourceChip.setOnClickListener { showSourcePicker() }
        val clock = formatClock(System.currentTimeMillis())
        binding.clock.text = clock
                showLive()
        loadData()
        TimingLog.log("MainActivity.onCreate fin en ${System.currentTimeMillis() - tCreate} ms")
    }

    override fun onResume() {
        super.onResume()
        handler.post(clockTick)
        // Le tick périodique n'est pas lancé tout de suite : il doublait le
        // travail de refreshAfterReturn() et figeait la transition au retour.
        handler.removeCallbacks(listTick)
        handler.postDelayed(listTick, 60_000L)
        // Le retour s'anime d'abord : le rafraîchissement attend la frame suivante
        // au lieu de bloquer la transition entre deux écrans.
        handler.post { refreshAfterReturn() }
        handler.post { preview.resume() }
        if (downloadsTab) handler.post { refreshDownloads() }
    }

    /**
     * Au retour d'un autre écran, rien n'est reconstruit si rien n'a changé :
     * ni les catégories, ni les rangées de chaînes, ni l'accueil.
     */
    private fun refreshAfterReturn() {
        if (isFinishing || isDestroyed) return
        // Un changement de source IPTV (depuis les Playlists ou les Réglages)
        // doit recharger chaînes, guide, films, séries et rails, même si
        // MainActivity était restée en arrière-plan.
        val activeId = repo.store.activePlaylistId
        if (activeId != loadedPlaylistId) {
            loadedPlaylistId = activeId
            repo.resetMemory()
            resetSourceState()
            loadData()
            return
        }
        if (!repo.loaded) return
        val t0 = System.currentTimeMillis()
        val stamp = contentStamp()
        if (stamp != lastStamp) {
            lastStamp = stamp
            onDataReady()
            TimingLog.log("retour: contenu changé, onDataReady en ${System.currentTimeMillis() - t0} ms")
            return
        }
        TimingLog.log("retour: rien à faire en ${System.currentTimeMillis() - t0} ms")
    }

    private fun contentStamp(): String = listOf(
        repo.store.activePlaylistId,
        repo.channelCount,
        repo.epg.size,
        repo.epgVersion,
        repo.store.favorites.hashCode(),
        repo.store.myList.hashCode(),
        repo.store.recents.hashCode(),
        repo.store.hiddenChannels.hashCode(),
        repo.store.vodRecent.size
    ).joinToString("|")

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(clockTick)
        handler.removeCallbacks(listTick)
        handler.removeCallbacks(downloadTick)
        // Annule le rafraîchissement en cours pour ne pas laisser un calcul
        // tourner en arrière-plan (figeait la navigation au retour).
        rowRefreshJob?.cancel()
        rowRefreshJob = null
        listLoadJob?.cancel()
        listLoadJob = null
        // Annule le chargement réseau en cours pour ne pas laisser de processus
        // tourner en arrière-plan (figeait la navigation au retour du profil).
        dataLoadJob?.cancel()
        dataLoadJob = null
        // Le décodeur de l'aperçu est rendu avant toute lecture plein écran.
        preview.stop()
    }

    override fun onDestroy() {
        // Plus rien ne doit tourner ni toucher aux vues d'un écran détruit :
        // un rappel ou un calcul terminé après la fermeture de l'activité
        // levait une exception sur une vue déjà supprimée.
        handler.removeCallbacksAndMessages(null)
        rowRefreshJob?.cancel()
        listLoadJob?.cancel()
        dataLoadJob?.cancel()
        if (::preview.isInitialized) preview.stop()
        super.onDestroy()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            handleBack()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    @Deprecated("Remplace par onKeyDown, garde pour le bouton de retour du telephone")
    override fun onBackPressed() {
        handleBack()
    }

    /** Retour depuis l'accueil : on demande toujours avant de fermer l'application. */
    private fun handleBack() {
        if (searchActive) {
            hideSearch()
            binding.navSearch.requestFocus()
            return
        }
        // Depuis Téléchargements, Retour ramène à l'accueil plutôt que de
        // fermer l'application.
        if (downloadsTab) {
            startActivity(Intent(this, HomeActivity::class.java))
            return
        }
        // Retour progressif : on ne rouvre qu'un niveau à la fois, pour revenir
        // au panneau précédent au lieu de tout déplier d'un coup.
        if (paneLevel > 0) {
            setPaneLevel(paneLevel - 1)
            focusContent()
            return
        }
        confirmExit()
    }

    /** Niveau de repli de l'onglet TV, appliqué aux deux colonnes. */
    private fun setPaneLevel(level: Int) {
        paneLevel = level.coerceIn(0, MAX_PANE_LEVEL)
        applyPaneLevel()
    }

    /**
     * Applique le repli : sur l'accueil rien n'est replié, le menu principal y
     * est indispensable ; sur l'onglet TV chaque niveau retire une colonne.
     *
     * Le rail ne disparaît jamais complètement : en mode compact, seuls les
     * libellés et la marque sont masqués, les icônes restent cliquables pour
     * pouvoir choisir une autre destination (catégorie) même après repli.
     */
    private fun applyPaneLevel() {
        val level = paneLevel
        val compactRail = level >= 1
        // On ne masque jamais un composant qui a le focus : on le déplace d'abord.
        if (level >= 2 && binding.groupPane.hasFocus()) {
            binding.groupPane.clearFocus()
            binding.channelList.requestFocus()
        }
        // Mode compact du rail : icônes gardées, libellés et marque masqués.
        binding.railBrand.visibility = if (compactRail) View.GONE else View.VISIBLE
        binding.railName.visibility = if (compactRail) View.GONE else View.VISIBLE
        val railContainer = binding.rail.getChildAt(0) as? android.widget.LinearLayout
        if (railContainer != null) {
            for (i in 0 until railContainer.childCount) {
                val child = railContainer.getChildAt(i)
                if (child is android.widget.LinearLayout) {
                    for (j in 0 until child.childCount) {
                        val c = child.getChildAt(j)
                        if (c is android.widget.TextView) {
                            c.visibility = if (compactRail) View.GONE else View.VISIBLE
                        }
                    }
                } else if (child is View) {
                    // Séparateur : masqué en mode compact.
                    child.visibility = if (compactRail) View.GONE else View.VISIBLE
                }
            }
        }
        // Largeur réduite en mode compact pour laisser la place aux chaînes.
        val params = binding.rail.layoutParams
        val compactWidth = dp(72f).toInt()
        val normalWidth = resources.getDimensionPixelSize(R.dimen.rail_width)
        params.width = if (compactRail) compactWidth else normalWidth
        binding.rail.layoutParams = params
        binding.rail.visibility = View.VISIBLE
        binding.groupPane.visibility = if (level >= 2) View.GONE else View.VISIBLE
    }

    private fun confirmExit() {
        if (exitPrompt || isFinishing) return
        exitPrompt = true
        AlertDialog.Builder(this)
            .setTitle("Quitter NovaTV ?")
            .setMessage("Voulez-vous vraiment fermer l'application ?")
            .setPositiveButton("Quitter") { _, _ ->
                exitPrompt = false
                finishAffinity()
            }
            .setNegativeButton("Rester", null)
            .setOnDismissListener { exitPrompt = false }
            .show()
    }

    private fun setupRail() {
        // Sur téléphone, le rail doit tenir entier en paysage : on retire le logo et le
        // nom de l'app pour laisser la place aux destinations. La TV les conserve.
        if (!Screen.isTelevision(this)) {
            binding.railBrand.visibility = View.GONE
            binding.railName.visibility = View.GONE
        }

        binding.navHome.setOnClickListener { startActivity(Intent(this, HomeActivity::class.java)) }
        binding.navMyList.setOnClickListener { openMyListVod() }
        binding.navLive.setOnClickListener { startActivity(Intent(this, TvActivity::class.java)) }
        // Le guide s'ouvre directement sur le tableau des chaînes par catégorie.
        binding.navGuide.setOnClickListener { openGuide() }
        binding.navMovies.setOnClickListener { openVod(VodItem.KIND_MOVIE) }
        binding.navSeries.setOnClickListener { openVod(VodItem.KIND_SERIES) }
        binding.navReplay.setOnClickListener {
            startActivity(Intent(this, ReplayActivity::class.java))
        }
        binding.navMulti.setOnClickListener {
            startActivity(Intent(this, MultiScreenActivity::class.java))
        }
        binding.navRecordings.setOnClickListener {
            startActivity(Intent(this, RecordingsActivity::class.java))
        }
        binding.navDownloads.setOnClickListener { showDownloads() }
        binding.navSources.setOnClickListener {
            startActivity(Intent(this, PlaylistsActivity::class.java))
        }
        binding.navSearch.setOnClickListener { showSearch() }
        binding.navSettings.setOnClickListener { openSettings() }
        binding.navDiscovery.setOnClickListener {
            startActivity(Intent(this, DiscoveryActivity::class.java))
        }

        val railItems = listOf(
            binding.navHome, binding.navLive, binding.navGuide,
            binding.navMovies, binding.navSeries, binding.navMyList, binding.navReplay, binding.navMulti,
            binding.navRecordings, binding.navDownloads, binding.navSources,
            binding.navSearch, binding.navDiscovery, binding.navSettings
        )
        railItems.forEach { item ->
            item.setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                    focusContent()
                    true
                } else {
                    false
                }
            }
        }
    }

    /**
     * Onglet TV : s'ouvre directement sur le guide pleine largeur, colonne des
     * catégories repliée, comme sur la capture de référence. Le retour (ou ◀)
     * rouvre les catégories, avec le bouton « Source IPTV » en haut.
     */
    private fun openLiveTab() {
        val tNav = System.currentTimeMillis()
        hideSearch()
        refreshGroups()
        TimingLog.log("onglet TV: catégories+chaînes en ${System.currentTimeMillis() - tNav} ms")
        // Première ouverture : menu non rétréci, bouquets et chaînes visibles.
        // Le repli n'intervient qu'au choix d'un bouquet.
        showLive(collapse = false)
        TimingLog.log("onglet TV: prêt en ${System.currentTimeMillis() - tNav} ms")
        // Catégories masquées : le focus va aux chaînes, sinon à ce qui reste
        // visible (jamais un composant caché).
        focusContent()
    }

    /** Guide TV : tableau direct des chaînes, groupées par catégorie. */
    private fun openGuide() {
        startActivity(Intent(this, GuideActivity::class.java))
    }

    private fun focusContent() {
        if (binding.channelList.adapter?.itemCount ?: 0 > 0) {
            binding.channelList.requestFocus()
        } else if (binding.groupPane.visibility == View.VISIBLE &&
            (binding.groupList.adapter?.itemCount ?: 0) > 0
        ) {
            binding.groupList.requestFocus()
        } else {
            binding.emptyAction.requestFocus()
        }
    }

    private fun setupLists() {
        groupAdapter = GroupAdapter(
            onClick = { item ->
                val trace = BouquetTrace(item.title)
                bouquetTrace = trace
                trace.mark("clic reçu")
                currentGroupKey = item.key
                groupAdapter.setSelected(item.key)
                trace.mark("catégorie sélectionnée")
                // La liste se met à jour et le menu des bouquets s'effondre dans
                // le même passage de layout (collapsePane) : évite un gel de
                // plusieurs secondes sur les box TV (deux passes → une).
                refreshChannelRows(collapsePane = true)
                trace.mark("listes préparées, menu replié")
            },
            onLongClick = { item -> openGroupOptions(item) }
        )
        binding.groupList.layoutManager = LinearLayoutManager(this)
        binding.groupList.adapter = groupAdapter
        // Aucune animation de liste : sur une box, chaque animation ajoute des
        // frames perdues pendant le défilement des bouquets et des chaînes.
        binding.groupList.itemAnimator = null
        binding.groupList.setItemViewCacheSize(16)

        channelAdapter = ChannelAdapter(
            onClick = { row -> showChannelMenu(row.channel) },
            onLongClick = { row -> showChannelOptions(row.channel) }
        )
        channelAdapter.onRowFocused = { row -> preview.hover(row.channel) }
        binding.channelList.adapter = channelAdapter
        binding.channelList.itemAnimator = null
        binding.channelList.setItemViewCacheSize(12)
        binding.channelList.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                listScrolling = newState != RecyclerView.SCROLL_STATE_IDLE
            }
        })
        gridMode = repo.store.channelGrid
        binding.viewMode.setOnClickListener { toggleChannelView() }
        // La largeur utile change entre TV, téléphone et colonnes repliées : le
        // nombre de colonnes suit au lieu d'être figé au démarrage.
        binding.channelList.addOnLayoutChangeListener { _, _, _, right, _, _, _, oldRight, _ ->
            if (gridMode && right != oldRight) updateGridSpans()
        }
        applyChannelView()

        binding.channelList.setOnKeyListener { _, keyCode, event ->
            // En grille, ◀ ne sort de la liste qu'une fois la première colonne
            // atteinte : à l'intérieur, il déplace simplement le focus.
            if (event.action == KeyEvent.ACTION_DOWN &&
                keyCode == KeyEvent.KEYCODE_DPAD_LEFT &&
                (!gridMode || focusedColumn() == 0) &&
                binding.groupPane.visibility == View.VISIBLE
            ) {
                binding.groupList.requestFocus()
                true
            } else {
                false
            }
        }

        binding.groupList.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                binding.channelList.requestFocus()
                true
            } else {
                false
            }
        }

        binding.searchInput.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                binding.channelList.requestFocus()
                true
            } else {
                false
            }
        }
    }

    /**
     * Applique la vue choisie aux chaînes : rangées détaillées ou grille de
     * vignettes. Le même adaptateur sert les deux, seul le type de vue change.
     */
    private fun applyChannelView() {
        channelAdapter.grid = gridMode
        binding.viewMode.text = if (gridMode) "Liste" else "Grille"
        binding.channelList.layoutManager =
            if (gridMode) GridLayoutManager(this, gridSpans()) else LinearLayoutManager(this)
        updateList(binding.channelList) { channelAdapter.notifyDataSetChanged() }
        if (gridMode) binding.channelList.post { updateGridSpans() }
    }

    /** Bascule rangées / grille, mémorisée pour les prochains lancements. */
    private fun toggleChannelView() {
        bouquetTrace?.mark("changement de vue demandé")
        gridMode = !gridMode
        repo.store.channelGrid = gridMode
        applyChannelView()
    }

    /** Environ 200 dp par vignette : 2 colonnes sur un téléphone, jusqu'à 6 sur une TV. */
    private fun gridSpans(): Int {
        val width = binding.channelList.width.takeIf { it > 0 }
            ?: (resources.configuration.screenWidthDp * resources.displayMetrics.density).toInt()
        return (width / dp(200f)).coerceIn(2, 6)
    }

    private fun updateGridSpans() {
        val manager = binding.channelList.layoutManager as? GridLayoutManager ?: return
        manager.spanCount = gridSpans()
    }

    /** Colonne du focus dans la grille ; 0 pour une rangée de liste. */
    private fun focusedColumn(): Int {
        var view: View? = currentFocus
        while (view != null && view.parent !== binding.channelList) view = view.parent as? View
        val position = view?.let { binding.channelList.getChildAdapterPosition(it) } ?: -1
        if (position < 0) return 0
        val spans = (binding.channelList.layoutManager as? GridLayoutManager)?.spanCount ?: 1
        return position % spans
    }


    /**
     * Le focus change de rangée : celle-ci vient en haut de la page. Le bandeau
     * quitte donc l'écran dès que l'on descend dans les rangées.
     */


    /** [collapse] : ouvre l'onglet avec la colonne des catégories repliée. */
    private fun showLive(collapse: Boolean = false) {
        downloadsTab = false
        handler.removeCallbacks(downloadTick)
        binding.downloadsPane.visibility = View.GONE
        binding.livePane.visibility = View.VISIBLE
        // L'aperçu n'a de place que sur un écran assez large : la TV, et un
        // téléphone tenu en paysage (Galaxy S23 Ultra). Une box qui ne
        // s'annonce pas TV est donc couverte elle aussi.
        val fits = Screen.fitsPreview(this)
        binding.previewPane.visibility = if (fits) View.VISIBLE else View.GONE
        if (fits) applyPreviewSize()
        // Replié à l'ouverture de l'onglet TV, déplié pour les autres entrées.
        setPaneLevel(if (collapse) 2 else 0)
        if (repo.visibleChannels().isNotEmpty()) binding.emptyPane.visibility = View.GONE
        preview.ensure(baseList.firstOrNull())
    }

    /**
     * Taille réellement adaptative du mini-lecteur : on ne s'appuie plus sur des
     * seaux de dimensions (values-w600dp…), mais sur la largeur réelle de
     * l'écran, pour un rendu fluide du téléphone paysage à la TV.
     */
    private fun applyPreviewSize() {
        val widthDp = resources.configuration.screenWidthDp
        // TV et téléphone en paysage : la vidéo prend un tiers de la largeur et
        // la fiche garde la place de lire le résumé, comme sur la capture.
        // Téléphone tenu en portrait (Galaxy S23 Ultra, ~410 dp) : à ce tiers
        // la fiche tomberait sous 270 dp et le résumé serait illisible. Le
        // mini-lecteur y devient donc dominant et la description se contente
        // de la largeur restante.
        val narrow = widthDp < 700
        val previewWidthDp =
            if (narrow) (widthDp * 0.58f).coerceIn(200f, 430f)
            else (widthDp * 0.34f).coerceIn(260f, 540f)
        val density = resources.displayMetrics.density
        val widthPx = (previewWidthDp * density).toInt()
        val videoHeightPx = (widthPx * 9 / 16)
        binding.previewVideoFrame.layoutParams = binding.previewVideoFrame.layoutParams.apply {
            width = widthPx
            height = videoHeightPx
        }
        // Écart vidéo / fiche réduit quand la place est comptée.
        binding.previewInfo.setPadding(
            dp(if (narrow) 10f else 14f).toInt(),
            binding.previewInfo.paddingTop,
            binding.previewInfo.paddingRight,
            binding.previewInfo.paddingBottom
        )
    }

    /**
     * Focus d'ouverture de l'accueil : au lancement le film à l'affiche, ensuite
     * la première vignette — le bandeau ne reprend jamais le focus au retour.
     */

    /** Premier focus sur le bandeau : une seule fois, au lancement, si l'utilisateur n'a pas bougé. */

    /**
     * Règle unique de reprise du focus sur l'accueil : vrai quand l'utilisateur
     * a déjà posé le focus, auquel cas on n'y touche pas.
     *
     * Le focus est laissé en place dès qu'il a quitté « Accueil », et aussi
     * quand il est déjà dans [zone] (les rails, pour la première vignette).
     * Seul un focus resté sur « Accueil » — ou absent — autorise la reprise.
     */

    /**
     * Focus sur la première vignette du premier rail.
     *
     * La liste n'est pas toujours mesurée au moment où l'utilisateur appuie sur
     * ▶ depuis le menu (accueil encore en chargement, retour d'un autre écran,
     * rangée recyclée) : la recherche renvoyait alors null, le focus retombait
     * sur « Accueil » et ▶ semblait ne rien faire. On réessaie après les passes
     * de layout au lieu d'abandonner au premier essai.
     */


    /**
     * Film en français. Le portail écrit les titres non français en arabe, en
     * cyrillique ou en chinois : ces titres sont écartés, sauf s'ils portent
     * une marque française (VF, VOSTFR, FR…). Un titre écrit en lettres
     * latines garde sa place, même si le portail y ajoute un code de pays
     * (« |TN| ») : ce code dit l'origine du film, pas sa langue.
     */
    /** Vrai si le portail actif sert du contenu en français (pays francophone). */
    /**
     * Un film est français si son titre ou sa catégorie porte une marque
     * française (VF, FR…), si sa langue est le français, ou si son titre est
     * en lettres latines (le code de pays dit l'origine, pas la langue).
     * Les titres en écriture non latine (arabe…) ne sont pas français, sauf
     * marque ou langue française explicite.
     */
    private fun isFrench(item: VodItem): Boolean = FrenchFilter.isFrench(item)

    /**
     * Films en français pour les rails et le bandeau de l'accueil. Si aucun
     * titre n'est en français, tout le catalogue est gardé : un accueil vide
     * n'apprend rien à l'utilisateur.
     */
    private fun frenchFilms(items: List<VodItem>): List<VodItem> =
        items.filter { isFrench(it) }

    /**
     * Source de secours pour les films français : la première catégorie du
     * portail dont le nom annonce des nouveautés ou du contenu français. Utile
     * quand le catalogue global (trié par ajout récent) ne contient que des
     * films en arabe.
     */
    private suspend fun frenchMovieSource(): List<VodItem> {
        if (repo.store.sourceMode != Store.MODE_STALKER) return emptyList()
        val cats = runCatching { repo.vodCategories(VodItem.KIND_MOVIE) }
            .getOrDefault(emptyList())
        val pick = cats.firstOrNull { it.name.contains("NOUVEAUT", ignoreCase = true) }
            ?: cats.firstOrNull { it.name.contains("FR", ignoreCase = true) }
        if (pick == null) return emptyList()
        return runCatching { repo.loadVodCategory(VodItem.KIND_MOVIE, pick.id, pick.name) }
            .getOrDefault(emptyList())
    }

    /** Chaînes françaises ; si aucune n'est marquée, on garde tout le catalogue. */
    private fun frenchChannels(items: List<Channel>): List<Channel> =
        items.filter { FRENCH_MARK.containsMatchIn(it.name) || FRENCH_MARK.containsMatchIn(it.group) }
            .ifEmpty { items }

    /** Année d'un titre, qu'elle soit un millésime ou une date d'ajout du portail. */
    private fun vodYear(item: VodItem): Int =
        YEAR_REGEX
            .find(item.year.orEmpty())
            ?.value
            ?.toIntOrNull()
            ?: 0

    /**
     * Rails « récents » des films et des séries : l'année en cours d'abord, puis
     * les millésimes les plus proches. Un titre sans année reste affichable en
     * fin de liste, sinon un portail qui ne renseigne pas l'année viderait le
     * rail. Les doublons de titre et d'année sont retirés.
     */

    /**
     * Complète un rail jusqu'à [limit] titres : le contenu de [base] d'abord,
     * dans son ordre, puis les titres les plus récents de [pool] qui manquent.
     * Les titres de [exclude] sont ignorés.
     */

    /**
     * Titres de la catégorie « Nouveautés » du portail, dans l'ordre du portail.
     * C'est la même liste que celle de l'onglet Films (ou Séries) quand on
     * choisit cette catégorie. Le cache disque passe en premier.
     */

    /** Classement des chaînes de l'accueil, mémorisé une minute (voir plus bas). */


    /**
     * Choix de la source (playlist) depuis la catégorie TV. La playlist active
     * change, son cache est relu, puis le menu TV et l'accueil se reconstruisent
     * sur son contenu : plus besoin de passer par Réglages › Playlists.
     */
    /** Type de source abrégé, affiché à côté du nom de l'IPTV (« STK », « XT »…). */
    private fun sourceTypeLabel(playlist: PlaylistConfig): String = when (playlist.mode) {
        Store.MODE_XTREAM -> "XTREAM"
        Store.MODE_STALKER -> "STALKER"
        else -> "M3U"
    }

    private fun showSourcePicker() {
        val playlists = repo.store.playlists
        val activeId = repo.store.activePlaylistId
        val dialog = Dialog(this)
        val picker = DialogSourcePickerBinding.inflate(layoutInflater)
        dialog.setContentView(picker.root)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)

        val adapter = SourceCardAdapter(
            onClick = { card ->
                if (card.id == activeId) {
                    android.widget.Toast.makeText(
                        this,
                        "Cette source est déjà active",
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                } else {
                    dialog.dismiss()
                    switchPlaylist(card.id)
                }
            },
            onDelete = { card -> confirmDeleteSource(card, dialog) }
        )
        picker.sourceList.layoutManager = LinearLayoutManager(this)
        picker.sourceList.adapter = adapter
        adapter.submit(
            playlists.map { playlist ->
                SourceCard(
                    id = playlist.id,
                    name = playlist.displayName(),
                    host = playlist.hostLabel().trimEnd('/'),
                    type = sourceTypeLabel(playlist),
                    active = playlist.id == activeId
                )
            }
        )
        val empty = playlists.isEmpty()
        picker.sourceEmpty.visibility = if (empty) View.VISIBLE else View.GONE
        picker.sourceList.visibility = if (empty) View.GONE else View.VISIBLE
        picker.btnSourceAdd.setOnClickListener {
            dialog.dismiss()
            openNewPlaylist()
        }
        picker.btnSourceClose.setOnClickListener { dialog.dismiss() }

        // L'app est en paysage : la hauteur utile ne fait que quelques centaines
        // de dp. On mesure la fenêtre sans la liste, puis on donne à la liste
        // exactement la place restante pour que les boutons restent visibles.
        val listParams = picker.sourceList.layoutParams
        listParams.height = 0
        picker.sourceList.layoutParams = listParams
        picker.root.measure(
            View.MeasureSpec.makeMeasureSpec(dp(480f).toInt(), View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val chromeHeight = picker.root.measuredHeight
        val availableHeight = (resources.displayMetrics.heightPixels * 0.86f).toInt()
        listParams.height = (availableHeight - chromeHeight)
            .coerceIn(dp(88f).toInt(), dp(300f).toInt())
        picker.sourceList.layoutParams = listParams

        dialog.setOnShowListener {
            // Largeur bornée à l'écran (téléphone paysage compris) et hauteur
            // libre : la liste défile, les boutons restent visibles.
            dialog.window?.setLayout(
                minOf((resources.displayMetrics.widthPixels * 0.92f).toInt(), dp(560f).toInt()),
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            if (empty) picker.btnSourceAdd.requestFocus()
            else picker.sourceList.requestFocus()
        }
        dialog.show()
    }

    /** Suppression d'une IPTV depuis les cartes du sélecteur de source. */
    private fun confirmDeleteSource(card: SourceCard, dialog: Dialog) {
        AlertDialog.Builder(this)
            .setTitle("Supprimer cette IPTV ?")
            .setMessage(
                "« ${card.name} » et son cache (chaînes, guide, catalogue) seront supprimés."
            )
            .setPositiveButton(R.string.delete) { _, _ ->
                dialog.dismiss()
                val wasActive = card.id == repo.store.activePlaylistId
                repo.store.deletePlaylist(card.id)
                android.widget.Toast.makeText(
                    this,
                    "IPTV supprimée",
                    android.widget.Toast.LENGTH_SHORT
                ).show()
                if (!wasActive) return@setPositiveButton
                // La playlist active a disparu : on repart sur le cache de
                // celle qui a pris sa place, sans recharger toute l'activité.
                repo.resetMemory()
                resetSourceState()
                loadedPlaylistId = repo.store.activePlaylistId
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) { repo.loadFromCache() }
                    homeSeeded = true
                    onDataReady()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** « Ma liste » : onglet TV ouvert sur les chaînes mises de côté. */
    private fun openMyList() {
        hideSearch()
        currentGroupKey = "mylist"
        refreshGroups()
        showLive(collapse = false)
        focusContent()
    }

    /** Initialise la liste des téléchargements du panneau principal. */
    private fun setupDownloads() {
        downloadAdapter = DownloadAdapter(
            onOpen = { row -> playDownload(row) },
            onCancel = { row -> stopDownload(row) },
            onRetry = { row -> resumeDownload(row) },
            onDelete = { row -> confirmDeleteDownload(row) }
        )
        binding.downloadList.layoutManager = LinearLayoutManager(this)
        binding.downloadList.adapter = downloadAdapter
    }

    /**
     * « Téléchargements » : le panneau s'ouvre dans le contenu, en gardant le
     * menu principal à gauche. Les fichiers sont classés Films puis Séries.
     */
    private fun showDownloads() {
        downloadsTab = true
        preview.forget()
        preview.stop()
        binding.livePane.visibility = View.GONE
        binding.downloadsPane.visibility = View.VISIBLE
        binding.emptyPane.visibility = View.GONE
        binding.loadingPane.visibility = View.GONE
        refreshDownloads()
        if (downloadAdapter.itemCount > 0) {
            binding.downloadList.post { binding.downloadList.requestFocus() }
        }
        handler.removeCallbacks(downloadTick)
        handler.post(downloadTick)
    }

    private fun refreshDownloads() {
        if (!downloadsTab || isFinishing || isDestroyed) return
        downloadAdapter.submit(buildDownloadRows())
        val available = OfflineDownloads.downloadsByState(this, Download.STATE_COMPLETED).size
        binding.downloadsSubtitle.text = "$available élément(s) disponible(s) hors-ligne"
    }

    /** Lignes du panneau, groupées en « Films » puis « Séries ». */
    private fun buildDownloadRows(): List<DownloadRow> {
        val persisted = OfflineDownloads.downloadedVodItemsAll(this).associateBy { it.id }
        val films = ArrayList<DownloadRow>()
        val series = ArrayList<DownloadRow>()
        OfflineDownloads.allDownloads(this).forEach { download ->
            val id = download.request.id
            val seriesId = OfflineDownloads.seriesOf(this, id)
            val item = persisted[id] ?: persisted[seriesId]
            val isSeries = seriesId.isNotBlank() || item?.kind == VodItem.KIND_SERIES
            val baseName = item?.name.orEmpty().ifBlank { id }
            val label = if (seriesId.isNotBlank()) OfflineDownloads.episodeLabel(this, id) else ""
            val title = if (label.isBlank()) baseName else "$baseName · $label"

            val total = download.contentLength.coerceAtLeast(0L)
            val received = download.getBytesDownloaded().coerceAtLeast(0L)
            val percent = if (total > 0L) ((received * 100) / total).toInt().coerceIn(0, 100) else 0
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
            val row = DownloadRow(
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
            if (isSeries) series.add(row) else films.add(row)
        }
        val activeFirst = Comparator<DownloadRow> { a, b ->
            rankDownload(a).compareTo(rankDownload(b))
        }
        val result = ArrayList<DownloadRow>(films.size + series.size + 2)
        if (films.isNotEmpty()) {
            result.add(
                DownloadRow("", "Films", "", 0, false, false, false, false, false, section = "Films")
            )
            result.addAll(films.sortedWith(activeFirst))
        }
        if (series.isNotEmpty()) {
            result.add(
                DownloadRow("", "Séries", "", 0, false, false, false, false, false, section = "Séries")
            )
            result.addAll(series.sortedWith(activeFirst))
        }
        return result
    }

    private fun rankDownload(row: DownloadRow): Int = when {
        row.showCancel -> 0
        row.error -> 2
        row.completed -> 3
        else -> 1
    }

    /**
     * Clic sur un fichier terminé : lecture directe depuis le disque, sans
     * passer par la fiche du film ou de la série.
     */
    private fun playDownload(row: DownloadRow) {
        val download = runCatching { OfflineDownloads.getDownload(this, row.id) }.getOrNull()
        if (download == null || download.state != Download.STATE_COMPLETED) {
            Toast.makeText(this, "Téléchargement pas encore terminé", Toast.LENGTH_SHORT).show()
            return
        }
        val seriesId = OfflineDownloads.seriesOf(this, row.id)
        val vod = OfflineDownloads.downloadedVodItemsAll(this)
            .firstOrNull { it.id == row.id || it.id == seriesId }
        vod?.let { repo.store.addVodRecent(it) }
        startActivity(
            Intent(this, PlayerActivity::class.java)
                .putExtra(PlayerActivity.EXTRA_URL, download.request.uri.toString())
                .putExtra(PlayerActivity.EXTRA_TITLE, row.title)
                .putExtra(PlayerActivity.EXTRA_VOD_ID, row.id)
                .putExtra(PlayerActivity.EXTRA_SERIES_ID, seriesId)
                .putExtra(PlayerActivity.EXTRA_POSTER, vod?.poster.orEmpty())
                .putExtra(PlayerActivity.EXTRA_START_MS, repo.store.vodPosition(row.id))
        )
    }

    /** Arrête (met en pause) un transfert depuis le panneau. */
    private fun stopDownload(row: DownloadRow) {
        OfflineDownloads.stop(this, row.id)
        Toast.makeText(this, "Téléchargement mis en pause", Toast.LENGTH_SHORT).show()
        binding.downloadList.postDelayed({ refreshDownloads() }, 300L)
    }

    /** Reprend un transfert arrêté ou échoué. */
    private fun resumeDownload(row: DownloadRow) {
        OfflineDownloads.resume(this, row.id)
        Toast.makeText(this, "Téléchargement repris", Toast.LENGTH_SHORT).show()
        binding.downloadList.postDelayed({ refreshDownloads() }, 300L)
    }

    /** Supprime un fichier téléchargé, après confirmation. */
    private fun confirmDeleteDownload(row: DownloadRow) {
        AlertDialog.Builder(this)
            .setTitle(row.title)
            .setMessage("Supprimer ce téléchargement ? Les fichiers hors-ligne seront effacés.")
            .setPositiveButton("Supprimer") { _, _ ->
                OfflineDownloads.remove(this, row.id)
                Toast.makeText(this, "Téléchargement supprimé", Toast.LENGTH_SHORT).show()
                binding.downloadList.postDelayed({ refreshDownloads() }, 200L)
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    /** « Ma liste » : films et séries ajoutés via le bouton « Ma liste ». */
    private fun openMyListVod() {
        startActivity(
            Intent(this, VodActivity::class.java)
                .putExtra(VodActivity.EXTRA_KIND, VodItem.KIND_MOVIE)
                .putExtra(VodActivity.EXTRA_CATEGORY, VodActivity.CATEGORY_MYLIST)
        )
    }

    /** Ajout d'une nouvelle playlist sans quitter le direct. */
    private fun openNewPlaylist() {
        startActivity(
            Intent(this, SettingsActivity::class.java)
                .putExtra(SettingsActivity.EXTRA_NEW, true)
        )
    }

    /**
     * Oublie tout ce qui a été calculé pour la source précédente (chaînes,
     * guide, accueil, rails) afin que TV, Films, Séries et accueil ne gardent
     * que le contenu de l'IPTV nouvellement sélectionné.
     */
    private fun resetSourceState() {
        currentGroupKey = "all"
        baseList = emptyList()
        baseListKey = "all"
        lastStamp = ""
        homeSeeded = false
        // Les catégories et les chaînes de l'ancienne IPTV quittent l'écran
        // tout de suite : pendant le téléchargement de la nouvelle source, la
        // liste ne doit pas continuer d'afficher l'abonnement précédent.
        if (::groupAdapter.isInitialized) {
            updateList(binding.groupList) { groupAdapter.submit(emptyList(), "all") }
        }
        if (::channelAdapter.isInitialized) channelAdapter.submit(emptyList())
        binding.listTitle.text = getString(R.string.live_title)
    }

    private fun switchPlaylist(id: String) {
        if (id == repo.store.activePlaylistId) {
            android.widget.Toast.makeText(
                this,
                "Cette source est déjà active",
                android.widget.Toast.LENGTH_SHORT
            ).show()
            return
        }
        repo.store.activatePlaylist(id)
        repo.resetMemory()
        resetSourceState()
        loadedPlaylistId = id
        android.widget.Toast.makeText(
            this,
            "Source : ${repo.store.activePlaylist?.displayName().orEmpty()}",
            android.widget.Toast.LENGTH_SHORT
        ).show()
        // Chargement du cache de la nouvelle source hors du thread principal
        // (lecture disque + images), puis affichage immédiat, puis rafraîchissement
        // en arrière-plan uniquement si nécessaire (pas de chaînes / EPG vide /
        // mise à jour due / pas de films ou séries en cache).
        lifecycleScope.launch {
            val catalogEmpty = withContext(Dispatchers.IO) {
                repo.loadFromCache()
                filmCatalog().isEmpty() && seriesCatalog().isEmpty()
            }
            homeSeeded = true
            onDataReady()

            val due = repo.store.epgOnStart && repo.store.epgUpdateDue()
            val needRefresh = !repo.hasChannels || repo.epg.isEmpty() || due || catalogEmpty
            if (needRefresh) {
                val blocking = !repo.hasChannels
                if (blocking) {
                    binding.loadingPane.visibility = View.VISIBLE
                    binding.loadingText.text = getString(R.string.loading)
                }
                val failed = repo.refresh(includeEpg = true) { status ->
                    if (blocking) runOnUiThread { binding.loadingText.text = status }
                }.isFailure
                if (blocking) binding.loadingPane.visibility = View.GONE
                if (failed && !isFinishing && !isDestroyed) {
                    android.widget.Toast.makeText(
                        this@MainActivity,
                        "Source conservée · ${repo.store.activePlaylist?.displayName().orEmpty()} : " +
                            (repo.lastError ?: "mise à jour impossible"),
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                }
                if (repo.store.sourceMode == Store.MODE_STALKER && repo.epg.isEmpty()) {
                    repo.loadStalkerEpg(repo.visibleChannels().take(30))
                }
                homeSeeded = true
                onDataReady()
            }
        }
    }

    /** Ouvre la liste des chaînes : action commune des rangées « chaînes » de l'accueil. */
    private fun openAllChannels() {
        hideSearch()
        showLive()
        refreshGroups()
        binding.channelList.requestFocus()
    }

    /**
     * Rail du soir : chaînes françaises et leur programme de 21 h. Le résultat
     * n'est recalculé que si le guide, les chaînes ou le jour changent, ou dès
     * qu'une émission affichée s'est terminée : jamais lourd pour la Mi Box.
     */
    private data class EveningEntry(val channel: Channel, val program: Program)


    /** Fin de la première émission affichée : passée, le rail est reconstruit. */


    /** 21 h du jour affiché : avant comme après, c'est le prime time de la soirée. */

    /**
     * Programme de la soirée d'une chaîne, jamais une émission terminée : celui
     * qui couvre 21 h tant qu'il n'est pas fini, sinon celui en cours, sinon le
     * prochain s'il commence dans les 30 minutes. Un trou de guide ne fait donc
     * jamais remonter une émission déjà passée.
     */

    /** Chaînes françaises de la soirée, classées par l'heure de leur programme. */

    /** Carte « Chaînes françaises · ce soir » : le programme choisi, ses
     * heures et son type (Film / Série / Sport / …). Moins de trois programmes
     * connus : la rangée est considérée comme vide.
     */

    /** Type d'une émission, d'après la catégorie fournie par le guide. */

    /**
     * Identifiants des films actuellement présents dans les rails de l'accueil
     * (films récents, top films, genres, catégorie). Le bandeau ne choisit
     * qu'au sein de cet ensemble, pour rester cohérent avec les rails affichés.
     */

    /**
     * Film du jour : sélection quotidienne TMDB + correspondance IPTV. Repli
     * sur l'ancienne sélection si TMDB ou le catalogue ne répondent pas.
     */

    /**
     * « À l'affiche » : un seul film, choisi au démarrage, avec sa description
     * chargée depuis la fiche.
     *
     * Priorité : un film marqué français, le plus récent d'abord, puis la
     * note. À égalité, on évite le film du démarrage précédent pour que le
     * bandeau change d'un lancement à l'autre.
     */

    /** Candidats du bandeau : films français des deux dernières années, affiche
     *  présente, tirés au hasard (graine par date + playlist) pour varier le
     *  poster d'un jour à l'autre, en évitant le film précédent. */

    /**
     * Description du film affiché. Le portail envoie souvent la fiche sans
     * résumé : le film cède alors sa place au suivant de [ordered] jusqu'à un
     * titre dont la description est connue. Un titre déjà essayé sans succès
     * n'est pas redemandé, pour ne pas relancer le réseau en boucle.
     */

    /** Note du portail, « 7.8 » ou « 7,8 » ; 0 quand elle manque. */


    /** Nouveau guide, minuit ou fin d'une émission : le rail du soir est republié. */

    /**
     * Le film à l'affiche est choisi pour une journée : à minuit, la date
     * change et l'affiche est renouvelée (film du jour suivant).
     */



    private fun loadData() {
        loadedPlaylistId = repo.store.activePlaylistId
        dataLoadJob?.cancel()
        dataLoadJob = lifecycleScope.launch {
            // Chaînes, guide et catalogues : lecture disque et analyse JSON hors du
            // fil principal, sinon l'écran d'accueil met plusieurs secondes à venir.
            val tCache = System.currentTimeMillis()
            withContext(Dispatchers.IO) {
                if (!repo.loadedForActivePlaylist()) repo.loadFromCache()
                val memory = repo.hasVodInMemory(VodItem.KIND_MOVIE) &&
                    repo.hasVodInMemory(VodItem.KIND_SERIES)
                val films = filmCatalog()
                val series = seriesCatalog()
                TimingLog.log(
                    "catalogue: ${System.currentTimeMillis() - tCache} ms · " +
                        "${films.size} films · ${series.size} séries · " +
                        if (memory) "depuis la mémoire" else "lu sur le disque"
                )
            }
            homeSeeded = true
            // Affiche tout de suite les chaînes et les rails déjà en cache,
            // sans attendre le rafraîchissement réseau.
            onDataReady()

            val due = repo.store.epgOnStart && repo.store.epgUpdateDue()
            var refreshFailed = false
            if (!repo.hasChannels && repo.store.hasSource) {
                binding.loadingPane.visibility = View.VISIBLE
                binding.loadingText.text = getString(R.string.loading)
                refreshFailed = repo.refresh(includeEpg = true) { status ->
                    runOnUiThread { binding.loadingText.text = status }
                }.isFailure
            } else if (repo.store.hasSource && (repo.epg.isEmpty() || due)) {
                // Rafraîchissement en arrière-plan : l'accueil reste visible.
                refreshFailed = repo.refresh(includeEpg = true) { status ->
                    runOnUiThread { binding.loadingText.text = status }
                }.isFailure
            }

            homeSeeded = true

            binding.loadingPane.visibility = View.GONE
            onDataReady()
            // La source choisie n'est jamais remplacée en cas d'échec : on le
            // dit clairement au lieu de laisser croire à un changement d'IPTV.
            if (refreshFailed && !isFinishing && !isDestroyed) {
                android.widget.Toast.makeText(
                    this@MainActivity,
                    "Source conservée · ${repo.store.activePlaylist?.displayName().orEmpty()} : " +
                        (repo.lastError ?: "mise à jour impossible"),
                    android.widget.Toast.LENGTH_LONG
                ).show()
            }

            if (repo.store.sourceMode == Store.MODE_STALKER && repo.epg.isEmpty()) {
                repo.loadStalkerEpg(repo.visibleChannels().take(30))
                refreshChannelRows()
                // Le short EPG vient d'être installé : le rail du soir doit
                // utiliser ce guide immédiatement, pas attendre le tick suivant.
            }

            // Guide public de secours : téléchargé en arrière-plan dès le
            // démarrage pour que le rail du soir soit complet plus tôt.
            launch(Dispatchers.IO) {
                if (repo.loadInternetEpg()) {
                    withContext(Dispatchers.Main) {
                        refreshGroups()
                    }
                }
            }

            // Guide de secours : seulement après l'affichage de l'accueil, et sans
            // jamais remplacer un guide fournisseur qui marche en partie.
            if (repo.needsFallbackEpg() && repo.loadInternetEpg()) {
                refreshGroups()
            }
        }
    }

    private fun openGroupOptions(item: GroupItem) {
        if (!item.key.startsWith("g:")) {
            android.widget.Toast.makeText(
                this,
                "Les options s'appliquent aux catégories de la playlist.",
                android.widget.Toast.LENGTH_SHORT
            ).show()
            return
        }
        startActivity(
            Intent(this, GroupOptionsActivity::class.java)
                .putExtra(GroupOptionsActivity.EXTRA_GROUP, item.key.removePrefix("g:"))
        )
    }

    /**
     * OK sur une chaîne : lecture directe, sauf si elle figure dans l'historique :
     * le menu court propose alors de l'en retirer.
     * Appui long : menu complet des options de la chaîne.
     */
    private fun showChannelMenu(channel: Channel) {
        // Une chaîne est choisie : la colonne des catégories se range aussi.
        setPaneLevel(2)
        if (!repo.store.recents.contains(channel.id)) {
            play(channel)
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Chaîne historique · ${repo.displayName(channel)}")
            .setItems(arrayOf("▶  Regarder", "Retirer de l'historique")) { _, which ->
                if (which == 0) {
                    play(channel)
                } else {
                    repo.store.recents = repo.store.recents.filterNot { it == channel.id }
                    android.widget.Toast.makeText(
                        this,
                        "Chaîne retirée de l'historique",
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                    refreshGroups()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showChannelOptions(channel: Channel) {
        ChannelOptions.show(
            activity = this,
            repo = repo,
            channel = channel,
            onWatch = { play(channel) },
            onChanged = { refreshGroups() }
        )
    }

    private fun onDataReady() {
        // Le panneau Téléchargements ne dépend pas des chaînes : il ne doit
        // pas être recouvert par le message « aucune source ».
        if (downloadsTab) return
        if (!repo.hasChannels) {
            binding.emptyPane.visibility = View.VISIBLE
            binding.groupPane.visibility = View.VISIBLE
            binding.listTitle.visibility = View.VISIBLE
            val hasSource = repo.store.hasSource
            binding.emptyTitle.text =
                if (hasSource) "Impossible de charger la playlist" else getString(R.string.no_source_title)
            binding.emptyText.text =
                if (hasSource) (repo.lastError ?: getString(R.string.no_source_text))
                else getString(R.string.no_source_text)
            binding.emptyAction.visibility = View.VISIBLE
            binding.emptyAction.text =
                if (hasSource) getString(R.string.settings_title) else getString(R.string.configure)
            return
        }
        binding.emptyPane.visibility = View.GONE
        refreshGroups()
        if (repo.hasChannels) {
            // Données arrivées sur l'onglet TV : les bouquets doivent être
            // navigables immédiatement, sans attendre que l'utilisateur presse
            // à gauche depuis la liste des chaînes.
            binding.groupList.post {
                val focus = currentFocus
                val canMove = focus == null || focus === binding.emptyAction ||
                    focus.parent === binding.rail
                if (canMove && binding.groupPane.visibility == View.VISIBLE &&
                    (binding.groupList.adapter?.itemCount ?: 0) > 0
                ) {
                    binding.groupList.requestFocus()
                }
            }
        }
    }

    /**
     * Une notification d'adaptateur reçue pendant un passage de layout (ou un
     * défilement) fait planter l'application : « Cannot call this method while
     * RecyclerView is computing a layout or scrolling ». La mise à jour attend
     * alors la fin du passage au lieu de toucher la liste au mauvais moment.
     */
    private fun updateList(rv: RecyclerView, block: () -> Unit) {
        if (isFinishing || isDestroyed) return
        if (rv.isComputingLayout || rv.scrollState != RecyclerView.SCROLL_STATE_IDLE) {
            rv.post { if (!isFinishing && !isDestroyed) block() }
        } else {
            block()
        }
    }

    private fun refreshGroups(
        visible: List<Channel> = repo.visibleChannels(),
        groups: List<GroupItem> = repo.groups(visible)
    ) {
        if (isFinishing || isDestroyed) return
        val tGroups = System.currentTimeMillis()
        channelAdapter.showLogos = repo.store.showLogos
        channelAdapter.bigText = repo.store.bigText
        if (groups.none { it.key == currentGroupKey }) {
            currentGroupKey = groups.firstOrNull()?.key ?: "all"
        }
        updateList(binding.groupList) { groupAdapter.submit(groups, currentGroupKey) }
        TimingLog.log(
            "menuTV: catégories soumises en ${System.currentTimeMillis() - tGroups} ms " +
                "(${visible.size} chaînes, ${groups.size} catégories)"
        )
        // Le rafraîchissement périodique ne rouvre pas une colonne repliée.
        applyPaneLevel()
        binding.groupCount.text =
            "${groups.count { it.key.startsWith("g:") }} catégories · ${visible.size} chaînes"
        // Choix de la source : toujours visible en haut des catégories, même
        // avec un seul abonnement, sinon on ne trouve pas où changer d'IPTV.
        val activePlaylist = repo.store.activePlaylist
        binding.sourceChip.visibility = View.VISIBLE
        // Le sélecteur reprend la disposition de la capture : pastille verte,
        // nom de l'IPTV, badge du type de source et chevron. Le nom garde la
        // place restante et se coupe en fin de ligne si besoin.
        if (activePlaylist == null) {
            binding.sourceDot.visibility = View.GONE
            binding.sourceType.visibility = View.GONE
            binding.sourceName.text = "＋ Ajouter une source IPTV"
            binding.sourceChip.contentDescription = "Ajouter une source IPTV"
        } else {
            binding.sourceDot.visibility = View.VISIBLE
            binding.sourceType.visibility = View.VISIBLE
            binding.sourceName.text = activePlaylist.displayName()
            // Badge du type de source : abréviation + couleur selon le type
            // (STK = or, XTR = vert, M3U = bleu), façon Nexora.
            val (badgeLabel, badgeColor) = when (activePlaylist.mode) {
                Store.MODE_STALKER -> "STK" to R.color.source_stalker
                Store.MODE_XTREAM -> "XTR" to R.color.source_xtream
                else -> "M3U" to R.color.source_m3u
            }
            binding.sourceType.text = badgeLabel
            binding.sourceType.setTextColor(getColor(badgeColor))
            // Fond du badge à 20 % de la couleur du type (contraste Nexora).
            val base = getColor(badgeColor)
            val badgeBg = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 6f * resources.displayMetrics.density
                setColor((0x33 shl 24) or (base and 0x00FFFFFF))
                setStroke((1f * resources.displayMetrics.density).toInt(), base)
            }
            binding.sourceType.background = badgeBg
            binding.sourceChip.contentDescription =
                "Source IPTV : ${activePlaylist.displayName()}, ${sourceTypeLabel(activePlaylist)}"
        }
        binding.listTitle.text = groups.firstOrNull { it.key == currentGroupKey }?.title
            ?.let { groupName(it) }
            ?: getString(R.string.live_title)
        refreshChannelRows(visible, groups)
    }

    private fun refreshChannelRows(
        visible: List<Channel> = repo.visibleChannels(),
        groups: List<GroupItem> = repo.groups(visible),
        collapsePane: Boolean = false
    ) {
        val tList = System.currentTimeMillis()
        val key = currentGroupKey
        val group = groups.firstOrNull { it.key == key }
        if (group != null) binding.listTitle.text = groupName(group.title)
        // Le filtre et le tri de la catégorie se font hors du fil principal :
        // sur une playlist de plusieurs milliers de chaînes, ils figeaient le
        // menu au moment du clic sur un bouquet.
        listLoadJob?.cancel()
        listLoadJob = lifecycleScope.launch {
            val list = withContext(Dispatchers.Default) { repo.channelsFor(key, visible) }
            if (!isActive || isFinishing || isDestroyed || key != currentGroupKey) return@launch
            baseList = list
            // La clé suit la liste : play() ne mélange jamais les deux.
            baseListKey = key
            TimingLog.log(
                "menuTV: chaînes du bouquet en ${System.currentTimeMillis() - tList} ms (${list.size})"
            )
            if (searchActive) {
                applySearch(binding.searchInput.text?.toString().orEmpty(), collapsePane)
            } else {
                updateRows(list, collapsePane)
            }
        }
    }

    private fun updateRows(list: List<Channel>, collapsePane: Boolean = false) {
        rowRefreshJob?.cancel()
        val trace = bouquetTrace
        rowRefreshJob = lifecycleScope.launch {
            val noProgram = getString(R.string.no_channels_filter)
            val noProgramLabel = getString(R.string.no_program)
            // Instantané pris sur le fil principal : le calcul en arrière-plan
            // ne lit jamais les vues ni l'adaptateur pendant qu'ils changent.
            val snapshot = channelAdapter.snapshot()
            val styleKey = channelAdapter.styleKeyValue
            val prepared = withContext(Dispatchers.Default) {
                val tRows = System.currentTimeMillis()
                val rows = list.map { channel ->
                    val (now, next) = repo.nowNext(channel)
                    val locked = repo.isLocked(channel)
                    val info = when {
                        locked -> "🔒 Chaîne verrouillée"
                        now != null -> "EN COURS · ${formatTime(now.start)} - " +
                            "${formatTime(now.stop)}  ${now.title}"
                        next != null -> "À VENIR · ${formatTime(next.start)}  ${next.title}"
                        else -> noProgramLabel
                    }
                    val nextInfo = if (now != null && next != null) {
                        "À SUIVRE · ${formatTime(next.start)} - ${formatTime(next.stop)}  ${next.title}"
                    } else {
                        ""
                    }
                    ChannelRow(
                        channel,
                        info,
                        repo.isFavorite(channel.id),
                        repo.displayName(channel),
                        next = nextInfo
                    )
                }
                val tRowsDone = System.currentTimeMillis()
                // Le diff sur une grosse playlist prend plusieurs secondes : il
                // tourne ici, hors du fil principal, sinon le menu TV se fige.
                val plan = ChannelAdapter.plan(snapshot, rows, styleKey)
                val tPlan = System.currentTimeMillis()
                PreparedRows(rows, plan, tRowsDone - tRows, tPlan - tRowsDone)
            }
            if (!isActive || isFinishing || isDestroyed) return@launch
            val rows = prepared.rows
            val tApply = System.currentTimeMillis()
            updateList(binding.channelList) { channelAdapter.apply(prepared.plan) }
            val applyMs = System.currentTimeMillis() - tApply
            TimingLog.log(
                "menuTV: ${rows.size} rangées · programmes=${prepared.buildMs} ms · " +
                    "diff=${prepared.diffMs} ms · application=$applyMs ms"
            )
            trace?.mark("liste des chaînes mise à jour (${rows.size})")
            binding.liveEyebrow.text = if (searchActive) "● Recherche" else "● En direct"
            binding.listHeaderDate.text = listHeaderDate()
            binding.listHeaderCount.text = "${rows.size} ch."
            preview.ensure(list.firstOrNull())
            if (rows.isEmpty()) {
                binding.emptyPane.visibility = View.VISIBLE
                binding.emptyTitle.text = noProgram
                binding.emptyText.text = ""
                binding.emptyAction.visibility =
                    if (repo.hasChannels) View.GONE else View.VISIBLE
            } else {
                binding.emptyPane.visibility = View.GONE
            }
            // Effondrement du menu des bouquets : fait dans le même passage de
            // layout que la mise à jour de la liste, pour n'avoir qu'un seul
            // recalcul (et pas un gel de plusieurs secondes sur les box TV).
            if (collapsePane) {
                val tCollapse = System.currentTimeMillis()
                binding.channelList.requestFocus()
                setPaneLevel(2)
                TimingLog.log("menuTV: repli du menu en ${System.currentTimeMillis() - tCollapse} ms")
            }
            reportFirstFrame(trace, rows.size)
        }
    }

    /** En-tête de la liste des chaînes : « Lun. 7 déc. · 06:28 ». */
    private fun listHeaderDate(): String {
        val day = java.text.SimpleDateFormat("EEE d MMM", java.util.Locale.FRENCH)
            .format(java.util.Date())
        val label = day.replaceFirstChar { it.uppercase(java.util.Locale.FRENCH) }
        return "$label · ${formatClock(System.currentTimeMillis())}"
    }

    /** Rangées préparées hors fil principal, avec le temps de chaque étape. */
    private class PreparedRows(
        val rows: List<ChannelRow>,
        val plan: ChannelAdapter.Plan,
        val buildMs: Long,
        val diffMs: Long
    )

    /**
     * Termine la mesure du clic bouquet sur la première image réellement
     * dessinée, avec un repli si aucune nouvelle image n'est demandée (liste
     * identique) : la mesure ne reste jamais en suspens.
     */
    private fun reportFirstFrame(trace: BouquetTrace?, count: Int) {
        if (trace == null) return
        val observer = binding.channelList.viewTreeObserver
        lateinit var fallback: Runnable
        val listener = object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (observer.isAlive) observer.removeOnPreDrawListener(this)
                handler.removeCallbacks(fallback)
                if (bouquetTrace === trace) bouquetTrace = null
                trace.finish("première image des chaînes", count)
                return true
            }
        }
        fallback = Runnable {
            if (observer.isAlive) observer.removeOnPreDrawListener(listener)
            if (bouquetTrace === trace) bouquetTrace = null
            trace.finish("chaînes prêtes sans nouvelle image", count)
        }
        observer.addOnPreDrawListener(listener)
        handler.postDelayed(fallback, 2_000L)
    }

    /** « Sport FR (8) » → « Sport FR » : le compte est déjà dans l'en-tête. */
    private fun groupName(title: String): String =
        title.replace(GROUP_COUNT_REGEX, "")

    private fun applySearch(query: String, collapsePane: Boolean = false) {
        if (query.isBlank()) {
            updateRows(baseList, collapsePane)
            return
        }
        val results = if (repo.store.searchAllChannels) {
            repo.searchAll(query)
        } else {
            baseList.filter { repo.displayName(it).contains(query, ignoreCase = true) }
        }
        updateRows(results)
    }

    private fun showSearch() {
        startActivity(Intent(this, SearchActivity::class.java))
    }

    private fun hideSearch() {
        if (!searchActive) return
        searchActive = false
        binding.searchBox.visibility = View.GONE
        binding.listTitle.visibility = View.VISIBLE
        binding.searchInput.setText("")
    }

    private fun play(channel: Channel) {
        Parental.gate(this, repo, channel) {
            // Le plein écran prend le décodeur : l'aperçu est libéré d'abord.
            preview.stop()
            repo.addRecent(channel.id)
            // La liste affichée ne correspond au bouquet courant qu'une fois le
            // chargement terminé. Pendant ce chargement, baseList contient encore
            // les chaînes du bouquet précédent : s'en servir donnait au lecteur la
            // liste de l'ancien bouquet (mauvaise chaîne suivante, zap cassé).
            val listKey = if (baseListKey == currentGroupKey &&
                baseList.any { it.id == channel.id }
            ) {
                currentGroupKey
            } else if (channel.group.isNotBlank()) {
                "g:${channel.group}"
            } else {
                "all"
            }
            val intent = Intent(this, PlayerActivity::class.java)
                .putExtra(PlayerActivity.EXTRA_CHANNEL_ID, channel.id)
                .putExtra(PlayerActivity.EXTRA_LIST_KEY, listKey)
            startActivity(intent)
        }
    }

    private fun openVodDetail(item: VodItem) {
        startActivity(
            Intent(this, VodDetailActivity::class.java)
                .putExtra(VodDetailActivity.EXTRA_ITEM, item)
        )
    }

    /**
     * « Personnaliser les rails » : cocher les rangées visibles sur l'accueil.
     * Tout est coché par défaut ; un rail décoché reste enregistré par titre et
     * n'est plus republié, sans toucher aux autres.
     */

    /**
     * Classement du « Top 100 du moment » : la catégorie de classement du
     * portail (Top 100, Top Films…) quand elle existe dans le catalogue, sinon
     * tout le catalogue, par note décroissante puis par année récente.
     */

    /**
     * Rail « Top 100 du moment » d'un type de catalogue. Le classement se fait
     * sur place, à partir de l'aperçu déjà en mémoire : aucune requête réseau,
     * aucun état à tenir, et la rangée est prête au premier rendu.
     */

    /**
     * Rail d'un genre : films français du catalogue qui portent ce genre dans
     * leur nom ou leur catégorie, retirés au hasard toutes les 15 minutes.
     * Aucun film d'un autre genre ne complète la rangée. Si le catalogue en
     * cache ne donne pas assez de titres, les catégories du portail servent de
     * source de secours (voir [fillGenresFromPortal]).
     */

    /** Résultat du calcul des rails lourds, prêt à être publié. */

    /**
     * Calcule les rails « Top 100 » et par genre sur le catalogue en cache, hors
     * du fil principal. L'accueil garde l'aperçu en attendant, puis il est
     * republié une seule fois quand le calcul est prêt. Un nouveau calcul part
     * à chaque changement de catalogue ou de quart d'heure.
     */

    /**
     * Repli de secours des genres sur le portail. Il part dès qu'une rangée est
     * sous 20 films, sans attendre la fin du calcul des rails lourds. Il est
     * relancé tant qu'une rangée reste courte, dans la limite de
     * [PORTAL_FILL_TRIES] essais par source et par quart d'heure.
     */

    /**
     * Complète les rails de genre et ajoute une rangée par catégorie du portail.
     * Le portail nomme souvent ses catégories comme le genre (« Action »,
     * « Aventure ») alors que les titres, eux, ne portent ni le genre dans leur
     * nom ni dans leur catégorie enregistrée. Chaque catégorie est lue une fois,
     * puis sert d'abord aux genres fixes, ensuite aux rangées du portail.
     */

    /**
     * Vrai si la catégorie du portail nomme un vrai genre ([GENRE_WORDS]).
     * « 4K », « BOLLYWOOD », « |FR| AFRICAIN » ou une plateforme ne passent pas.
     */

    /** Nom de rail lisible : le compte du portail (« Action (120) ») est retiré. */

    /** Vrai si le repli sur le portail doit s'arrêter : source changée ou annulé. */

    // ---------- Rail « par catégorie » commun aux films et aux séries ----------

    /**
     * Un rail « par catégorie » : catégories du portail, catégorie choisie par
     * le profil (sinon rotation toutes les 15 min), 20 titres mélangés. Le même
     * code sert aux films et aux séries ; l'ancien rail reste affiché jusqu'à ce
     * que le nouveau soit prêt, pour qu'il ne disparaisse jamais pendant un
     * rechargement ou une erreur du portail.
     */

    private fun openVod(kind: String, category: String = "") {
        val intent = Intent(this, VodActivity::class.java)
            .putExtra(VodActivity.EXTRA_KIND, kind)
        // Catégorie du portail demandée : l'écran Films l'ouvre en arrivant,
        // dans l'ordre du portail.
        if (category.isNotBlank()) intent.putExtra(VodActivity.EXTRA_CATEGORY, category)
        startActivity(intent)
    }

    /** Films d'un genre : l'écran Films s'ouvre filtré sur ses mots-clés. */
    private fun openVodGenre(label: String, keywords: List<String>) {
        if (keywords.isEmpty()) {
            openVod(VodItem.KIND_MOVIE)
            return
        }
        startActivity(
            Intent(this, VodActivity::class.java)
                .putExtra(VodActivity.EXTRA_KIND, VodItem.KIND_MOVIE)
                .putExtra(VodActivity.EXTRA_GENRE, keywords.joinToString("|"))
                .putExtra(VodActivity.EXTRA_GENRE_LABEL, label)
        )
    }

    private fun openSettings() {
        startActivity(Intent(this, PreferencesActivity::class.java))
    }
}
