package com.novatv.player.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.novatv.player.App
import com.novatv.player.R
import com.novatv.player.data.PlaylistIo
import com.novatv.player.data.Repo
import com.novatv.player.databinding.ActivityPlaylistsBinding
import com.novatv.player.remote.RemoteServer
import com.novatv.player.ui.adapter.Row
import com.novatv.player.ui.adapter.RowAdapter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Gestion des playlists (services) comme dans TiviMate. */
class PlaylistsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPlaylistsBinding
    private val repo: Repo by lazy { (application as App).repo }
    private lateinit var adapter: RowAdapter

    /** Export JSON complet vers un fichier choisi par l'utilisateur. */
    private val createJson = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri -> if (uri != null) writeExport(uri, json = true) }

    private val createTxt = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri -> if (uri != null) writeExport(uri, json = false) }

    private val openBackup = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> if (uri != null) importFrom(uri) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPlaylistsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        adapter = RowAdapter(
            onClick = { row -> activate(row.key) },
            onLongClick = { row -> edit(row.key) }
        )
        binding.playlistList.layoutManager = LinearLayoutManager(this)
        binding.playlistList.adapter = adapter

        binding.btnAdd.setOnClickListener {
            startActivity(
                Intent(this, SettingsActivity::class.java)
                    .putExtra(SettingsActivity.EXTRA_NEW, true)
            )
        }
        binding.btnUpdateAll.setOnClickListener { updateAll() }
        binding.btnBackup.setOnClickListener { backupMenu() }
        binding.btnRemote.setOnClickListener { toggleRemote() }
        binding.btnDone.setOnClickListener { finish() }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        val store = repo.store
        val activeId = store.activePlaylistId
        val rows = store.playlists.map { playlist ->
            val counts = if (playlist.id == activeId) repo.channelCount else 0
            Row(
                key = playlist.id,
                title = playlist.displayName(),
                subtitle = playlist.subtitle(),
                badge = when {
                    playlist.id == activeId -> "Active · $counts chaînes"
                    else -> ""
                }
            )
        }
        adapter.submit(rows)
        binding.emptyText.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
        if (rows.isNotEmpty()) binding.playlistList.requestFocus() else binding.btnAdd.requestFocus()
    }

    private fun activate(id: String) {
        if (id == repo.store.activePlaylistId) return
        repo.store.activatePlaylist(id)
        repo.resetMemory()
        refresh()
        val name = repo.store.activePlaylist?.displayName().orEmpty()
        Toast.makeText(this, "IPTV activée : $name", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            // Cache de la nouvelle source relu hors du fil principal : sur un
            // gros portail, cette lecture figeait la sélection plusieurs secondes.
            withContext(Dispatchers.IO) { repo.loadFromCache() }
            refresh()
            val failed = repo.refresh(includeEpg = repo.store.epgOnPlaylistChange) { status ->
                runOnUiThread { binding.emptyText.text = status }
            }.isFailure
            if (failed) {
                runOnUiThread {
                    Toast.makeText(
                        this@PlaylistsActivity,
                        "Mise à jour impossible : ${repo.lastError ?: "erreur inconnue"}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
            refresh()
        }
    }

    private fun edit(id: String) {
        val playlist = repo.store.playlists.firstOrNull { it.id == id } ?: return
        val size = repo.cacheSizeForPlaylist(id)
        val options = arrayOf(
            "Renommer",
            "Modifier les identifiants",
            "Mettre à jour cette IPTV",
            "Vider le cache (${formatBytes(size)})",
            "Supprimer"
        )
        AlertDialog.Builder(this)
            .setTitle(playlist.displayName())
            .setItems(options) { _, which ->
                when (which) {
                    0 -> rename(id)
                    1 -> editSource(id)
                    2 -> updateOne(id)
                    3 -> confirmClearCache(id)
                    else -> confirmDelete(id)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Ouvre les réglages sur cette IPTV (activation préalable). */
    private fun editSource(id: String) {
        if (id != repo.store.activePlaylistId) {
            repo.store.activatePlaylist(id)
            repo.resetMemory()
            repo.loadFromCache()
        }
        startActivity(
            Intent(this, SettingsActivity::class.java)
                .putExtra(SettingsActivity.EXTRA_NEW, false)
                .putExtra(SettingsActivity.EXTRA_PLAYLIST_ID, id)
        )
    }

    /** Met à jour une seule IPTV (activation + refresh). */
    private fun updateOne(id: String) {
        lifecycleScope.launch {
            if (id != repo.store.activePlaylistId) {
                repo.store.activatePlaylist(id)
                repo.resetMemory()
                repo.loadFromCache()
            }
            binding.emptyText.visibility = View.VISIBLE
            binding.emptyText.text = "Mise à jour de l'IPTV…"
            val failed = repo.refresh(includeEpg = repo.store.epgOnPlaylistChange) { status ->
                runOnUiThread { binding.emptyText.text = status }
            }.isFailure
            if (failed) {
                runOnUiThread {
                    Toast.makeText(
                        this@PlaylistsActivity,
                        "Mise à jour impossible : ${repo.lastError ?: "erreur inconnue"}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            } else {
                Toast.makeText(this@PlaylistsActivity, "IPTV mise à jour", Toast.LENGTH_SHORT).show()
            }
            refresh()
        }
    }

    private fun rename(id: String) {
        val playlist = repo.store.playlists.firstOrNull { it.id == id } ?: return
        val field = EditText(this).apply {
            setText(playlist.name)
            hint = "Nom de la playlist"
            inputType = InputType.TYPE_CLASS_TEXT
            setPadding(40, 24, 40, 24)
        }
        AlertDialog.Builder(this)
            .setTitle("Renommer la playlist")
            .setView(field)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                repo.store.renamePlaylist(id, field.text.toString().trim())
                refresh()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun confirmDelete(id: String) {
        AlertDialog.Builder(this)
            .setTitle("Supprimer cette playlist ?")
            .setMessage("Les chaînes, le guide et le catalogue en cache de cette playlist seront supprimés.")
            .setPositiveButton(R.string.delete) { _, _ ->
                repo.store.deletePlaylist(id)
                repo.resetMemory()
                repo.loadFromCache()
                refresh()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun confirmClearCache(id: String) {
        val name = repo.store.playlists.firstOrNull { it.id == id }?.displayName().orEmpty()
        AlertDialog.Builder(this)
            .setTitle("Vider le cache ?")
            .setMessage("Les chaînes, le guide et le catalogue en cache de « $name » seront supprimés (la playlist reste enregistrée).")
            .setPositiveButton("Vider") { _, _ ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) { repo.clearCacheForPlaylist(id) }
                    runOnUiThread {
                        Toast.makeText(this@PlaylistsActivity, "Cache vidé", Toast.LENGTH_SHORT).show()
                        refresh()
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1024L * 1024L * 1024L ->
            String.format(java.util.Locale.FRANCE, "%.1f Go", bytes / 1024.0 / 1024.0 / 1024.0)
        bytes >= 1024L * 1024L ->
            String.format(java.util.Locale.FRANCE, "%.0f Mo", bytes / 1024.0 / 1024.0)
        else -> "${bytes / 1024} Ko"
    }

    // -------------------------------------------------- sauvegarde / import

    private fun backupMenu() {
        val options = arrayOf(
            "Exporter en JSON (complet)",
            "Exporter en TXT (format TiviMateK)",
            "Importer un fichier (JSON ou TXT)"
        )
        AlertDialog.Builder(this)
            .setTitle("Playlists")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> createJson.launch("novatv-playlists.json")
                    1 -> createTxt.launch("novatv-playlists.txt")
                    else -> openBackup.launch(arrayOf("*/*"))
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun writeExport(uri: Uri, json: Boolean) {
        val text = if (json) PlaylistIo.json(repo.store) else PlaylistIo.txt(repo.store)
        runCatching {
            contentResolver.openOutputStream(uri)?.use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
            } ?: error("fichier inaccessible")
        }.onSuccess {
            Toast.makeText(
                this,
                if (json) "Sauvegarde JSON écrite (identifiants en clair)"
                else "Liste TXT écrite",
                Toast.LENGTH_LONG
            ).show()
        }.onFailure {
            Toast.makeText(this, "Export impossible : ${it.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun importFrom(uri: Uri) {
        lifecycleScope.launch {
            val text = runCatching {
                contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            }.getOrNull()
            if (text.isNullOrBlank()) {
                Toast.makeText(this@PlaylistsActivity, "Fichier vide ou illisible", Toast.LENGTH_LONG).show()
                return@launch
            }
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    if (text.trimStart().startsWith("{")) {
                        PlaylistIo.importJson(repo.store, text)
                    } else {
                        PlaylistIo.importTxt(repo.store, text)
                    }
                }
            }
            result.onSuccess { imported ->
                if (imported.added == 0) {
                    Toast.makeText(
                        this@PlaylistsActivity,
                        "Aucune nouvelle playlist (${imported.skipped} ligne(s) ignorée(s) ou déjà présente(s))",
                        Toast.LENGTH_LONG
                    ).show()
                    return@onSuccess
                }
                val first = imported.firstId
                if (repo.store.activePlaylistId.isBlank() && first != null) {
                    repo.store.activatePlaylist(first)
                    repo.resetMemory()
                    repo.loadFromCache()
                }
                refresh()
                val suffix =
                    if (imported.skipped > 0) " · ${imported.skipped} ligne(s) ignorée(s)" else ""
                Toast.makeText(
                    this@PlaylistsActivity,
                    "${imported.added} playlist(s) importée(s)$suffix",
                    Toast.LENGTH_LONG
                ).show()
                // Permet de charger/mettre à jour les chaînes des listes importées
                // sans passer par « Tout mettre à jour » manuellement.
                if (imported.addedIds.isNotEmpty()) {
                    AlertDialog.Builder(this@PlaylistsActivity)
                        .setTitle("Charger les chaînes ?")
                        .setMessage(
                            "Voulez-vous télécharger et mettre à jour les chaînes TV " +
                                "des ${imported.added} liste(s) importée(s) maintenant ?"
                        )
                        .setPositiveButton("Mettre à jour") { _, _ ->
                            updateImported(imported.addedIds)
                        }
                        .setNegativeButton("Plus tard", null)
                        .show()
                }
            }.onFailure {
                Toast.makeText(
                    this@PlaylistsActivity,
                    "Import impossible : ${it.message}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    // --------------------------------------------------- télécommande web

    private fun toggleRemote() {
        if (RemoteServer.isRunning) {
            showRemoteDialog(RemoteServer.url)
            return
        }
        runCatching { RemoteServer.start(repo) }
            .onSuccess { showRemoteDialog(it) }
            .onFailure {
                Toast.makeText(
                    this,
                    "Télécommande indisponible (port ${RemoteServer.PORT}) : ${it.message}",
                    Toast.LENGTH_LONG
                ).show()
            }
    }

    private fun showRemoteDialog(url: String) {
        AlertDialog.Builder(this)
            .setTitle("Télécommande web")
            .setMessage(
                "Depuis un téléphone ou un ordinateur du même Wi-Fi, ouvre :\n\n$url\n\n" +
                    "Le code à 4 chiffres est dans le lien ; sans lui, rien n'est accessible. " +
                    "Cinq codes faux bloquent la télécommande cinq minutes. " +
                    "Elle s'arrête d'elle-même quand tu quittes NovaTV."
            )
            .setPositiveButton("Arrêter") { _, _ ->
                RemoteServer.stop()
                Toast.makeText(this, "Télécommande arrêtée", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Laisser active", null)
            .show()
    }

    private fun updateAll() {
        lifecycleScope.launch {
            binding.emptyText.visibility = View.VISIBLE
            binding.emptyText.text = "Mise à jour des playlists…"
            repo.refresh(includeEpg = true) { status ->
                runOnUiThread { binding.emptyText.text = status }
            }
            refresh()
        }
    }

    /** Met à jour les chaînes (et le guide) des listes IPTV récemment importées. */
    private fun updateImported(ids: List<String>) {
        if (ids.isEmpty()) return
        lifecycleScope.launch {
            binding.emptyText.visibility = View.VISIBLE
            binding.emptyText.text = "Mise à jour des listes importées…"
            val previousId = repo.store.activePlaylistId
            var done = 0
            var failures = 0
            ids.forEachIndexed { index, id ->
                if (repo.store.playlists.none { it.id == id }) return@forEachIndexed
                repo.store.activatePlaylist(id)
                repo.resetMemory()
                withContext(Dispatchers.IO) { repo.loadFromCache() }
                binding.emptyText.text = "Mise à jour ${index + 1}/${ids.size}…"
                val result = repo.refresh(includeEpg = repo.store.epgOnPlaylistChange) { status ->
                    runOnUiThread { binding.emptyText.text = status }
                }
                if (result.isFailure) failures++ else done++
            }
            // L'IPTV active avant la mise à jour reste active à la fin.
            if (previousId.isNotBlank() && repo.store.playlists.any { it.id == previousId }) {
                repo.store.activatePlaylist(previousId)
                repo.resetMemory()
                withContext(Dispatchers.IO) { repo.loadFromCache() }
            }
            binding.emptyText.visibility = View.GONE
            refresh()
            val message = if (failures == 0) {
                "$done liste(s) mise(s) à jour"
            } else {
                "$done liste(s) mise(s) à jour · $failures en échec"
            }
            Toast.makeText(this@PlaylistsActivity, message, Toast.LENGTH_LONG).show()
        }
    }
}
