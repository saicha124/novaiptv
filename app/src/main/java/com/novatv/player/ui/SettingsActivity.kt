package com.novatv.player.ui

import android.content.ClipboardManager
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.novatv.player.App
import com.novatv.player.R
import com.novatv.player.data.PlaylistConfig
import com.novatv.player.data.Repo
import com.novatv.player.data.Store
import com.novatv.player.databinding.ActivitySettingsBinding
import com.novatv.player.util.OfflineDownloads
import com.novatv.player.util.ProviderHealth
import com.novatv.player.util.TimingLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SettingsActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_NEW = "new_playlist"
        const val EXTRA_PLAYLIST_ID = "playlist_id"
    }

    private lateinit var binding: ActivitySettingsBinding
    private val repo: Repo by lazy { (application as App).repo }
    private var busy = false
    private var creatingNew = false
    private var editingId: String = ""

    private val pickPlaylist = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        runCatching {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }
        binding.playlistUrl.setText(uri.toString())
        binding.modeM3u.isChecked = true
        updateModeVisibility()
        Toast.makeText(this, "Playlist locale sélectionnée", Toast.LENGTH_SHORT).show()
    }

    private val pickEpg = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        runCatching {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }
        binding.epgUrl.setText(uri.toString())
        binding.xtreamEpgUrl.setText(uri.toString())
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        creatingNew = intent.getBooleanExtra(EXTRA_NEW, false)
        val store = repo.store
        editingId = if (creatingNew) "" else intent.getStringExtra(EXTRA_PLAYLIST_ID).orEmpty()
            .ifBlank { store.activePlaylistId }

        if (creatingNew) {
            binding.playlistName.setText("")
            binding.playlistUrl.setText("")
            binding.epgUrl.setText("")
            binding.xtreamHost.setText("")
            binding.xtreamUser.setText("")
            binding.xtreamPass.setText("")
            binding.xtreamEpgUrl.setText("")
            binding.stalkerUrl.setText("")
            binding.stalkerMac.setText(store.suggestedMac)
            binding.modeM3u.isChecked = true
        } else {
            val playlist = store.playlists.firstOrNull { it.id == editingId } ?: store.activePlaylist
            binding.playlistName.setText(playlist?.name.orEmpty())
            if (playlist != null) {
                binding.playlistUrl.setText(playlist.url)
                binding.epgUrl.setText(playlist.epgUrl)
                binding.xtreamHost.setText(playlist.host)
                binding.xtreamUser.setText(playlist.user)
                binding.xtreamPass.setText(playlist.pass)
                binding.xtreamEpgUrl.setText(playlist.epgUrl)
                binding.stalkerUrl.setText(playlist.stalkerUrl)
                binding.stalkerMac.setText(playlist.mac.ifBlank { store.suggestedMac })
                binding.modeXtream.isChecked = playlist.mode == Store.MODE_XTREAM
                binding.modeStalker.isChecked = playlist.mode == Store.MODE_STALKER
                binding.modeM3u.isChecked = playlist.mode == Store.MODE_M3U
            } else {
                binding.playlistUrl.setText(store.playlistUrl)
                binding.epgUrl.setText(store.epgUrl)
                binding.xtreamHost.setText(store.xtreamHost)
                binding.xtreamUser.setText(store.xtreamUser)
                binding.xtreamPass.setText(store.xtreamPass)
                binding.xtreamEpgUrl.setText(store.epgUrl)
                binding.stalkerUrl.setText(store.stalkerUrl)
                binding.stalkerMac.setText(store.stalkerMac.ifBlank { store.effectiveMac })
                binding.modeXtream.isChecked = store.sourceMode == Store.MODE_XTREAM
                binding.modeStalker.isChecked = store.sourceMode == Store.MODE_STALKER
                binding.modeM3u.isChecked = store.sourceMode == Store.MODE_M3U
            }
        }
        binding.stalkerMac.hint = store.suggestedMac
        updateModeVisibility()

        binding.parentalEnabled.isChecked = store.parentalEnabled
        binding.parentalPin.setText(store.parentalPin)
        binding.lockAdult.isChecked = store.lockAdult
        binding.hideAdult.isChecked = store.hideAdult
        binding.tvMiniPlayer.isChecked = store.tvMiniPlayer
        binding.tvMiniPlayer.setOnCheckedChangeListener { _, checked ->
            store.tvMiniPlayer = checked
        }
        binding.checkLowEnd.isChecked = store.lowEndMode
        binding.checkLowEnd.setOnCheckedChangeListener { _, checked ->
            store.lowEndMode = checked
        }
        binding.checkEco.isChecked = store.ecoMode
        binding.checkEco.setOnCheckedChangeListener { _, checked ->
            store.ecoMode = checked
        }
        binding.checkFailover.isChecked = store.autoFailover
        binding.checkFailover.setOnCheckedChangeListener { _, checked ->
            store.autoFailover = checked
        }
        updateDownloadPrefsLabels()

        binding.modeGroup.setOnCheckedChangeListener { _, _ -> updateModeVisibility() }
        binding.btnSave.setOnClickListener { saveAndLoad() }
        binding.btnCancel.setOnClickListener {
            if (busy) return@setOnClickListener
            finish()
        }
        binding.btnClear.setOnClickListener {
            repo.clearCache()
            binding.statusText.text = getString(R.string.cache_cleared)
            Toast.makeText(this, getString(R.string.cache_cleared), Toast.LENGTH_SHORT).show()
        }
        binding.btnLocks.setOnClickListener {
            startActivity(Intent(this, LockPickerActivity::class.java))
        }
        binding.btnManagePlaylists.setOnClickListener {
            startActivity(Intent(this, PlaylistsActivity::class.java))
        }
        binding.btnAddPlaylist.setOnClickListener {
            startActivity(
                Intent(this, SettingsActivity::class.java).putExtra(EXTRA_NEW, true)
            )
        }
        binding.btnUpdateAllPlaylists.setOnClickListener { updateAllPlaylists() }
        renderPlaylists()
        binding.btnRecordings.setOnClickListener {
            startActivity(Intent(this, RecordingsActivity::class.java))
        }
        binding.btnImageDiag.setOnClickListener {
            startActivity(ImageDiagActivity.intent(this))
        }
        binding.btnGenreDiag.setOnClickListener {
            startActivity(GenreDiagActivity.intent(this))
        }
        binding.btnExportLog.setOnClickListener { exportLog() }
        binding.btnHealth.setOnClickListener { showHealth() }
        binding.btnViewLog.setOnClickListener { showJournal() }
        binding.btnDownloadParallel.setOnClickListener {
            val next = if (store.downloadParallel >= 2) 1 else 2
            store.downloadParallel = next
            runCatching {
                OfflineDownloads.downloadManager(this).setMaxParallelDownloads(next)
            }
            updateDownloadPrefsLabels()
        }
        binding.btnDownloadStorage.setOnClickListener { chooseStorage() }
        binding.btnPaste.setOnClickListener { pasteFromClipboard() }
        binding.btnLocal.setOnClickListener {
            runCatching { pickPlaylist.launch(arrayOf("*/*")) }
                .onFailure { Toast.makeText(this, "Sélecteur indisponible", Toast.LENGTH_SHORT).show() }
        }

        binding.statusText.text =
            if (repo.hasChannels) "${repo.channelCount} chaînes en cache" else ""
        if (creatingNew) {
            binding.activeSourceText.text = "Nouvelle source IPTV"
            binding.activeSourceText.visibility = View.VISIBLE
            binding.playlistName.requestFocus()
        } else {
            val playlist = repo.store.playlists.firstOrNull { it.id == editingId }
            val label = playlist?.displayName().orEmpty().ifBlank { repo.store.activePlaylist?.displayName().orEmpty() }
            if (label.isNotBlank()) {
                binding.activeSourceText.text = "Modification de « $label »"
                binding.activeSourceText.visibility = View.VISIBLE
            }
            binding.modeM3u.requestFocus()
        }
    }

    /**
     * Écrit les mesures NovaTV-Timing dans Download, puis propose de les
     * partager : sans câble USB, ni Logcat Reader.
     */
    private fun updateDownloadPrefsLabels() {
        val store = repo.store
        binding.btnDownloadParallel.text =
            "Téléchargements simultanés : ${store.downloadParallel}"
        val external = OfflineDownloads.externalStorageAvailable(this)
        binding.btnDownloadStorage.text = when {
            store.downloadStorage == "external" && external ->
                "Téléchargements : clé USB / disque externe"
            store.downloadStorage == "external" ->
                "Téléchargements : support externe absent (interne utilisé)"
            else -> "Téléchargements : mémoire interne"
        }
    }

    /** Coupures par hôte et par heure, lues dans le journal de lecture. */
    private fun showHealth() {
        val report = ProviderHealth.analyze(TimingLog.read(this))
        AlertDialog.Builder(this)
            .setTitle("Santé du fournisseur")
            .setMessage(ProviderHealth.format(report))
            .setPositiveButton("Journal complet") { _, _ -> showJournal() }
            .setNeutralButton("Partager") { _, _ -> shareJournal() }
            .setNegativeButton("Fermer", null)
            .show()
    }

    /** Journal lisible et copiable sans passer par un fichier. */
    private fun showJournal() {
        val text = TimingLog.snapshot(this).takeLast(20_000)
        val view = TextView(this).apply {
            this.text = text.ifBlank { "(journal vide pour l'instant)" }
            setTextIsSelectable(true)
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setPadding(28, 12, 28, 12)
        }
        val scroll = ScrollView(this).apply { addView(view) }
        AlertDialog.Builder(this)
            .setTitle("Journal de lecture")
            .setView(scroll)
            .setPositiveButton("Copier") { _, _ ->
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("Journal NovaTV", text))
                Toast.makeText(this, "Journal copié", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("Partager") { _, _ -> shareJournal() }
            .setNegativeButton("Fermer", null)
            .show()
    }

    /** Export daté puis partage (mail, Drive, WhatsApp…). */
    private fun shareJournal() {
        lifecycleScope.launch {
            val export = withContext(Dispatchers.IO) {
                TimingLog.export(
                    this@SettingsActivity,
                    TimingLog.header(this@SettingsActivity, repo.channelCount)
                )
            }
            val share = TimingLog.shareIntent(export)
            if (share == null) {
                Toast.makeText(
                    this@SettingsActivity,
                    "Export impossible : utilisez « Afficher le journal » puis Copier",
                    Toast.LENGTH_LONG
                ).show()
            } else {
                runCatching { startActivity(share) }
            }
        }
    }

    /**
     * Support des téléchargements : mémoire interne ou clé USB. Le changement
     * n'est proposé que sans téléchargement, pour ne pas laisser de fichiers
     * orphelins sur l'ancien support.
     */
    private fun chooseStorage() {
        val external = OfflineDownloads.externalStorageAvailable(this)
        val current = repo.store.downloadStorage
        val labels = arrayOf(
            "Mémoire interne" + if (current == "internal") "  ✓" else "",
            (if (external) "Clé USB / disque externe" else "Aucun support externe détecté") +
                if (current == "external") "  ✓" else ""
        )
        AlertDialog.Builder(this)
            .setTitle("Support des téléchargements")
            .setItems(labels) { _, which ->
                if (which == 1 && !external) {
                    Toast.makeText(this, "Branchez une clé USB puis rouvrez ce menu", Toast.LENGTH_LONG)
                        .show()
                    return@setItems
                }
                if (OfflineDownloads.hasDownloads(this)) {
                    Toast.makeText(
                        this,
                        "Supprimez d'abord les téléchargements existants",
                        Toast.LENGTH_LONG
                    ).show()
                    return@setItems
                }
                repo.store.downloadStorage = if (which == 1) "external" else "internal"
                OfflineDownloads.releaseStorage()
                updateDownloadPrefsLabels()
                Toast.makeText(this, "Support enregistré", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    private fun exportLog() {
        // Android 8/9 : sans ce droit, Download public est refusé et l'export
        // semblait impossible. On le demande une fois, puis on relance.
        if (android.os.Build.VERSION.SDK_INT in 23..28 &&
            checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(
                arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE),
                11
            )
            binding.statusText.text = "Autorisez le stockage puis relancez l'export"
            return
        }
        binding.statusText.text = "Export du journal…"
        lifecycleScope.launch {
            val header = buildString {
                append(TimingLog.header(this@SettingsActivity, repo.channelCount)).append('\n')
                append("--- diagnostic soirée ---\n")
                append("sourceMode=${repo.store.sourceMode}\n")
                append("activePlaylist=${repo.store.activePlaylistId.ifBlank { "(aucune)" }}\n")
                append("playlists=${repo.store.playlists.size}\n")
                append("cacheDir=${Store.profileDir(this@SettingsActivity, Store.currentProfile).absolutePath}\n")
                append("cacheFiles=${Store.profileDir(this@SettingsActivity, Store.currentProfile).listFiles()?.map { it.name }?.sorted()?.joinToString(", ").orEmpty().ifBlank { "(aucun)" }}\n")
                append("lastError=${repo.lastError ?: "(aucune)"}\n")
                append("hasChannels=${repo.hasChannels} channelCount=${repo.channelCount}\n")
                append("hideAdult=${repo.store.hideAdult} lockAdult=${repo.store.lockAdult}\n")
                append("vodRecent=${repo.store.vodRecent.size} favorites=${repo.store.favoriteVod.size}\n")
            }
            val export = withContext(Dispatchers.IO) {
                TimingLog.export(this@SettingsActivity, header)
            }
            if (export.uri == null) {
                binding.statusText.text = "Export impossible : vérifie l'espace libre"
                return@launch
            }
            binding.statusText.text = "Journal enregistré : ${export.displayPath}"
            val share = TimingLog.shareIntent(export)
            AlertDialog.Builder(this@SettingsActivity)
                .setTitle("Journal enregistré")
                .setMessage(
                    "${export.displayPath}\n${export.lineCount} lignes de mesures.\n\n" +
                        "Copie automatique à jour : " +
                        TimingLog.journalLocation(this@SettingsActivity) +
                        "\n\nLe bouton « Afficher le journal » permet aussi de le lire " +
                        "et de le copier sans fichier."
                )
                .setPositiveButton("Partager") { _, _ ->
                    share?.let { runCatching { startActivity(it) } }
                }
                .setNeutralButton("Vider le journal") { _, _ ->
                    TimingLog.clear(this@SettingsActivity)
                    binding.statusText.text = "Journal vidé"
                }
                .setNegativeButton("Fermer", null)
                .show()
        }
    }

    private fun pasteFromClipboard() {
        val manager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = manager.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        if (text.isBlank()) {
            Toast.makeText(this, "Presse-papiers vide", Toast.LENGTH_SHORT).show()
        } else {
            binding.playlistUrl.setText(text.trim())
            binding.modeM3u.isChecked = true
            updateModeVisibility()
        }
    }

    private fun updateModeVisibility() {
        val xtream = binding.modeXtream.isChecked
        val stalker = binding.modeStalker.isChecked
        binding.m3uGroup.visibility = if (!xtream && !stalker) View.VISIBLE else View.GONE
        binding.xtreamGroup.visibility = if (xtream) View.VISIBLE else View.GONE
        binding.stalkerGroup.visibility = if (stalker) View.VISIBLE else View.GONE
    }

    /** Liste des IPTV enregistrées, avec leurs actions, sous la carte « Mes IPTV ». */
    private fun renderPlaylists() {
        val store = repo.store
        val container = binding.playlistManagerList
        container.removeAllViews()
        val playlists = store.playlists
        binding.playlistManagerEmpty.visibility = if (playlists.isEmpty()) View.VISIBLE else View.GONE
        binding.btnUpdateAllPlaylists.isEnabled = playlists.isNotEmpty() && !busy
        binding.btnAddPlaylist.isEnabled = !busy
        playlists.forEach { playlist ->
            container.addView(playlistRow(playlist, playlist.id == store.activePlaylistId))
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun playlistRow(playlist: PlaylistConfig, active: Boolean): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            ContextCompat.getDrawable(this@SettingsActivity, R.drawable.bg_panel)?.let { background = it }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }

        val title = TextView(this).apply {
            text = if (active) "${playlist.displayName()}   ·   active" else playlist.displayName()
            setTextColor(getColor(if (active) R.color.accent else R.color.text))
            textSize = 15f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        row.addView(title)

        // Ce que l'on modifie le plus souvent : l'utilisateur Xtream ou le MAC Stalker.
        val modeLabel = when (playlist.mode) {
            Store.MODE_XTREAM -> "Xtream"
            Store.MODE_STALKER -> "Stalker"
            else -> "M3U"
        }
        val account = when (playlist.mode) {
            Store.MODE_XTREAM -> "utilisateur ${playlist.user}"
            Store.MODE_STALKER ->
                "MAC ${playlist.mac.ifBlank { repo.store.suggestedMac }}"
            else -> playlist.hostLabel()
        }
        val host = playlist.hostLabel()
        val detail = TextView(this).apply {
            text = listOf(modeLabel, host, account)
                .filter { it.isNotBlank() }
                .joinToString(" · ")
            setTextColor(getColor(R.color.textDim))
            textSize = 12f
            setPadding(0, dp(2), 0, dp(8))
        }
        row.addView(detail)

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        actions.addView(
            rowButton("Modifier") {
                startActivity(
                    Intent(this, SettingsActivity::class.java)
                        .putExtra(EXTRA_NEW, false)
                        .putExtra(EXTRA_PLAYLIST_ID, playlist.id)
                )
            }
        )
        actions.addView(
            rowButton("Mettre à jour", marginStart = 8) { updatePlaylist(playlist.id) }
        )
        actions.addView(
            rowButton("Supprimer", marginStart = 8) { confirmDeletePlaylist(playlist.id) }
        )
        row.addView(actions)
        return row
    }

    private fun rowButton(label: String, marginStart: Int = 0, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(getColor(R.color.text))
            setPadding(dp(14), dp(8), dp(14), dp(8))
            ContextCompat.getDrawable(this@SettingsActivity, R.drawable.bg_button_selector)
                ?.let { background = it }
            isClickable = true
            isFocusable = true
            isEnabled = !busy
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { this.marginStart = dp(marginStart) }
            setOnClickListener { if (!busy) onClick() }
        }

    /**
     * Remet la source qui était active avant une mise à jour : sans cela, la
     * dernière IPTV parcourue restait active après « Mettre à jour tout » ou
     * après la mise à jour d'une IPTV qui n'était pas celle en cours.
     */
    private suspend fun restoreActivePlaylist(previousId: String) {
        if (previousId.isBlank()) return
        val store = repo.store
        if (store.activePlaylistId == previousId) return
        if (store.playlists.none { it.id == previousId }) return
        store.activatePlaylist(previousId)
        repo.resetMemory()
        withContext(Dispatchers.IO) { repo.loadFromCache() }
    }

    /** Active l'IPTV choisie puis recharge ses chaînes, son guide et son catalogue. */
    private fun updatePlaylist(id: String) {
        if (busy) return
        val store = repo.store
        val previousId = store.activePlaylistId
        val wasActive = id == store.activePlaylistId
        if (!wasActive) {
            store.activatePlaylist(id)
            repo.resetMemory()
        }
        editingId = id
        setBusy(true)
        binding.statusText.text = "Mise à jour de l'IPTV…"
        binding.statusText.setTextColor(getColor(R.color.textDim))
        lifecycleScope.launch {
            // Lecture disque du cache de la source hors du fil principal.
            if (!wasActive) withContext(Dispatchers.IO) { repo.loadFromCache() }
            val result = repo.refresh(includeEpg = store.epgOnPlaylistChange) { status ->
                runOnUiThread { binding.statusText.text = status }
            }
            if (!wasActive) restoreActivePlaylist(previousId)
            setBusy(false)
            renderPlaylists()
            refreshActiveSourceLabel()
            result.onSuccess { count ->
                binding.statusText.text = "$count chaînes chargées"
                Toast.makeText(this@SettingsActivity, "IPTV mise à jour", Toast.LENGTH_SHORT).show()
            }.onFailure {
                binding.statusText.text =
                    "Mise à jour impossible : ${repo.lastError ?: "erreur inconnue"}"
                binding.statusText.setTextColor(getColor(android.R.color.holo_red_light))
            }
        }
    }

    /** Met à jour toutes les IPTV, l'une après l'autre. */
    private fun updateAllPlaylists() {
        if (busy) return
        val store = repo.store
        val previousId = store.activePlaylistId
        val ids = store.playlists.map { it.id }
        if (ids.isEmpty()) return
        setBusy(true)
        binding.statusText.setTextColor(getColor(R.color.textDim))
        lifecycleScope.launch {
            var done = 0
            var failures = 0
            ids.forEach { id ->
                store.activatePlaylist(id)
                repo.resetMemory()
                withContext(Dispatchers.IO) { repo.loadFromCache() }
                binding.statusText.text = "Mise à jour ${done + 1}/${ids.size}…"
                val result = repo.refresh(includeEpg = store.epgOnPlaylistChange) { status ->
                    runOnUiThread { binding.statusText.text = status }
                }
                if (result.isFailure) failures++ else done++
            }
            // L'IPTV active avant la mise à jour reste active à la fin.
            restoreActivePlaylist(previousId)
            setBusy(false)
            renderPlaylists()
            refreshActiveSourceLabel()
            binding.statusText.text =
                if (failures == 0) "${ids.size} IPTV mises à jour"
                else "$done IPTV mises à jour · $failures en échec"
            Toast.makeText(
                this@SettingsActivity,
                binding.statusText.text,
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun confirmDeletePlaylist(id: String) {
        if (busy) return
        val playlist = repo.store.playlists.firstOrNull { it.id == id } ?: return
        AlertDialog.Builder(this)
            .setTitle("Supprimer « ${playlist.displayName()} » ?")
            .setMessage("Les chaînes, le guide et le catalogue en cache de cette IPTV seront supprimés.")
            .setPositiveButton(R.string.delete) { _, _ ->
                repo.store.deletePlaylist(id)
                repo.resetMemory()
                repo.loadFromCache()
                renderPlaylists()
                refreshActiveSourceLabel()
                Toast.makeText(
                    this,
                    "IPTV supprimée · active : ${repo.store.activePlaylist?.displayName() ?: "aucune"}",
                    Toast.LENGTH_LONG
                ).show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun refreshActiveSourceLabel() {
        val label = (
            repo.store.playlists.firstOrNull { it.id == editingId }?.displayName()
                ?: repo.store.activePlaylist?.displayName()
            ).orEmpty()
        binding.activeSourceText.text = when {
            creatingNew -> "Nouvelle source IPTV"
            label.isNotBlank() -> "Modification de « $label »"
            else -> ""
        }
        binding.activeSourceText.visibility =
            if (binding.activeSourceText.text.isBlank()) View.GONE else View.VISIBLE
    }

    private fun setBusy(busy: Boolean) {
        this.busy = busy
        binding.btnSave.isEnabled = !busy
        binding.btnCancel.isEnabled = !busy
        binding.btnClear.isEnabled = !busy
        binding.progress.visibility = if (busy) View.VISIBLE else View.GONE
        binding.playlistName.isEnabled = !busy
        binding.modeGroup.isEnabled = !busy
        binding.modeM3u.isEnabled = !busy
        binding.modeXtream.isEnabled = !busy
        binding.modeStalker.isEnabled = !busy
        binding.playlistUrl.isEnabled = !busy
        binding.epgUrl.isEnabled = !busy
        binding.xtreamHost.isEnabled = !busy
        binding.xtreamUser.isEnabled = !busy
        binding.xtreamPass.isEnabled = !busy
        binding.xtreamEpgUrl.isEnabled = !busy
        binding.stalkerUrl.isEnabled = !busy
        binding.stalkerMac.isEnabled = !busy
        binding.parentalEnabled.isEnabled = !busy
        binding.parentalPin.isEnabled = !busy
        binding.lockAdult.isEnabled = !busy
        binding.hideAdult.isEnabled = !busy
        binding.tvMiniPlayer.isEnabled = !busy
        // Les actions de la liste (modifier / mettre à jour / supprimer) suivent
        // le même état : rien ne peut être lancé pendant un chargement.
        renderPlaylists()
    }

    private fun validateInputs(xtream: Boolean, stalker: Boolean): Boolean {
        binding.playlistUrl.error = null
        binding.xtreamHost.error = null
        binding.xtreamUser.error = null
        binding.xtreamPass.error = null
        binding.stalkerUrl.error = null
        var ok = true
        if (xtream) {
            if (binding.xtreamHost.text.toString().trim().isBlank()) {
                binding.xtreamHost.error = "Serveur requis"
                binding.xtreamHost.requestFocus()
                ok = false
            }
            if (binding.xtreamUser.text.toString().trim().isBlank()) {
                binding.xtreamUser.error = "Utilisateur requis"
                if (ok) binding.xtreamUser.requestFocus()
                ok = false
            }
            if (binding.xtreamPass.text.toString().isBlank()) {
                binding.xtreamPass.error = "Mot de passe requis"
                if (ok) binding.xtreamPass.requestFocus()
                ok = false
            }
        } else if (stalker) {
            if (binding.stalkerUrl.text.toString().trim().isBlank()) {
                binding.stalkerUrl.error = "Adresse du portail requise"
                binding.stalkerUrl.requestFocus()
                ok = false
            }
        } else {
            if (binding.playlistUrl.text.toString().trim().isBlank()) {
                binding.playlistUrl.error = "URL de la playlist requise"
                binding.playlistUrl.requestFocus()
                ok = false
            }
        }
        val pin = binding.parentalPin.text.toString().trim()
        if (binding.parentalEnabled.isChecked && pin.length < 4) {
            binding.parentalPin.error = getString(R.string.parental_pin_error)
            binding.parentalPin.requestFocus()
            ok = false
        }
        if (pin.isNotBlank() && (pin.length < 4 || pin.any { !it.isDigit() })) {
            binding.parentalPin.error = getString(R.string.parental_pin_error)
            if (ok) binding.parentalPin.requestFocus()
            ok = false
        }
        if (!ok) {
            binding.statusText.text = getString(R.string.source_incomplete)
            binding.statusText.setTextColor(getColor(android.R.color.holo_red_light))
        }
        return ok
    }

    private fun saveAndLoad() {
        if (busy) return
        val store = repo.store
        val xtream = binding.modeXtream.isChecked
        val stalker = binding.modeStalker.isChecked
        val name = binding.playlistName.text.toString().trim()

        if (!validateInputs(xtream, stalker)) return

        store.sourceMode = when {
            xtream -> Store.MODE_XTREAM
            stalker -> Store.MODE_STALKER
            else -> Store.MODE_M3U
        }
        store.playlistUrl = binding.playlistUrl.text.toString().trim()
        if (xtream) {
            store.xtreamHost = binding.xtreamHost.text.toString().trim()
            store.xtreamUser = binding.xtreamUser.text.toString().trim()
            store.xtreamPass = binding.xtreamPass.text.toString()
            store.epgUrl = binding.xtreamEpgUrl.text.toString().trim()
        } else if (stalker) {
            store.stalkerUrl = binding.stalkerUrl.text.toString().trim()
            val mac = binding.stalkerMac.text.toString().trim()
            store.stalkerMac = mac.ifBlank { store.suggestedMac }
            store.epgUrl = ""
        } else {
            store.epgUrl = binding.epgUrl.text.toString().trim()
        }

        val pin = binding.parentalPin.text.toString().trim()
        store.parentalEnabled = binding.parentalEnabled.isChecked
        store.parentalPin = pin
        store.lockAdult = binding.lockAdult.isChecked
        store.hideAdult = binding.hideAdult.isChecked

        if (!store.hasSource) {
            binding.statusText.text = getString(R.string.source_incomplete)
            binding.statusText.setTextColor(getColor(android.R.color.holo_red_light))
            return
        }

        val saved: PlaylistConfig
        val addedPlaylist: Boolean
        // IPTV active avant l'édition : elle est remise en place à la fin quand
        // l'on a modifié une IPTV qui n'était pas celle en cours.
        var restoreId = ""
        if (creatingNew || editingId.isBlank()) {
            // Un serveur déjà enregistré est mis à jour sur place ; un serveur
            // différent devient une nouvelle playlist, sans écraser l'ancienne.
            val previousId = store.activePlaylistId
            val knownIds = store.playlists.map { it.id }.toSet()
            saved = store.saveCurrentSource(
                name.ifBlank { binding.playlistName.hint?.toString().orEmpty() }
            )
            addedPlaylist = saved.id !in knownIds
            if (saved.id != previousId) repo.resetMemory()
        } else {
            // Édition d'une IPTV existante : on met à jour ses identifiants
            // (URL, hôte, utilisateur, mot de passe, MAC, guide) sans créer
            // de doublon, puis on l'active pour la recharger.
            val updatedName = name.ifBlank {
                store.playlists.firstOrNull { it.id == editingId }?.name ?: "Playlist"
            }
            val updated = PlaylistConfig(
                id = editingId,
                name = updatedName,
                mode = store.sourceMode,
                url = store.playlistUrl,
                epgUrl = store.epgUrl,
                host = store.xtreamHost,
                user = store.xtreamUser,
                pass = store.xtreamPass,
                stalkerUrl = store.stalkerUrl,
                mac = store.stalkerMac
            )
            val previousId = store.activePlaylistId
            if (previousId.isNotBlank() && previousId != editingId) restoreId = previousId
            store.playlists = store.playlists.map { if (it.id == editingId) updated else it }
            store.activatePlaylist(editingId)
            saved = updated
            addedPlaylist = false
            repo.resetMemory()
        }

        setBusy(true)
        binding.statusText.text = "Enregistrement…"
        binding.statusText.setTextColor(getColor(R.color.textDim))
        lifecycleScope.launch {
            val result = repo.refresh(includeEpg = true) { status ->
                runOnUiThread { binding.statusText.text = status }
            }
            // La source active d'avant l'édition reprend sa place.
            restoreActivePlaylist(restoreId)
            setBusy(false)
            result.onSuccess { count ->
                binding.statusText.text = "$count chaînes chargées"
                Toast.makeText(
                    this@SettingsActivity,
                    "Réglages enregistrés",
                    Toast.LENGTH_SHORT
                ).show()
                if (addedPlaylist) {
                    Toast.makeText(
                        this@SettingsActivity,
                        "Nouvelle playlist « ${saved.displayName()} » · l'ancienne est conservée",
                        Toast.LENGTH_LONG
                    ).show()
                }
                finish()
            }.onFailure {
                binding.statusText.text =
                    "Erreur : ${repo.lastError ?: "chargement impossible"}"
                binding.statusText.setTextColor(getColor(android.R.color.holo_red_light))
                Toast.makeText(
                    this@SettingsActivity,
                    "Échec de l'enregistrement",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }
}
