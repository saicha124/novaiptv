package com.novatv.player.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CleaningServices
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ImportExport
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import com.novatv.player.App
import com.novatv.player.data.PlaylistConfig
import com.novatv.player.data.PlaylistIo
import com.novatv.player.data.Repo
import com.novatv.player.data.Store
import com.novatv.player.remote.RemoteServer
import com.novatv.player.ui.settings.NexoraColors
import com.novatv.player.ui.settings.NexoraHeader
import com.novatv.player.ui.settings.NexoraIconButton
import com.novatv.player.ui.settings.NxField
import com.novatv.player.ui.settings.tvFocusBorder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Gestion des playlists IPTV dans le style Nexora TV (vionix_native) :
 * cartes par source avec badge Xtream/Stalker/M3U, barre de synchronisation
 * inline, édition rapide de MAC/identifiants, import/export JSON & TXT et
 * télécommande web.
 */
class PlaylistsActivity : AppCompatActivity() {

    private val repo: Repo by lazy { (application as App).repo }
    private val playlistsState = mutableStateOf<List<PlaylistConfig>>(emptyList())
    private val activeIdState = mutableStateOf("")
    private val channelCountState = mutableStateOf(0)
    private val syncMessageState = mutableStateOf("")
    private val syncProgressState = mutableStateOf(-1f)
    private val syncingState = mutableStateOf(false)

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
        refresh()

        setContent {
            val accent = NexoraColors.accentFromId(repo.store.appAccent)
            val bg = NexoraColors.bgFromTheme(repo.store.appTheme, repo.store.oledMode)
            val playlists by playlistsState
            val activeId by activeIdState
            val channelCount by channelCountState
            val syncMsg by syncMessageState
            val syncPct by syncProgressState
            val syncing by syncingState

            MaterialTheme {
                PlaylistsComposeScreen(
                    bg = bg,
                    accent = accent,
                    playlists = playlists,
                    activeId = activeId,
                    activeChannelCount = channelCount,
                    syncing = syncing,
                    syncMessage = syncMsg,
                    syncProgress = syncPct,
                    onAdd = {
                        startActivity(
                            Intent(this, SettingsActivity::class.java)
                                .putExtra(SettingsActivity.EXTRA_NEW, true)
                        )
                    },
                    onUpdateAll = { updateAll() },
                    onBackup = { backupMenu() },
                    onRemote = { toggleRemote() },
                    onActivate = { activate(it) },
                    onEdit = { editSource(it) },
                    onUpdateOne = { updateOne(it) },
                    onClearCache = { clearCacheFor(it) },
                    onDelete = { deletePlaylist(it) },
                    onRename = { id, newName ->
                        repo.store.renamePlaylist(id, newName)
                        refresh()
                    },
                    onDone = { finish() }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        playlistsState.value = repo.store.playlists
        activeIdState.value = repo.store.activePlaylistId
        channelCountState.value = repo.channelCount
    }

    private fun activate(id: String) {
        if (id == repo.store.activePlaylistId) return
        repo.store.activatePlaylist(id)
        repo.resetMemory()
        refresh()
        val name = repo.store.activePlaylist?.displayName().orEmpty()
        Toast.makeText(this, "IPTV activée : $name", Toast.LENGTH_SHORT).show()
        syncingState.value = true
        syncProgressState.value = -1f
        syncMessageState.value = "Chargement de « $name »…"
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { repo.loadFromCache() }
            refresh()
            val res = repo.refresh(includeEpg = repo.store.epgOnPlaylistChange) { status ->
                runOnUiThread { syncMessageState.value = status }
            }
            syncingState.value = false
            syncMessageState.value = if (res.isSuccess) "✅ « $name » prête (${repo.channelCount} chaînes)"
            else "❌ ${repo.lastError ?: "erreur de mise à jour"}"
            refresh()
        }
    }

    private fun editSource(id: String) {
        startActivity(
            Intent(this, SettingsActivity::class.java)
                .putExtra(SettingsActivity.EXTRA_NEW, false)
                .putExtra(SettingsActivity.EXTRA_PLAYLIST_ID, id)
        )
    }

    private fun updateOne(id: String) {
        if (syncingState.value) return
        syncingState.value = true
        syncProgressState.value = -1f
        val name = repo.store.playlists.firstOrNull { it.id == id }?.displayName().orEmpty()
        syncMessageState.value = "Mise à jour de « $name »…"
        lifecycleScope.launch {
            if (id != repo.store.activePlaylistId) {
                repo.store.activatePlaylist(id)
                repo.resetMemory()
                withContext(Dispatchers.IO) { repo.loadFromCache() }
            }
            val res = repo.refresh(includeEpg = repo.store.epgOnPlaylistChange) { status ->
                runOnUiThread { syncMessageState.value = status }
            }
            syncingState.value = false
            syncMessageState.value = if (res.isSuccess) "✅ « $name » mise à jour"
            else "❌ Échec : ${repo.lastError ?: "erreur inconnue"}"
            refresh()
        }
    }

    private fun updateAll() {
        if (syncingState.value) return
        val ids = repo.store.playlists.map { it.id }
        if (ids.isEmpty()) return
        val previousId = repo.store.activePlaylistId
        syncingState.value = true
        syncProgressState.value = 0f
        syncMessageState.value = "Mise à jour de ${ids.size} liste(s)…"
        lifecycleScope.launch {
            var ok = 0
            var fail = 0
            ids.forEachIndexed { idx, id ->
                repo.store.activatePlaylist(id)
                repo.resetMemory()
                withContext(Dispatchers.IO) { repo.loadFromCache() }
                syncProgressState.value = idx.toFloat() / ids.size.coerceAtLeast(1)
                val res = repo.refresh(includeEpg = repo.store.epgOnPlaylistChange) { status ->
                    runOnUiThread { syncMessageState.value = "(${idx + 1}/${ids.size}) $status" }
                }
                if (res.isSuccess) ok++ else fail++
            }
            if (previousId.isNotBlank() && repo.store.playlists.any { it.id == previousId }) {
                repo.store.activatePlaylist(previousId)
                repo.resetMemory()
                withContext(Dispatchers.IO) { repo.loadFromCache() }
            }
            syncProgressState.value = 1f
            syncingState.value = false
            syncMessageState.value = if (fail == 0) "✅ $ok liste(s) mise(s) à jour"
            else "❌ $ok réussie(s) · $fail en échec"
            refresh()
        }
    }

    private fun clearCacheFor(id: String) {
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { repo.clearCacheForPlaylist(id) }
            Toast.makeText(this@PlaylistsActivity, "Cache vidé", Toast.LENGTH_SHORT).show()
            refresh()
        }
    }

