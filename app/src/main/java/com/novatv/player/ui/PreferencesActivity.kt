package com.novatv.player.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.novatv.player.App
import com.novatv.player.R
import com.novatv.player.data.Backup
import com.novatv.player.data.Profiles
import com.novatv.player.data.Repo
import com.novatv.player.data.Store
import com.novatv.player.databinding.ActivityPreferencesBinding
import com.novatv.player.util.DecoderSelector
import com.novatv.player.util.Doh
import com.novatv.player.util.Updater
import com.novatv.player.util.VodCache
import kotlinx.coroutines.launch

/** Section Réglages : playlists, guide, apparence, lecture, télécommande, parental, autres. */
class PreferencesActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPreferencesBinding
    private val repo: Repo by lazy { (application as App).repo }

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

        binding.prefPlaylists.setOnClickListener {
            startActivity(Intent(this, PlaylistsActivity::class.java))
        }
        binding.prefSource.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        binding.prefEpg.setOnClickListener { epgMenu() }
        binding.prefAppearance.setOnClickListener { appearanceMenu() }
        binding.prefPlayback.setOnClickListener { playbackMenu() }
        binding.prefRemote.setOnClickListener { remoteMenu() }
        binding.prefParental.setOnClickListener { parentalMenu() }
        binding.prefRecordings.setOnClickListener { recordingMenu() }
        binding.prefSchedules.setOnClickListener {
            startActivity(Intent(this, SchedulesActivity::class.java))
        }
        binding.prefReminders.setOnClickListener { reminderMenu() }
        binding.prefOther.setOnClickListener { otherMenu() }
        binding.prefAbout.setOnClickListener { aboutDialog() }
        binding.prefBackup.setOnClickListener { backupMenu() }
        binding.prefUpdate.setOnClickListener { updateMenu() }

        binding.prefPlaylists.requestFocus()
    }

    override fun onResume() {
        super.onResume()
        val store = repo.store
        binding.prefSummary.text = buildString {
            append(store.activePlaylist?.displayName() ?: "Aucune playlist")
            append(" · ${store.playlists.size} playlist(s)")
            if (repo.hasChannels) append(" · ${repo.channelCount} chaînes")
            if (store.epgIntervalHrs > 0) append(" · guide toutes les ${store.epgIntervalHrs} h")
        }
    }

    // ------------------------------------------------------------- helpers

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

    private fun toggle(title: String, value: Boolean, onToggle: (Boolean) -> Unit) {
        val labels = arrayOf("Activé", "Désactivé")
        choose(title, labels, if (value) 0 else 1) { onToggle(it == 0) }
    }

    // ----------------------------------------------------------------- EPG

    private fun epgMenu() {
        val store = repo.store
        val labels = arrayOf(
            "Intervalle de mise à jour : ${store.epgIntervalHrs} h",
            "Jours passés conservés : ${store.epgDays}",
            "Descriptions : ${if (store.epgStoreDesc) "mémorisées" else "ignorées"}",
            "Mise à jour au démarrage : ${if (store.epgOnStart) "oui" else "non"}",
            "Mise à jour au changement de playlist : ${if (store.epgOnPlaylistChange) "oui" else "non"}",
            "Mettre à jour le guide maintenant",
            "Vider le guide EPG"
        )
        AlertDialog.Builder(this)
            .setTitle("Guide EPG")
            .setItems(labels) { _, which ->
                when (which) {
                    0 -> choose(
                        "Intervalle de mise à jour",
                        arrayOf("Désactivé", "Toutes les 3 h", "Toutes les 6 h", "Toutes les 12 h", "Toutes les 24 h"),
                        when (store.epgIntervalHrs) {
                            3 -> 1; 6 -> 2; 12 -> 3; 24 -> 4; else -> 0
                        }
                    ) { index ->
                        store.epgIntervalHrs = when (index) { 1 -> 3; 2 -> 6; 3 -> 12; 4 -> 24; else -> 0 }
                    }
                    1 -> choose(
                        "Jours passés conservés",
                        arrayOf("1 jour", "3 jours", "7 jours", "14 jours"),
                        when (store.epgDays) { 1 -> 0; 7 -> 2; 14 -> 3; else -> 1 }
                    ) { index -> store.epgDays = intArrayOf(1, 3, 7, 14)[index] }
                    2 -> toggle("Mémoriser les descriptions", store.epgStoreDesc) {
                        store.epgStoreDesc = it
                    }
                    3 -> toggle("Mise à jour au démarrage", store.epgOnStart) {
                        store.epgOnStart = it
                    }
                    4 -> toggle("Mise à jour au changement de playlist", store.epgOnPlaylistChange) {
                        store.epgOnPlaylistChange = it
                    }
                    5 -> updateEpg()
                    6 -> AlertDialog.Builder(this)
                        .setTitle("Vider le guide EPG ?")
                        .setMessage("Les programmes seront supprimés puis rechargés à la prochaine mise à jour.")
                        .setPositiveButton("Vider") { _, _ ->
                            repo.clearEpg()
                            Toast.makeText(this, "Guide vidé", Toast.LENGTH_SHORT).show()
                        }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun updateEpg() {
        lifecycleScope.launch {
            Toast.makeText(this@PreferencesActivity, "Mise à jour du guide…", Toast.LENGTH_SHORT).show()
            repo.refresh(includeEpg = true) { }
            Toast.makeText(
                this@PreferencesActivity,
                "${repo.epg.size} sources EPG chargées",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    // ------------------------------------------------------------ apparence

    private fun appearanceMenu() {
        val store = repo.store
        choose(
            "Apparence",
            arrayOf(
                "Logos des chaînes : ${if (store.showLogos) "affichés" else "masqués"}",
                "Taille du texte : ${if (store.bigText) "grande" else "normale"}"
            ),
            0
        ) { which ->
            when (which) {
                0 -> store.showLogos = !store.showLogos
                else -> store.bigText = !store.bigText
            }
            Toast.makeText(this, "Apparence mise à jour", Toast.LENGTH_SHORT).show()
        }
    }

    // -------------------------------------------------------------- lecture

    private fun playbackMenu() {
        val store = repo.store
        val buffers = arrayOf("30 s", "60 s", "90 s", "120 s")
        choose(
            "Lecture",
            arrayOf(
                "Tampon anti-coupure : ${buffers[store.bufferLevel.coerceIn(0, 3)]}",
                "Priorité : ${if (store.livePriority == "low") "Direct (faible latence)" else "Continuité (anti-coupure)"}",
                "Fréquence d'images auto : ${frameRateState()}",
                "Qualité vidéo : ${videoQualityLabel(store.videoQuality)}",
                "Qualité du multi-écrans : ${multiQualityLabel(store.multiQuality)}",
                "Mode soirée (0,90×) : ${if (store.eveningMode) "oui" else "non"}",
                "Reconnexion auto : ${if (store.reconnectAuto) "oui" else "non"}",
                "Tentatives de reconnexion : ${reconnectLabel(store.reconnectAttempts)}",
                "Piste surround par défaut : ${if (store.selectSurround) "oui" else "non"}",
                "Passthrough audio : ${if (store.audioPassthrough) "oui" else "non"}",
                "Lecteur externe par défaut : ${if (store.externalPlayer) "oui" else "non"}",
                "Saut avant/arrière : ${store.skipSec} s",
                "Décodeur vidéo : ${DecoderSelector.label(store.videoDecoder)}",
                "Décodeur audio : ${DecoderSelector.label(store.audioDecoder)}",
                "Mode appareil basse mémoire : ${if (store.lowEndMode) "oui" else "non"}",
                "Cache VOD (800 Mo) : ${if (store.vodCache) "oui" else "non"}",
                "Vider le cache VOD : ${formatBytes(VodCache.size(this))} utilisés"
            ),
            0
        ) { which ->
            when (which) {
                0 -> choose("Tampon anti-coupure", buffers, store.bufferLevel) {
                    store.bufferLevel = it
                    Toast.makeText(
                        this,
                        "Appliqué à la prochaine lecture",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                1 -> choose(
                    "Priorité de lecture",
                    arrayOf("Continuité (anti-coupure)", "Direct (faible latence)"),
                    if (store.livePriority == "low") 1 else 0
                ) { index ->
                    store.livePriority = if (index == 1) "low" else "stable"
                    Toast.makeText(this, "Appliqué à la prochaine lecture", Toast.LENGTH_SHORT).show()
                }
                2 -> {
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                        Toast.makeText(
                            this,
                            "Changement de fréquence indisponible avant Android 11",
                            Toast.LENGTH_LONG
                        ).show()
                    } else {
                        store.autoFrameRate = !store.autoFrameRate
                        Toast.makeText(
                            this,
                            "Appliqué à la lecture en cours et aux suivantes",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
                3 -> choose(
                    "Qualité vidéo",
                    arrayOf("Automatique", "1080p maximum", "720p maximum", "480p maximum"),
                    store.videoQuality
                ) { index ->
                    store.videoQuality = index
                    Toast.makeText(this, "Appliqué à la prochaine lecture", Toast.LENGTH_SHORT).show()
                }
                4 -> choose(
                    "Qualité du multi-écrans",
                    arrayOf(
                        "Automatique (720p dès 3 écrans)",
                        "1080p maximum",
                        "Qualité d'origine"
                    ),
                    store.multiQuality
                ) { index ->
                    store.multiQuality = index
                    Toast.makeText(
                        this,
                        "Appliqué au prochain multi-écrans",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                5 -> {
                    store.eveningMode = !store.eveningMode
                    Toast.makeText(
                        this,
                        if (store.eveningMode) "Mode soirée : 0,90× à la prochaine lecture"
                        else "Vitesse normale à la prochaine lecture",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                6 -> {
                    store.reconnectAuto = !store.reconnectAuto
                    Toast.makeText(
                        this,
                        if (store.reconnectAuto) "Les coupures seront relancées automatiquement"
                        else "Une coupure restera affichée à l'écran",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                7 -> choose(
                    "Tentatives de reconnexion",
                    arrayOf(
                        "Illimité (recommandé)",
                        "20 tentatives",
                        "10 tentatives",
                        "5 tentatives",
                        "3 tentatives"
                    ),
                    intArrayOf(0, 20, 10, 5, 3).indexOf(store.reconnectAttempts).coerceAtLeast(0)
                ) { index ->
                    store.reconnectAttempts = intArrayOf(0, 20, 10, 5, 3)[index]
                }
                8 -> store.selectSurround = !store.selectSurround
                9 -> {
                    store.audioPassthrough = !store.audioPassthrough
                    Toast.makeText(
                        this,
                        if (store.audioPassthrough) "Passthrough : à la prochaine lecture"
                        else "Décodage PCM : à la prochaine lecture",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                10 -> store.externalPlayer = !store.externalPlayer
                11 -> input("Saut en secondes", store.skipSec.toString()) { value ->
                    store.skipSec = value.toIntOrNull()?.coerceIn(3, 120) ?: store.skipSec
                }
                12 -> decoderChoice("Décodeur vidéo", store.videoDecoder) {
                    store.videoDecoder = it
                    Toast.makeText(this, "Réglage appliqué à la prochaine lecture", Toast.LENGTH_SHORT).show()
                }
                13 -> decoderChoice("Décodeur audio", store.audioDecoder) {
                    store.audioDecoder = it
                    Toast.makeText(this, "Réglage appliqué à la prochaine lecture", Toast.LENGTH_SHORT).show()
                }
                14 -> {
                    store.lowEndMode = !store.lowEndMode
                    Toast.makeText(
                        this,
                        if (store.lowEndMode) "Mode basse mémoire : tampon renforcé et 720p"
                        else "Mode normal",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                15 -> {
                    store.vodCache = !store.vodCache
                    Toast.makeText(
                        this,
                        if (store.vodCache) "Les films seront mis en cache (800 Mo)"
                        else "Plus de cache disque pour les films",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                16 -> {
                    VodCache.clear(this)
                    Toast.makeText(this, "Cache VOD vidé", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun videoQualityLabel(value: Int): String = when (value) {
        Store.QUALITY_1080P -> "1080p maximum"
        Store.QUALITY_720P -> "720p maximum"
        Store.QUALITY_480P -> "480p maximum"
        else -> "automatique"
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1024L * 1024L * 1024L ->
            String.format(java.util.Locale.FRANCE, "%.1f Go", bytes / 1024.0 / 1024.0 / 1024.0)
        bytes >= 1024L * 1024L ->
            String.format(java.util.Locale.FRANCE, "%.0f Mo", bytes / 1024.0 / 1024.0)
        else -> "${bytes / 1024} Ko"
    }

    private fun multiQualityLabel(value: Int): String = when (value) {
        Store.MULTI_QUALITY_1080P -> "1080p maximum"
        Store.MULTI_QUALITY_ORIGINAL -> "qualité d'origine"
        else -> "automatique"
    }

    private fun reconnectLabel(attempts: Int): String =
        if (attempts <= 0) "illimité" else "$attempts max"

    private fun frameRateState(): String = when {
        Build.VERSION.SDK_INT < Build.VERSION_CODES.R -> "indisponible (Android 11+)"
        repo.store.autoFrameRate -> "oui"
        else -> "non"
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

    // --------------------------------------------------------- télécommande

    private fun remoteMenu() {
        val store = repo.store
        choose(
            "Télécommande",
            arrayOf(
                "↑ / ↓ : changer de chaîne (${if (store.zapUpDown) "oui" else "non"})",
                "Touche MENU : guide TV (${if (store.menuOpensGuide) "oui" else "non"})",
                "Zapping numérique (${if (store.numericZap) "oui" else "non"})"
            ),
            0
        ) { which ->
            when (which) {
                0 -> store.zapUpDown = !store.zapUpDown
                1 -> store.menuOpensGuide = !store.menuOpensGuide
                else -> store.numericZap = !store.numericZap
            }
        }
    }

    // -------------------------------------------------------------- parental

    private fun parentalMenu() {
        val store = repo.store
        choose(
            "Contrôle parental",
            arrayOf(
                "Contrôle parental : ${if (store.parentalEnabled) "activé" else "désactivé"}",
                "Code PIN : ${if (store.parentalPin.isBlank()) "non défini" else "défini"}",
                "Verrouiller le contenu adulte : ${if (store.lockAdult) "oui" else "non"}",
                "Gérer les chaînes verrouillées"
            ),
            0
        ) { which ->
            when (which) {
                0 -> {
                    if (!store.parentalEnabled && store.parentalPin.isBlank()) {
                        setPin()
                    } else {
                        store.parentalEnabled = !store.parentalEnabled
                    }
                }
                1 -> setPin()
                2 -> store.lockAdult = !store.lockAdult
                else -> startActivity(Intent(this, LockPickerActivity::class.java))
            }
        }
    }

    private fun setPin() {
        val store = repo.store
        input("Nouveau code PIN (4 chiffres)", store.parentalPin) { value ->
            if (value.length < 4 || value.any { !it.isDigit() }) {
                Toast.makeText(this, R.string.parental_pin_error, Toast.LENGTH_SHORT).show()
            } else {
                store.parentalPin = value
                store.parentalEnabled = true
                Toast.makeText(this, "Code PIN enregistré", Toast.LENGTH_SHORT).show()
            }
        }
    }

    // -------------------------------------------------------- enregistrement

    private fun recordingMenu() {
        val store = repo.store
        choose(
            "Enregistrements",
            arrayOf(
                "Commencer avant le programme : ${store.recBeforeMin} min",
                "Arrêter après le programme : ${store.recAfterMin} min",
                "Dossier : ${store.recordingsDir().absolutePath}",
                "Voir les enregistrements"
            ),
            0
        ) { which ->
            when (which) {
                0 -> input("Minutes avant le début", store.recBeforeMin.toString()) { value ->
                    store.recBeforeMin = value.toIntOrNull()?.coerceIn(0, 60) ?: store.recBeforeMin
                }
                1 -> input("Minutes après la fin", store.recAfterMin.toString()) { value ->
                    store.recAfterMin = value.toIntOrNull()?.coerceIn(0, 120) ?: store.recAfterMin
                }
                2 -> Toast.makeText(this, store.recordingsDir().absolutePath, Toast.LENGTH_LONG).show()
                else -> startActivity(Intent(this, RecordingsActivity::class.java))
            }
        }
    }

    // -------------------------------------------------------------- rappels

    private fun reminderMenu() {
        val store = repo.store
        choose(
            "Rappels",
            arrayOf(
                "Prévenir avant : ${store.reminderLeadMin} min",
                "Durée du popup : ${store.reminderPopupSec} s",
                "Action par défaut : ${if (store.reminderAction == "watch") "regarder" else "notification"}",
                "Réveiller l'appareil : ${if (store.reminderWake) "oui" else "non"}",
                "Voir mes rappels"
            ),
            0
        ) { which ->
            when (which) {
                0 -> input("Minutes avant le programme", store.reminderLeadMin.toString()) { value ->
                    store.reminderLeadMin = value.toIntOrNull()?.coerceIn(1, 60) ?: store.reminderLeadMin
                }
                1 -> input("Durée du popup (secondes)", store.reminderPopupSec.toString()) { value ->
                    store.reminderPopupSec = value.toIntOrNull()?.coerceIn(5, 120) ?: store.reminderPopupSec
                }
                2 -> choose(
                    "Action par défaut",
                    arrayOf("Afficher une notification", "Regarder la chaîne"),
                    0
                ) { index -> store.reminderAction = if (index == 1) "watch" else "notify" }
                3 -> store.reminderWake = !store.reminderWake
                else -> startActivity(Intent(this, RemindersActivity::class.java))
            }
        }
    }

    // --------------------------------------------------------------- autres

    private fun otherMenu() {
        val store = repo.store
        choose(
            "Autres réglages",
            arrayOf(
                "Épisode suivant automatique : ${if (store.vodAutoplayNext) "oui" else "non"}",
                "Recherche dans toutes les chaînes : ${if (store.searchAllChannels) "oui" else "non"}",
                "DNS chiffré (DoH) : ${if (store.dohEnabled) "oui" else "non"}",
                "Mettre à jour toutes les playlists",
                "Vider le cache"
            ),
            0
        ) { which ->
            when (which) {
                0 -> store.vodAutoplayNext = !store.vodAutoplayNext
                2 -> {
                    store.dohEnabled = !store.dohEnabled
                    if (store.dohEnabled) Doh.clearCache()
                    Toast.makeText(
                        this,
                        if (store.dohEnabled) "Résolution chiffrée via Cloudflare ; repli automatique sur le DNS de la box"
                        else "DNS de la box",
                        Toast.LENGTH_LONG
                    ).show()
                }
                1 -> {
                    store.searchAllChannels = !store.searchAllChannels
                    Toast.makeText(
                        this,
                        if (store.searchAllChannels) "La recherche couvre toutes les chaînes"
                        else "La recherche reste dans le groupe affiché",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                3 -> lifecycleScope.launch {
                    repo.refresh(includeEpg = true) { }
                    Toast.makeText(
                        this@PreferencesActivity,
                        "${repo.channelCount} chaînes rechargées",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                else -> AlertDialog.Builder(this)
                    .setTitle("Vider le cache ?")
                    .setMessage("Les chaînes, le guide et le catalogue seront rechargés au prochain démarrage.")
                    .setPositiveButton("Vider") { _, _ ->
                        repo.clearCache()
                        Toast.makeText(this, R.string.cache_cleared, Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }
    }

    private fun backupMenu() {
        val labels = arrayOf(
            "Exporter la sauvegarde (ZIP)",
            "Importer une sauvegarde (ZIP)"
        )
        AlertDialog.Builder(this)
            .setTitle("Sauvegarde / Restauration")
            .setItems(labels) { _, which ->
                when (which) {
                    0 -> runCatching {
                        createBackup.launch("novatv_backup.zip")
                    }.onFailure {
                        Toast.makeText(this, "Sélecteur indisponible", Toast.LENGTH_SHORT).show()
                    }
                    else -> runCatching {
                        openBackup.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
                    }.onFailure {
                        Toast.makeText(this, "Sélecteur indisponible", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun updateMenu() {
        lifecycleScope.launch {
            Toast.makeText(this@PreferencesActivity, "Vérification des mises à jour…", Toast.LENGTH_SHORT).show()
            val result = Updater.check(this@PreferencesActivity)
            result.onSuccess { info ->
                if (info == null) {
                    Toast.makeText(
                        this@PreferencesActivity,
                        "NovaTV est à jour (${Updater.currentVersionName(this@PreferencesActivity)})",
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    AlertDialog.Builder(this@PreferencesActivity)
                        .setTitle("Mise à jour ${info.versionName}")
                        .setMessage(
                            (if (info.changelog.isNotBlank()) info.changelog + "\n\n" else "") +
                                "Télécharger et installer maintenant ?"
                        )
                        .setPositiveButton("Mettre à jour") { _, _ ->
                            lifecycleScope.launch {
                                Toast.makeText(
                                    this@PreferencesActivity,
                                    "Téléchargement…",
                                    Toast.LENGTH_SHORT
                                ).show()
                                val dl = Updater.download(this@PreferencesActivity, info.apkUrl)
                                dl.onSuccess { file ->
                                    Updater.install(this@PreferencesActivity, file)
                                }.onFailure { error ->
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
                    "${store.playlists.size} playlist(s) · ${repo.channelCount} chaînes · ${store.recordings().size} enregistrement(s)"
            )
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }
}
