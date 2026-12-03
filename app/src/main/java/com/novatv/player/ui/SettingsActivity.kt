package com.novatv.player.ui

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.novatv.player.App
import com.novatv.player.R
import com.novatv.player.data.PlaylistConfig
import com.novatv.player.data.Repo
import com.novatv.player.data.Store
import com.novatv.player.databinding.ActivitySettingsBinding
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

        binding.modeGroup.setOnCheckedChangeListener { _, _ -> updateModeVisibility() }
        binding.btnSave.setOnClickListener { saveAndLoad() }
        binding.btnClear.setOnClickListener {
            repo.clearCache()
            binding.statusText.text = getString(R.string.cache_cleared)
        }
        binding.btnLocks.setOnClickListener {
            startActivity(Intent(this, LockPickerActivity::class.java))
        }
        binding.btnManagePlaylists.setOnClickListener {
            startActivity(Intent(this, PlaylistsActivity::class.java))
        }
        binding.btnRecordings.setOnClickListener {
            startActivity(Intent(this, RecordingsActivity::class.java))
        }
        binding.btnImageDiag.setOnClickListener {
            startActivity(ImageDiagActivity.intent(this))
        }
        binding.btnExportLog.setOnClickListener { exportLog() }
        binding.btnPaste.setOnClickListener { pasteFromClipboard() }
        binding.btnLocal.setOnClickListener {
            runCatching { pickPlaylist.launch(arrayOf("*/*")) }
                .onFailure { Toast.makeText(this, "Sélecteur indisponible", Toast.LENGTH_SHORT).show() }
        }

        binding.statusText.text =
            if (repo.hasChannels) "${repo.channelCount} chaînes en cache" else ""
        if (creatingNew) binding.playlistName.requestFocus() else binding.modeM3u.requestFocus()
    }

    /**
     * Écrit les mesures NovaTV-Timing dans Download, puis propose de les
     * partager : sans câble USB, ni Logcat Reader.
     */
    private fun exportLog() {
        binding.statusText.text = "Export du journal…"
        lifecycleScope.launch {
            val header = buildString {
                append(TimingLog.header(this@SettingsActivity, repo.channelCount)).append('\n')
                append("--- diagnostic soirée ---\n")
                append("sourceMode=${repo.store.sourceMode}\n")
                append("activePlaylist=${repo.store.activePlaylistId.ifBlank { "(aucune)" }}\n")
                append("playlists=${repo.store.playlists.size}\n")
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
                .setMessage("${export.displayPath}\n${export.lineCount} lignes de mesures.")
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

    private fun saveAndLoad() {
        if (busy) return
        val store = repo.store
        val xtream = binding.modeXtream.isChecked
        val stalker = binding.modeStalker.isChecked
        val name = binding.playlistName.text.toString().trim()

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
        if (binding.parentalEnabled.isChecked && pin.length < 4) {
            binding.statusText.text = getString(R.string.parental_pin_error)
            return
        }
        if (pin.isNotBlank() && (pin.length < 4 || pin.any { !it.isDigit() })) {
            binding.statusText.text = getString(R.string.parental_pin_error)
            return
        }
        store.parentalEnabled = binding.parentalEnabled.isChecked
        store.parentalPin = pin
        store.lockAdult = binding.lockAdult.isChecked
        store.hideAdult = binding.hideAdult.isChecked

        if (!store.hasSource) {
            binding.statusText.text = getString(R.string.source_incomplete)
            return
        }

        val saved: PlaylistConfig
        val addedPlaylist: Boolean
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
            store.playlists = store.playlists.map { if (it.id == editingId) updated else it }
            store.activatePlaylist(editingId)
            saved = updated
            addedPlaylist = false
            repo.resetMemory()
        }

        busy = true
        binding.btnSave.isEnabled = false
        lifecycleScope.launch {
            val result = repo.refresh(includeEpg = true) { status ->
                runOnUiThread { binding.statusText.text = status }
            }
            busy = false
            binding.btnSave.isEnabled = true
            result.onSuccess { count ->
                binding.statusText.text = "$count chaînes chargées"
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
            }
        }
    }
}