    private fun deletePlaylist(id: String) {
        repo.store.deletePlaylist(id)
        repo.resetMemory()
        repo.loadFromCache()
        refresh()
        Toast.makeText(this, "IPTV supprimée", Toast.LENGTH_SHORT).show()
    }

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
                if (json) "Sauvegarde JSON écrite" else "Liste TXT écrite",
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
                    if (text.trimStart().startsWith("{")) PlaylistIo.importJson(repo.store, text)
                    else PlaylistIo.importTxt(repo.store, text)
                }
            }
            result.onSuccess { imported ->
                if (imported.added == 0) {
                    Toast.makeText(this@PlaylistsActivity, "Aucune nouvelle playlist importée", Toast.LENGTH_LONG).show()
                    return@onSuccess
                }
                if (repo.store.activePlaylistId.isBlank() && imported.firstId != null) {
                    repo.store.activatePlaylist(imported.firstId)
                    repo.resetMemory()
                    withContext(Dispatchers.IO) { repo.loadFromCache() }
                }
                refresh()
                AlertDialog.Builder(this@PlaylistsActivity)
                    .setTitle("Charger les chaînes ?")
                    .setMessage("Synchroniser les ${imported.added} liste(s) importée(s) maintenant ?")
                    .setPositiveButton("Actualiser") { _, _ -> updateImported(imported.addedIds) }
                    .setNegativeButton("Plus tard", null)
                    .show()
            }.onFailure {
                Toast.makeText(this@PlaylistsActivity, "Import impossible : ${it.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun updateImported(ids: List<String>) {
        if (ids.isEmpty() || syncingState.value) return
        val previousId = repo.store.activePlaylistId
        syncingState.value = true
        syncProgressState.value = 0f
        lifecycleScope.launch {
            var ok = 0
            var fail = 0
            ids.forEachIndexed { idx, id ->
                if (repo.store.playlists.none { it.id == id }) return@forEachIndexed
                repo.store.activatePlaylist(id)
                repo.resetMemory()
                withContext(Dispatchers.IO) { repo.loadFromCache() }
                syncProgressState.value = idx.toFloat() / ids.size.coerceAtLeast(1)
                val res = repo.refresh(includeEpg = repo.store.epgOnPlaylistChange) { status ->
                    runOnUiThread { syncMessageState.value = "(${idx + 1}/${ids.size}) $status" }
                }
                if (res.isSuccess) ok++ else fail++
            }
            if (previousId.isNotBlank() && repo.store.playlists.any { it.id == previousId }) {
                repo.store.activatePlaylist(previousId)
                repo.resetMemory()
                withContext(Dispatchers.IO) { repo.loadFromCache() }
            }
            syncProgressState.value = 1f
            syncingState.value = false
            syncMessageState.value = if (fail == 0) "✅ $ok liste(s) importée(s) et chargée(s)"
            else "❌ $ok réussie(s) · $fail en échec"
            refresh()
        }
    }

    private fun toggleRemote() {
        if (RemoteServer.isRunning) {
            showRemoteDialog(RemoteServer.url)
            return
        }
        runCatching { RemoteServer.start(repo) }
            .onSuccess { showRemoteDialog(it) }
            .onFailure {
                Toast.makeText(this, "Télécommande indisponible : ${it.message}", Toast.LENGTH_LONG).show()
            }
    }

    private fun showRemoteDialog(url: String) {
        AlertDialog.Builder(this)
            .setTitle("Télécommande web")
            .setMessage("Ouvrez depuis le même Wi-Fi :\n\n$url")
            .setPositiveButton("Arrêter") { _, _ -> RemoteServer.stop() }
            .setNegativeButton("Laisser active", null)
            .show()
    }

    @Composable
    private fun PlaylistsComposeScreen(
        bg: Color,
        accent: Color,
        playlists: List<PlaylistConfig>,
        activeId: String,
        activeChannelCount: Int,
        syncing: Boolean,
        syncMessage: String,
        syncProgress: Float,
        onAdd: () -> Unit,
        onUpdateAll: () -> Unit,
        onBackup: () -> Unit,
        onRemote: () -> Unit,
        onActivate: (String) -> Unit,
        onEdit: (String) -> Unit,
        onUpdateOne: (String) -> Unit,
        onClearCache: (String) -> Unit,
        onDelete: (String) -> Unit,
        onRename: (String, String) -> Unit,
        onDone: () -> Unit
    ) {
        var deleteTarget by remember { mutableStateOf<PlaylistConfig?>(null) }
        var renameTarget by remember { mutableStateOf<PlaylistConfig?>(null) }
        var renameValue by remember { mutableStateOf("") }
        val firstFocusRequester = remember { FocusRequester() }
        val addFocusRequester = remember { FocusRequester() }
        LaunchedEffect(playlists.isEmpty()) {
            kotlinx.coroutines.delay(180)
            runCatching {
                if (playlists.isEmpty()) addFocusRequester.requestFocus()
                else firstFocusRequester.requestFocus()
            }
        }

        if (deleteTarget != null) {
            val target = deleteTarget!!
            AlertDialog(
                onDismissRequest = { deleteTarget = null },
                containerColor = NexoraColors.BgSurface,
                title = { Text("Supprimer « ${target.displayName()} » ?", color = NexoraColors.TextPrimary) },
                text = { Text("Les chaînes, le guide et le cache de cette IPTV seront effacés.", color = NexoraColors.TextSecondary) },
                confirmButton = {
                    TextButton(
                        onClick = {
                            onDelete(target.id)
                            deleteTarget = null
                        },
                        modifier = Modifier.tvFocusBorder(NexoraColors.Red, RoundedCornerShape(50))
                    ) { Text("Supprimer", color = NexoraColors.Red, fontWeight = FontWeight.Bold) }
                },
                dismissButton = {
                    TextButton(
                        onClick = { deleteTarget = null },
                        modifier = Modifier.tvFocusBorder(accent, RoundedCornerShape(50))
                    ) { Text("Annuler", color = NexoraColors.TextSecondary) }
                }
            )
        }

        if (renameTarget != null) {
            val target = renameTarget!!
            AlertDialog(
                onDismissRequest = { renameTarget = null },
                containerColor = NexoraColors.BgSurface,
                title = { Text("Renommer la playlist", color = NexoraColors.TextPrimary) },
                text = { NxField("Nouveau nom", renameValue, accent = accent) { renameValue = it } },
                confirmButton = {
                    TextButton(
                        onClick = {
                            if (renameValue.isNotBlank()) onRename(target.id, renameValue.trim())
                            renameTarget = null
                        },
                        modifier = Modifier.tvFocusBorder(accent, RoundedCornerShape(50))
                    ) { Text("Enregistrer", color = accent, fontWeight = FontWeight.Bold) }
                },
                dismissButton = {
                    TextButton(
                        onClick = { renameTarget = null },
                        modifier = Modifier.tvFocusBorder(accent, RoundedCornerShape(50))
                    ) { Text("Annuler", color = NexoraColors.TextSecondary) }
                }
            )
        }

        Column(modifier = Modifier.fillMaxSize().background(bg)) {
            NexoraHeader(
                icon = Icons.Default.Tv,
                title = "Mes Playlists IPTV",
                subtitle = "${playlists.size} source(s) configurée(s)",
                accent = accent,
                trailing = {
                    OutlinedButton(
                        onClick = onDone,
                        modifier = Modifier.tvFocusBorder(accent, RoundedCornerShape(50))
                    ) {
                        Text("Fermer", color = NexoraColors.TextPrimary, fontSize = 12.sp)
                    }
                }
            )

            // Barre d'actions rapides
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = onAdd,
                    colors = ButtonDefaults.buttonColors(containerColor = accent),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier
                        .then(if (playlists.isEmpty()) Modifier.focusRequester(addFocusRequester) else Modifier)
                        .tvFocusBorder(Color.White, RoundedCornerShape(10.dp))
                ) {
                    Icon(Icons.Default.Add, null, tint = Color.White, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Ajouter", color = Color.White, fontWeight = FontWeight.Bold)
                }
                OutlinedButton(
                    onClick = onUpdateAll,
                    enabled = !syncing && playlists.isNotEmpty(),
                    modifier = Modifier.tvFocusBorder(accent, RoundedCornerShape(50))
                ) {
                    Icon(Icons.Default.Refresh, null, tint = accent, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Tout actualiser", color = NexoraColors.TextPrimary)
                }
                OutlinedButton(
                    onClick = onBackup,
                    modifier = Modifier.tvFocusBorder(accent, RoundedCornerShape(50))
                ) {
                    Icon(Icons.Default.ImportExport, null, tint = NexoraColors.Orange, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Import / Export", color = NexoraColors.TextPrimary)
                }
                OutlinedButton(
                    onClick = onRemote,
                    modifier = Modifier.tvFocusBorder(accent, RoundedCornerShape(50))
                ) {
                    Icon(Icons.Default.PhoneAndroid, null, tint = NexoraColors.Green, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Remote", color = NexoraColors.TextPrimary)
                }
            }

            // Carte de progression inline (identique à vionix_native)
            if (syncMessage.isNotBlank()) {
                val ok = syncMessage.startsWith("✅")
                val err = syncMessage.startsWith("❌")
                val tint = when {
                    ok -> NexoraColors.Green
                    err -> NexoraColors.Red
                    else -> accent
                }
                Surface(
                    color = tint.copy(alpha = 0.11f),
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, tint.copy(alpha = 0.4f)),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)
                ) {
                    Column(Modifier.padding(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (syncing) {
                                CircularProgressIndicator(color = tint, strokeWidth = 2.dp, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(10.dp))
                            }
                            Text(syncMessage, color = if (ok || err) tint else NexoraColors.TextPrimary, fontSize = 13.sp)
                        }
                        if (syncing) {
                            Spacer(Modifier.height(6.dp))
                            if (syncProgress >= 0f) {
                                LinearProgressIndicator(
                                    progress = { syncProgress.coerceIn(0f, 1f) },
                                    modifier = Modifier.fillMaxWidth().height(5.dp),
                                    color = accent,
                                    trackColor = NexoraColors.BgElevated
                                )
                            } else {
                                LinearProgressIndicator(
                                    modifier = Modifier.fillMaxWidth().height(5.dp),
                                    color = accent,
                                    trackColor = NexoraColors.BgElevated
                                )
                            }
                        }
                    }
                }
            }

            if (playlists.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("Aucune playlist IPTV configurée", color = NexoraColors.TextSecondary, fontSize = 15.sp)
                        Spacer(Modifier.height(12.dp))
                        Button(
                            onClick = onAdd,
                            colors = ButtonDefaults.buttonColors(containerColor = accent),
                            modifier = Modifier.tvFocusBorder(Color.White, RoundedCornerShape(50))
                        ) {
                            Text("Ajouter ma première IPTV", color = Color.White, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    itemsIndexed(playlists, key = { _, pl -> pl.id }) { index, pl ->
                        val isActive = pl.id == activeId
                        val modeColor = when (pl.mode) {
                            Store.MODE_XTREAM -> NexoraColors.Blue
                            Store.MODE_STALKER -> NexoraColors.Orange
                            else -> NexoraColors.Green
                        }
                        var areaFocused by remember { mutableStateOf(false) }
                        Surface(
                            color = when {
                                areaFocused -> NexoraColors.BgElevated
                                isActive -> accent.copy(alpha = 0.12f)
                                else -> NexoraColors.BgCard
                            },
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(
                                if (areaFocused) 2.dp else if (isActive) 1.5.dp else 1.dp,
                                if (areaFocused || isActive) accent else NexoraColors.GlassBorder
                            ),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(
                                    modifier = Modifier
                                        .weight(1f)
                                        .then(if (index == 0) Modifier.focusRequester(firstFocusRequester) else Modifier)
                                        .onFocusChanged { areaFocused = it.isFocused }
                                        .clickable { onActivate(pl.id) }
                                        .padding(14.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(6.dp))
                                            .background(modeColor.copy(alpha = 0.18f))
                                            .padding(horizontal = 8.dp, vertical = 4.dp)
                                    ) {
                                        Text(pl.mode.uppercase(), color = modeColor, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                    }
                                    Spacer(Modifier.width(12.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            pl.displayName(),
                                            color = Color.White,
                                            fontSize = 15.sp,
                                            fontWeight = FontWeight.Bold
                                        )
                                        Text(
                                            pl.subtitle() + if (isActive) " · ACTIVE ($activeChannelCount chaînes)" else "",
                                            color = if (isActive) accent else NexoraColors.TextSecondary,
                                            fontSize = 12.sp
                                        )
                                    }
                                }
                                NexoraIconButton(
                                    onClick = { onUpdateOne(pl.id) },
                                    icon = Icons.Default.Refresh,
                                    contentDescription = "Actualiser",
                                    tint = accent,
                                    accent = accent,
                                    enabled = !syncing
                                )
                                NexoraIconButton(
                                    onClick = {
                                        renameTarget = pl
                                        renameValue = pl.name
                                    },
                                    icon = Icons.Default.Edit,
                                    contentDescription = "Renommer",
                                    tint = NexoraColors.TextSecondary,
                                    accent = accent
                                )
                                NexoraIconButton(
                                    onClick = { onEdit(pl.id) },
                                    icon = Icons.Default.Tv,
                                    contentDescription = "Modifier identifiants",
                                    tint = NexoraColors.TextPrimary,
                                    accent = accent
                                )
                                NexoraIconButton(
                                    onClick = { onClearCache(pl.id) },
                                    icon = Icons.Default.CleaningServices,
                                    contentDescription = "Vider le cache",
                                    tint = NexoraColors.Orange,
                                    accent = accent
                                )
                                NexoraIconButton(
                                    onClick = { deleteTarget = pl },
                                    icon = Icons.Default.Delete,
                                    contentDescription = "Supprimer",
                                    tint = NexoraColors.Red,
                                    accent = accent
                                )
                                Spacer(Modifier.width(6.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}
