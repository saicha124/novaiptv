package com.novatv.player.ui

import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.novatv.player.App
import com.novatv.player.R
import com.novatv.player.data.Backup
import com.novatv.player.data.Profiles
import com.novatv.player.data.Repo
import com.novatv.player.data.Store
import com.novatv.player.databinding.ActivityPreferencesBinding
import com.novatv.player.model.VodItem
import androidx.media3.exoplayer.offline.Download
import com.novatv.player.util.DecoderSelector
import com.novatv.player.util.Doh
import com.novatv.player.util.OfflineDownloads
import com.novatv.player.util.TimingLog
import com.novatv.player.util.Updater
import com.novatv.player.util.VodCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Réglages : sections titrées (Apparence, Lecture, Audio, EPG, IPTV…) et une
 * carte par réglage, avec la valeur courante en cyan à droite, comme l'écran
 * de réglages de référence : plus de menus imbriqués, tout est visible et
 * réglable sur la même page.
 */
@androidx.media3.common.util.UnstableApi
class PreferencesActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPreferencesBinding
    private val repo: Repo by lazy { (application as App).repo }

    /** Première carte focusable du dernier rendu (pour le focus d'entrée). */
    private var firstRow: View? = null

    private val createBackup = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch(Dispatchers.IO) {
            val result = Backup.export(this@PreferencesActivity, uri)
            withContext(Dispatchers.Main) {
                Toast.makeText(
                    this@PreferencesActivity,
                    if (result.isSuccess) "Sauvegarde créée" else "Erreur : ${result.exceptionOrNull()?.message}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private val openBackup = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        AlertDialog.Builder(this)
            .setTitle("Restaurer la sauvegarde ?")
            .setMessage("Les données actuelles seront remplacées par le contenu de l'archive.")
            .setPositiveButton("Restaurer") { _, _ ->
                lifecycleScope.launch(Dispatchers.IO) {
                    val result = Backup.import(this@PreferencesActivity, uri)
                    withContext(Dispatchers.Main) {
                        if (result.isSuccess) {
                            val last = Profiles.last(this@PreferencesActivity)
                            if (last.isNotBlank()) {
                                Store.currentProfile = last
                                repo.resetForProfile()
                            }
                            repo.resetMemory()
                            Toast.makeText(
                                this@PreferencesActivity,
                                "Restauration terminée",
                                Toast.LENGTH_LONG
                            ).show()
                            render()
                        } else {
                            Toast.makeText(
                                this@PreferencesActivity,
                                "Erreur : ${result.exceptionOrNull()?.message}",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPreferencesBinding.inflate(layoutInflater)
        setContentView(binding.root)
        render()
    }

    override fun onResume() {
        super.onResume()
        // Une IPTV ou un choix modifié depuis un autre écran se reflète ici.
        render(keepFocus = true)
    }

    // --------------------------------------------------------------- sections

    private fun render(focusIndex: Int = -1, keepFocus: Boolean = false) {
        val store = repo.store
        updateSummary()
        val container = binding.prefContainer
        val scroll = binding.prefScroll.scrollY
        val focusedIndex = if (keepFocus && focusIndex < 0) indexOfFocused() else -1
        container.removeAllViews()
        firstRow = null

        // ------------------------------------------------------------ IPTV
        section("📺", "Mes IPTV")
        valueRow(
            "📡",
            "Source active",
            store.activePlaylist?.displayName() ?: "Aucune",
            store.activePlaylist?.subtitle()
        ) {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        actionRow(
            "🗂",
            "Gérer mes IPTV",
            "Ajouter, modifier, mettre à jour ou supprimer un abonnement"
        ) {
            startActivity(Intent(this, PlaylistsActivity::class.java))
        }

        // ------------------------------------------------------- Apparence
        section("🎨", "Apparence")
        switchRow("🖼", "Logos des chaînes", "Afficher le logo à côté du nom", store.showLogos) {
            store.showLogos = it
        }
        switchRow("🔠", "Grand texte", "Agrandit les libellés de toute l'application", store.bigText) {
            store.bigText = it
        }
        switchRow("▦", "Chaînes en grille", "Vignettes au lieu de rangées dans l'onglet TV", store.channelGrid) {
            store.channelGrid = it
        }

        // -------------------------------------------------- Lecture vidéo
        section("▶️", "Lecture vidéo")
        val buffers = arrayOf("30 s", "60 s", "90 s", "120 s")
        valueRow("⏱", "Buffer anti-coupure", buffers[store.bufferLevel.coerceIn(0, 3)], "Retard avant la première image pour absorber les coupures") { index ->
            choose("Tampon anti-coupure", buffers, store.bufferLevel.coerceIn(0, 3)) { pick ->
                store.bufferLevel = pick
                toast("Appliqué à la prochaine lecture")
                render(index)
            }
        }
        actionRow("ℹ️", "Comprendre le tampon de sécurité", "Pourquoi l'écran affiche parfois un chargement") {
            AlertDialog.Builder(this)
                .setTitle("Tampon de sécurité")
                .setMessage(
                    "NovaTV laisse le lecteur constituer une avance (la réserve choisie : " +
                        "30, 60, 90 ou 120 s) avant de puiser dans le flux. Au démarrage, une " +
                        "barre de progression indique cette avance : la première image arrive " +
                        "dès que le seuil de départ est atteint, sans attendre toute la réserve.\n\n" +
                        "Si le réseau ralentit, la lecture est brièvement mise en pause le temps " +
                        "de reconstituer cette avance, plutôt que de figer l'image. La taille du " +
                        "tampon reste bornée par la mémoire de l'appareil."
                )
                .setPositiveButton("OK", null)
                .show()
        }
        valueRow("🎞", "Qualité vidéo", videoQualityLabel(store.videoQuality)) { index ->
            choose(
                "Qualité vidéo",
                arrayOf("Automatique", "1080p maximum", "720p maximum", "480p maximum"),
                store.videoQuality.coerceIn(0, 3)
            ) { pick ->
                store.videoQuality = pick
                toast("Appliqué à la prochaine lecture")
                render(index)
            }
        }
        valueRow(
            "📶",
            "Priorité de lecture",
            if (store.livePriority == "low") "Direct (faible latence)" else "Continuité (anti-coupure)"
        ) { index ->
            choose(
                "Priorité de lecture",
                arrayOf("Continuité (anti-coupure)", "Direct (faible latence)"),
                if (store.livePriority == "low") 1 else 0
            ) { pick ->
                store.livePriority = if (pick == 1) "low" else "stable"
                toast("Appliqué à la prochaine lecture")
                render(index)
            }
        }
        switchRow("🎬", "Auto frame rate", "Suit la fréquence d'images de la source", store.autoFrameRate) { on ->
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                toast("Changement de fréquence indisponible avant Android 11")
            } else {
                store.autoFrameRate = on
                toast("Appliqué à la lecture en cours et aux suivantes")
            }
        }
        val retards = com.novatv.player.data.START_RETARD_CHOICES
        val reserve = com.novatv.player.util.LiveDvr.ANTI_CUT_RESERVE_SEC
        valueRow(
            "🕒",
            "Retard accepté / Tampon de départ",
            retardLabel(store.startRetardSec),
            "Direct & VOD : jusqu'à 1 min 30 de retard pour absorber le bridage (18h–00h). " +
                "Réglable aussi chaîne par chaîne dans le lecteur."
        ) { index ->
            choose(
                "Retard accepté / Tampon de départ",
                retards.map { sec ->
                    when (sec) {
                        0 -> "Aucun (direct au bord, film immédiat)"
                        10 -> "10 s (+ $reserve s DVR = ${10 + reserve} s) · rapide"
                        20 -> "20 s (+ $reserve s DVR = ${20 + reserve} s) · équilibré"
                        30 -> "30 s (+ $reserve s DVR = ${30 + reserve} s) · conseillé le soir"
                        40 -> "40 s (+ $reserve s DVR = ${40 + reserve} s) · stable"
                        60 -> "1 min (+ $reserve s DVR = ${60 + reserve} s) · anti-coupure fort"
                        90 -> "1 min 30 (+ $reserve s DVR = ${90 + reserve} s) · ultra anti-coupure"
                        else -> "${sec} s"
                    }
                }.toTypedArray(),
                retards.indexOf(store.startRetardSec).coerceAtLeast(0)
            ) { pick ->
                store.startRetardSec = retards[pick]
                TimingLog.log("réglage: retard global = ${retards[pick]} s")
                toast(
                    if (retards[pick] <= 0) "Direct au bord à la prochaine lecture"
                    else "Retard de ${formatRetardShort(retards[pick])} (+ $reserve s DVR) enregistré"
                )
                render(index)
            }
        }
        switchRow(
            "🛡️",
            "Bouclier Anti-Bridage FAI (Algérie Télécom)",
            "DNS chiffré DoH IPv4 (1.1.1.1 / 8.8.8.8) + TCP Window Booster pour 18h–00h",
            store.antiBridageShield
        ) {
            store.antiBridageShield = it
            toast(if (it) "Bouclier Anti-Bridage activé" else "Bouclier Anti-Bridage désactivé")
        }
        switchRow(
            "🌙",
            "Mode soirée (0,94× à 0,60×)",
            "Ralentit un peu la vidéo pour remplir le tampon, sans déformer la voix",
            store.eveningMode
        ) {
            store.eveningMode = it
            toast(if (it) "Bouclier soirée actif à la prochaine lecture" else "Vitesse normale à la prochaine lecture")
        }
        switchRow("🔄", "Reconnexion automatique", "Relance le flux après une coupure", store.reconnectAuto) {
            store.reconnectAuto = it
        }
        valueRow("♻️", "Tentatives de reconnexion", reconnectLabel(store.reconnectAttempts)) { index ->
            val values = intArrayOf(0, 20, 10, 5, 3)
            choose(
                "Tentatives de reconnexion",
                arrayOf("Illimité (recommandé)", "20 tentatives", "10 tentatives", "5 tentatives", "3 tentatives"),
                values.indexOf(store.reconnectAttempts).coerceAtLeast(0)
            ) { pick ->
                store.reconnectAttempts = values[pick]
                render(index)
            }
        }
        valueRow("🧩", "Décodeur vidéo", DecoderSelector.label(store.videoDecoder)) { index ->
            decoderChoice("Décodeur vidéo", store.videoDecoder) {
                store.videoDecoder = it
                toast("Réglage appliqué à la prochaine lecture")
                render(index)
            }
        }
        switchRow(
            "💾",
            "Cache Popcorn (Films & Séries)",
            "Blocs de 2 Mo sur le disque : le film continue de se remplir pendant la lecture",
            store.vodCache
        ) {
            store.vodCache = it
            toast(if (it) "Les films seront mis en cache" else "Plus de cache disque pour les films")
        }
        actionRow(
            "🧹",
            "Vider le cache vidéo",
            "Taille actuelle : ${formatBytes(VodCache.size(this))} / 1,5 Go max"
        ) {
            VodCache.clear(this)
            toast("Cache vidéo vidé")
            render()
        }

        // ----------------------------------------------------------- Audio
        section("🔉", "Audio")
        switchRow("🔊", "Audio passthrough", "Envoie le flux non décodé à l'amplificateur", store.audioPassthrough) {
            store.audioPassthrough = it
            toast(if (it) "Passthrough : à la prochaine lecture" else "Décodage PCM : à la prochaine lecture")
        }
        switchRow("🎧", "Piste surround par défaut", "Choisit la piste 5.1 quand elle existe", store.selectSurround) {
            store.selectSurround = it
        }
        valueRow("🎚", "Décodeur audio", DecoderSelector.label(store.audioDecoder)) { index ->
            decoderChoice("Décodeur audio", store.audioDecoder) {
                store.audioDecoder = it
                toast("Réglage appliqué à la prochaine lecture")
                render(index)
            }
        }
        valueRow("⏭", "Saut avant / arrière", "${store.skipSec} s") { index ->
            input("Saut en secondes", store.skipSec.toString()) { value ->
                store.skipSec = value.toIntOrNull()?.coerceIn(3, 120) ?: store.skipSec
                render(index)
            }
        }

        // ------------------------------------------------------------- EPG
        section("📅", "Guide des programmes (EPG)")
        valueRow("🕒", "Intervalle de mise à jour", epgIntervalLabel(store.epgIntervalHrs)) { index ->
            choose(
                "Intervalle de mise à jour",
                arrayOf("Désactivé", "Toutes les 3 h", "Toutes les 6 h", "Toutes les 12 h", "Toutes les 24 h"),
                when (store.epgIntervalHrs) {
                    3 -> 1
                    6 -> 2
                    12 -> 3
                    24 -> 4
                    else -> 0
                }
            ) { pick ->
                store.epgIntervalHrs = when (pick) {
                    1 -> 3
                    2 -> 6
                    3 -> 12
                    4 -> 24
                    else -> 0
                }
                render(index)
            }
        }
        valueRow("🗓", "Jours passés conservés", "${store.epgDays} jour(s)") { index ->
            choose(
                "Jours passés conservés",
                arrayOf("1 jour", "3 jours", "7 jours", "14 jours"),
                when (store.epgDays) {
                    1 -> 0
                    7 -> 2
                    14 -> 3
                    else -> 1
                }
            ) { pick ->
                store.epgDays = intArrayOf(1, 3, 7, 14)[pick]
                render(index)
            }
        }
        switchRow("📝", "Mémoriser les descriptions", null, store.epgStoreDesc) {
            store.epgStoreDesc = it
        }
        switchRow("🚀", "Mise à jour au démarrage", null, store.epgOnStart) {
            store.epgOnStart = it
        }
        switchRow("🔀", "Mise à jour au changement d'IPTV", null, store.epgOnPlaylistChange) {
            store.epgOnPlaylistChange = it
        }
        actionRow("🔄", "Actualiser le guide maintenant", "Force la synchronisation des programmes") {
            updateEpg()
        }
        actionRow("🗑", "Vider le cache EPG", "Dépannage : guide manquant ou vide") {
            AlertDialog.Builder(this)
                .setTitle("Vider le guide EPG ?")
                .setMessage("Les programmes seront supprimés puis rechargés à la prochaine mise à jour.")
                .setPositiveButton("Vider") { _, _ ->
                    repo.clearEpg()
                    toast("Guide vidé")
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

        // --------------------------------------------------- Enregistrements
        section("⏺", "Enregistrements")
        actionRow("📁", "Dossier d'enregistrement", store.recordingsDir().absolutePath) {
            toast(store.recordingsDir().absolutePath)
        }
        valueRow("⏪", "Commencer avant (min)", "${store.recBeforeMin}") { index ->
            input("Minutes avant le début", store.recBeforeMin.toString()) { value ->
                store.recBeforeMin = value.toIntOrNull()?.coerceIn(0, 60) ?: store.recBeforeMin
                render(index)
            }
        }
        valueRow("⏩", "Terminer après (min)", "${store.recAfterMin}") { index ->
            input("Minutes après la fin", store.recAfterMin.toString()) { value ->
                store.recAfterMin = value.toIntOrNull()?.coerceIn(0, 120) ?: store.recAfterMin
                render(index)
            }
        }
        actionRow("🗓", "Enregistrements programmés", "Voir et modifier les programmations") {
            startActivity(Intent(this, SchedulesActivity::class.java))
        }
        actionRow("🎬", "Voir les enregistrements", "${store.recordings().size} fichier(s) enregistré(s)") {
            startActivity(Intent(this, RecordingsActivity::class.java))
        }

        // ---------------------------------------------------------- Rappels
        section("🔔", "Rappels")
        valueRow("⏰", "Prévenir avant", "${store.reminderLeadMin} min") { index ->
            input("Minutes avant le programme", store.reminderLeadMin.toString()) { value ->
                store.reminderLeadMin = value.toIntOrNull()?.coerceIn(1, 60) ?: store.reminderLeadMin
                render(index)
            }
        }
        valueRow("💬", "Durée du popup", "${store.reminderPopupSec} s") { index ->
            input("Durée du popup (secondes)", store.reminderPopupSec.toString()) { value ->
                store.reminderPopupSec = value.toIntOrNull()?.coerceIn(5, 120) ?: store.reminderPopupSec
                render(index)
            }
        }
        valueRow(
            "👆",
            "Action par défaut",
            if (store.reminderAction == "watch") "Regarder la chaîne" else "Notification"
        ) { index ->
            choose(
                "Action par défaut",
                arrayOf("Afficher une notification", "Regarder la chaîne"),
                if (store.reminderAction == "watch") 1 else 0
            ) { pick ->
                store.reminderAction = if (pick == 1) "watch" else "notify"
                render(index)
            }
        }
        switchRow("⏱", "Réveiller l'appareil", "Pour les rappels en veille", store.reminderWake) {
            store.reminderWake = it
        }
        actionRow("📋", "Voir mes rappels", "${store.reminders.size} rappel(s) programmé(s)") {
            startActivity(Intent(this, RemindersActivity::class.java))
        }

        // ------------------------------------------ Télécommande & contrôles
        section("🎮", "Télécommande & Contrôles")
        switchRow("↕", "Zapping avec haut / bas", "Change de chaîne pendant la lecture", store.zapUpDown) {
            store.zapUpDown = it
        }
        switchRow("☰", "Touche MENU", "Ouvre le guide TV", store.menuOpensGuide) {
            store.menuOpensGuide = it
        }
        switchRow("🔢", "Zapping numérique", "Saisie directe du numéro de chaîne", store.numericZap) {
            store.numericZap = it
        }
        switchRow("🔍", "Recherche dans toutes les chaînes", "Sinon, reste dans la catégorie affichée", store.searchAllChannels) {
            store.searchAllChannels = it
        }

        // ------------------------------------------------- Contrôle parental
        section("🔒", "Contrôle parental")
        switchRow("🙈", "Cacher le contenu adulte (+18)", "Masque chaînes, catégories, films et séries", store.hideAdult) {
            store.hideAdult = it
        }
        switchRow("🔐", "Verrouiller le contenu adulte", "Code PIN demandé à l'ouverture", store.lockAdult) {
            store.lockAdult = it
        }
        switchRow("🛡", "Contrôle parental", "Protège l'accès aux chaînes et catégories", store.parentalEnabled) { on ->
            if (on && store.parentalPin.isBlank()) {
                setPin { render() }
            } else {
                store.parentalEnabled = on
            }
        }
        actionRow(
            "🔑",
            "Code PIN",
            if (store.parentalPin.isBlank()) "Non défini" else "Défini (4 chiffres)"
        ) {
            setPin { render() }
        }
        actionRow("🗝", "Chaînes et catégories verrouillées", "Choisir ce qui demande le PIN") {
            startActivity(Intent(this, LockPickerActivity::class.java))
        }

        // ------------------------------------------------------------ Réseau
        section("🌐", "Réseau & DNS")
        switchRow(
            "🛰",
            "DNS chiffré (DoH)",
            "Contourne le blocage DNS du fournisseur ; repli automatique sur la box",
            store.dohEnabled
        ) { on ->
            store.dohEnabled = on
            if (on) Doh.clearCache()
            toast(if (on) "Résolution chiffrée via Cloudflare" else "DNS de la box")
        }

        // ------------------------------------------ Téléchargements hors-ligne
        section("⬇", "Téléchargements hors-ligne")
        switchRow(
            "📶",
            "Wi-Fi uniquement",
            "Aucun téléchargement lancé sur le réseau mobile",
            store.downloadWifiOnly
        ) { on ->
            store.downloadWifiOnly = on
            if (on && !OfflineDownloads.isOnWifi(this)) toast("Reprise au prochain réseau Wi-Fi")
        }
        switchRow(
            "🧹",
            "Supprimer après lecture",
            "Efface le fichier hors-ligne à la fin d'un film ou d'un épisode",
            store.vodDeleteAfterWatch
        ) { store.vodDeleteAfterWatch = it }
        actionRow(
            "💾",
            "Espace de stockage",
            "${formatBytes(OfflineDownloads.cacheSizeBytes(this))} utilisés · " +
                "${formatBytes(OfflineDownloads.freeSpaceBytes(this))} libres"
        ) { downloadStorage() }
        actionRow("📋", "File de téléchargements", downloadQueueSummary()) {
            downloadQueue()
        }

        // ----------------------------------------------------------- Système
        section("🧹", "Système")
        switchRow("⏭", "Épisode suivant automatique", "Enchaîne les épisodes d'une série", store.vodAutoplayNext) {
            store.vodAutoplayNext = it
        }
        actionRow("🗑", "Vider le cache", "Chaînes, guide et catalogue seront rechargés") {
            AlertDialog.Builder(this)
                .setTitle("Vider le cache ?")
                .setMessage("Les chaînes, le guide et le catalogue seront rechargés au prochain démarrage.")
                .setPositiveButton("Vider") { _, _ ->
                    repo.clearCache()
                    toast(getString(R.string.cache_cleared))
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

        // ----------------------------------------- Sauvegarde & application
        section("💾", "Sauvegarde & application")
        actionRow("📤", "Exporter la sauvegarde (ZIP)", "Playlists, réglages, favoris et guide") {
            runCatching { createBackup.launch("novatv_backup.zip") }
                .onFailure { toast("Sélecteur indisponible") }
        }
        actionRow("📥", "Importer une sauvegarde (ZIP)", "Restaure les données de l'archive") {
            runCatching {
                openBackup.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
            }.onFailure { toast("Sélecteur indisponible") }
        }
        valueRow("⬆️", "Vérifier les mises à jour", Updater.currentVersionName(this)) {
            updateMenu()
        }
        actionRow("ℹ️", "À propos de NovaTV", "Version, moteur IPTV et compatibilité") {
            aboutDialog()
        }

        val target = when {
            focusIndex in 0 until container.childCount -> container.getChildAt(focusIndex)
            focusedIndex in 0 until container.childCount -> container.getChildAt(focusedIndex)
            else -> firstRow
        }
        binding.prefScroll.post {
            binding.prefScroll.scrollTo(0, scroll)
            target?.requestFocus()
        }
    }

    /** Indice de la carte qui a le focus, pour le conserver après un rendu. */
    private fun indexOfFocused(): Int {
        val container = binding.prefContainer
        val focused = currentFocus ?: return -1
        var view: View? = focused
        while (view != null && view.parent !== container) {
            view = view.parent as? View
        }
        return if (view == null) -1 else container.indexOfChild(view)
    }

    private fun updateSummary() {
        val store = repo.store
        binding.prefSummary.text = buildString {
            append(store.activePlaylist?.displayName() ?: "Aucune IPTV")
            append(" · ${store.playlists.size} IPTV")
            if (repo.hasChannels) append(" · ${repo.channelCount} chaînes")
            if (store.epgIntervalHrs > 0) append(" · guide toutes les ${store.epgIntervalHrs} h")
        }
    }

    // ---------------------------------------------------------- constructeurs

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun formatRetardShort(sec: Int): String = when {
        sec <= 0 -> "0 s"
        sec == 60 -> "1 min"
        sec == 90 -> "1 min 30"
        sec > 60 -> "${sec / 60} min ${sec % 60}"
        else -> "$sec s"
    }

    /** Libellé court du retard de départ. */
    private fun retardLabel(sec: Int): String {
        val reserve = com.novatv.player.util.LiveDvr.ANTI_CUT_RESERVE_SEC
        return if (sec <= 0) "Aucun (direct au bord)"
        else "${formatRetardShort(sec)} (+ $reserve s DVR)"
    }

    private fun toast(message: String) =
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    private fun color(id: Int): Int = ContextCompat.getColor(this, id)

    /** Titre de section : emoji + libellé cyan, comme l'écran de référence. */
    private fun section(emoji: String, title: String) {
        val header = TextView(this).apply {
            text = "$emoji  $title"
            setTextColor(color(R.color.accent))
            textSize = 17f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(6), dp(22), 0, dp(10))
        }
        binding.prefContainer.addView(header)
    }

    private fun textLabel(label: String): TextView = TextView(this).apply {
        text = label
        setTextColor(color(R.color.text))
        textSize = 15.5f
    }

    private fun textSubtitle(subtitle: String): TextView = TextView(this).apply {
        text = subtitle
        setTextColor(color(R.color.textDim))
        textSize = 12f
        setPadding(0, dp(3), 0, 0)
        maxLines = 2
    }

    /**
     * Carte commune aux lignes de réglages : icône, libellé, sous-titre, valeur
     * éventuelle, puis la commande (interrupteur ou chevron).
     */
    private fun row(
        icon: String,
        label: String,
        subtitle: String?,
        value: String?,
        command: View
    ): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(58)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            isFocusable = true
            isFocusableInTouchMode = true
            isClickable = true
            setBackgroundResource(R.drawable.bg_settings_row_selector)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        if (icon.isNotBlank()) {
            card.addView(TextView(this).apply {
                text = icon
                textSize = 17f
                gravity = Gravity.CENTER
                setPadding(0, 0, dp(14), 0)
            })
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        texts.addView(textLabel(label))
        subtitle?.takeIf { it.isNotBlank() }?.let { texts.addView(textSubtitle(it)) }
        card.addView(texts)
        if (!value.isNullOrEmpty()) {
            card.addView(TextView(this).apply {
                text = value
                setTextColor(color(R.color.accent))
                textSize = 14f
                setTypeface(typeface, Typeface.BOLD)
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                maxLines = 2
                setPadding(dp(12), 0, 0, 0)
            })
        }
        card.addView(command)
        return card
    }

    /** Ligne avec une valeur à droite et un chevron : ouvre un choix. */
    private fun valueRow(
        icon: String,
        label: String,
        value: String,
        subtitle: String? = null,
        onClick: (Int) -> Unit
    ) {
        val index = binding.prefContainer.childCount
        val chevron = TextView(this).apply {
            text = "⌄"
            setTextColor(color(R.color.textFaint))
            textSize = 18f
            setPadding(dp(10), 0, 0, 0)
        }
        val card = row(icon, label, subtitle, value, chevron)
        card.setOnClickListener { onClick(index) }
        binding.prefContainer.addView(card)
        if (firstRow == null) firstRow = card
    }

    /** Ligne d'action : libellé, sous-titre et chevron vers un autre écran. */
    private fun actionRow(
        icon: String,
        label: String,
        subtitle: String? = null,
        onClick: () -> Unit
    ) {
        val chevron = TextView(this).apply {
            text = "›"
            setTextColor(color(R.color.textDim))
            textSize = 22f
            setPadding(dp(10), 0, 0, 0)
        }
        val card = row(icon, label, subtitle, null, chevron)
        card.setOnClickListener { onClick() }
        binding.prefContainer.addView(card)
        if (firstRow == null) firstRow = card
    }

    /** Ligne avec interrupteur : tout l'écart de la carte bascule le réglage. */
    private fun switchRow(
        icon: String,
        label: String,
        subtitle: String? = null,
        checked: Boolean,
        onChange: (Boolean) -> Unit
    ) {
        val index = binding.prefContainer.childCount
        val toggle = Switch(this).apply {
            isChecked = checked
            isClickable = false
            isFocusable = false
            isFocusableInTouchMode = false
            showText = false
            thumbTintList = ContextCompat.getColorStateList(this@PreferencesActivity, R.color.switch_thumb)
            trackTintList = ContextCompat.getColorStateList(this@PreferencesActivity, R.color.switch_track)
            layoutParams = LinearLayout.LayoutParams(dp(54), dp(32)).apply { marginStart = dp(14) }
        }
        val card = row(icon, label, subtitle, null, toggle)
        card.setOnClickListener {
            onChange(!checked)
            render(index)
        }
        binding.prefContainer.addView(card)
        if (firstRow == null) firstRow = card
    }

    // ------------------------------------------------------------- dialogues

    private fun choose(
        title: String,
        labels: Array<String>,
        selected: Int,
        onPick: (Int) -> Unit
    ) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setSingleChoiceItems(labels, selected) { dialog, which ->
                onPick(which)
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun input(title: String, initial: String, numeric: Boolean = true, onOk: (String) -> Unit) {
        val field = EditText(this).apply {
            setText(initial)
            inputType = if (numeric) InputType.TYPE_CLASS_NUMBER else InputType.TYPE_CLASS_TEXT
            setPadding(40, 24, 40, 24)
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(field)
            .setPositiveButton(android.R.string.ok) { _, _ -> onOk(field.text.toString().trim()) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun decoderChoice(title: String, current: String, onPick: (String) -> Unit) {
        val modes = arrayOf(
            DecoderSelector.MODE_AUTO,
            DecoderSelector.MODE_HARDWARE,
            DecoderSelector.MODE_SOFTWARE
        )
        choose(
            title,
            arrayOf("Automatique", "Matériel uniquement", "Logiciel uniquement"),
            modes.indexOf(current).coerceAtLeast(0)
        ) { onPick(modes[it]) }
    }

    // --------------------------------------------------------------- valeurs

    private fun videoQualityLabel(value: Int): String = when (value) {
        Store.QUALITY_1080P -> "1080p maximum"
        Store.QUALITY_720P -> "720p maximum"
        Store.QUALITY_480P -> "480p maximum"
        else -> "Automatique"
    }

    private fun reconnectLabel(attempts: Int): String =
        if (attempts <= 0) "Illimité" else "$attempts max"

    private fun epgIntervalLabel(hours: Int): String = when (hours) {
        3 -> "Toutes les 3 h"
        6 -> "Toutes les 6 h"
        12 -> "Toutes les 12 h"
        24 -> "Toutes les 24 h"
        else -> "Désactivé"
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1024L * 1024L * 1024L ->
            String.format(java.util.Locale.FRANCE, "%.1f Go", bytes / 1024.0 / 1024.0 / 1024.0)
        bytes >= 1024L * 1024L ->
            String.format(java.util.Locale.FRANCE, "%.0f Mo", bytes / 1024.0 / 1024.0)
        else -> "${bytes / 1024} Ko"
    }

    // ------------------------------------------------ téléchargements hors-ligne

    /**
     * Nom lisible d'un téléchargement : le titre du film, ou « Série · S1E2 »
     * pour un épisode. L'identifiant technique n'apparaît qu'en tout dernier
     * recours (titre inconnu).
     */
    private fun downloadName(download: Download): String {
        val contentId = download.request.id
        val items = OfflineDownloads.downloadedVodItemsAll(this)
        val own = items.firstOrNull { it.id == contentId }
        val seriesId = OfflineDownloads.seriesOf(this, contentId)
        val isSeries = seriesId.isNotBlank() || own?.kind == VodItem.KIND_SERIES
        if (isSeries) {
            val series = items.firstOrNull { it.id == seriesId } ?: own
            val episode = OfflineDownloads.episodeLabel(this, contentId)
            return listOf(series?.name.orEmpty(), episode)
                .filter { it.isNotBlank() }
                .joinToString(" · ")
                .ifBlank { contentId }
        }
        return own?.name.orEmpty().ifBlank { contentId }
    }

    private fun downloadBytes(download: Download): Long =
        if (download.contentLength > 0L) download.contentLength else download.getBytesDownloaded()

    private fun downloadStateLabel(download: Download): String {
        val pct = if (download.contentLength > 0L) {
            ((download.getBytesDownloaded() * 100) / download.contentLength).toInt().coerceIn(0, 100)
        } else 0
        return when (download.state) {
            Download.STATE_DOWNLOADING -> "en cours · $pct %"
            Download.STATE_QUEUED -> "en attente"
            Download.STATE_STOPPED -> "en pause · $pct %"
            Download.STATE_FAILED -> "échec"
            Download.STATE_COMPLETED -> "téléchargé"
            else -> "—"
        }
    }

    /** Résumé de la file : téléchargements en cours et en pause. */
    private fun downloadQueueSummary(): String {
        val queue = OfflineDownloads.downloadsByState(
            this,
            Download.STATE_DOWNLOADING,
            Download.STATE_QUEUED,
            Download.STATE_STOPPED,
            Download.STATE_FAILED
        )
        if (queue.isEmpty()) return "Aucun téléchargement en cours"
        val active = queue.count {
            it.state == Download.STATE_DOWNLOADING || it.state == Download.STATE_QUEUED
        }
        val paused = queue.size - active
        return listOf(
            if (active > 0) "$active en cours" else "",
            if (paused > 0) "$paused en pause" else ""
        ).filter { it.isNotBlank() }.joinToString(" · ")
    }

    /** File visible : choisir une ligne met le téléchargement en pause ou le reprend. */
    private fun downloadQueue() {
        val queue = OfflineDownloads.downloadsByState(
            this,
            Download.STATE_DOWNLOADING,
            Download.STATE_QUEUED,
            Download.STATE_STOPPED,
            Download.STATE_FAILED
        )
        if (queue.isEmpty()) {
            toast("Aucun téléchargement en cours")
            return
        }
        val labels = queue.map { download ->
            "${downloadName(download)} · ${downloadStateLabel(download)} · " +
                formatBytes(downloadBytes(download))
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("File de téléchargements")
            .setItems(labels) { _, which ->
                val download = queue[which]
                val running = download.state == Download.STATE_DOWNLOADING ||
                    download.state == Download.STATE_QUEUED
                if (running) {
                    OfflineDownloads.stop(this, download.request.id)
                    toast("Téléchargement mis en pause")
                } else {
                    OfflineDownloads.resume(this, download.request.id)
                    toast("Téléchargement repris")
                }
                render(keepFocus = true)
            }
            .setNegativeButton("Fermer", null)
            .show()
    }

    /** Espace disque : liste les téléchargements et permet d'en libérer. */
    private fun downloadStorage() {
        val downloads = OfflineDownloads.allDownloads(this)
            .sortedByDescending { downloadBytes(it) }
        if (downloads.isEmpty()) {
            toast("Aucun téléchargement")
            return
        }
        val labels = downloads.map { download ->
            "${downloadName(download)} · ${formatBytes(downloadBytes(download))} · " +
                downloadStateLabel(download)
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Espace de stockage")
            .setMessage(
                "${formatBytes(OfflineDownloads.cacheSizeBytes(this))} utilisés · " +
                    "${formatBytes(OfflineDownloads.freeSpaceBytes(this))} libres\n" +
                    "Choisissez un téléchargement pour le supprimer."
            )
            .setItems(labels) { _, which -> confirmRemoveDownload(downloads[which]) }
            .setNegativeButton("Fermer", null)
            .show()
    }

    private fun confirmRemoveDownload(download: Download) {
        val name = downloadName(download)
        AlertDialog.Builder(this)
            .setTitle("Supprimer le téléchargement")
            .setMessage("« $name » ne sera plus lisible hors-ligne.")
            .setPositiveButton("Supprimer") { _, _ ->
                OfflineDownloads.remove(this, download.request.id)
                toast("Téléchargement supprimé")
                render(keepFocus = true)
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    // --------------------------------------------------------------- actions

    private fun updateEpg() {
        lifecycleScope.launch {
            toast("Mise à jour du guide…")
            repo.refresh(includeEpg = true) { }
            toast("${repo.epg.size} sources EPG chargées")
            render()
        }
    }

    private fun setPin(onDone: (() -> Unit)? = null) {
        val store = repo.store
        input("Nouveau code PIN (4 chiffres)", store.parentalPin) { value ->
            if (value.length < 4 || value.any { !it.isDigit() }) {
                Toast.makeText(this, R.string.parental_pin_error, Toast.LENGTH_SHORT).show()
            } else {
                store.parentalPin = value
                store.parentalEnabled = true
                toast("Code PIN enregistré")
                onDone?.invoke()
            }
        }
    }

    private fun updateMenu() {
        lifecycleScope.launch {
            toast("Vérification des mises à jour…")
            val result = Updater.check(this@PreferencesActivity)
            result.onSuccess { info ->
                if (info == null) {
                    toast("NovaTV est à jour (${Updater.currentVersionName(this@PreferencesActivity)})")
                } else {
                    AlertDialog.Builder(this@PreferencesActivity)
                        .setTitle("Mise à jour ${info.versionName}")
                        .setMessage(
                            (if (info.changelog.isNotBlank()) info.changelog + "\n\n" else "") +
                                "Télécharger et installer maintenant ?"
                        )
                        .setPositiveButton("Mettre à jour") { _, _ ->
                            lifecycleScope.launch {
                                toast("Téléchargement…")
                                Updater.download(this@PreferencesActivity, info.apkUrl)
                                    .onSuccess { file -> Updater.install(this@PreferencesActivity, file) }
                                    .onFailure { error ->
                                        Toast.makeText(
                                            this@PreferencesActivity,
                                            "Erreur : ${error.message}",
                                            Toast.LENGTH_LONG
                                        ).show()
                                    }
                            }
                        }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                }
            }.onFailure { error ->
                Toast.makeText(
                    this@PreferencesActivity,
                    "Vérification impossible : ${error.message}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun aboutDialog() {
        val version = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull() ?: "2.1.0"
        val store = repo.store
        AlertDialog.Builder(this)
            .setTitle("NovaTV")
            .setMessage(
                "Version $version\n\n" +
                    "Lecteur IPTV pour Android TV : M3U, Xtream Codes et portails Stalker.\n" +
                    "Guide EPG, replay, VOD, multi-écrans, enregistrement, rappels et contrôle parental.\n\n" +
                    "${store.playlists.size} IPTV · ${repo.channelCount} chaînes · ${store.recordings().size} enregistrement(s)"
            )
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }
}
