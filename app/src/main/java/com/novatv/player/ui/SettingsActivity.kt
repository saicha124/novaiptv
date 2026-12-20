package com.novatv.player.ui

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AddCircleOutline
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material.icons.filled.Warning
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import com.novatv.player.App
import com.novatv.player.data.PlaylistConfig
import com.novatv.player.data.Repo
import com.novatv.player.data.Store
import com.novatv.player.ui.settings.NexoraColors
import com.novatv.player.ui.settings.NexoraHeader
import com.novatv.player.ui.settings.NexoraIconButton
import com.novatv.player.ui.settings.NxField
import com.novatv.player.ui.settings.SettSection
import com.novatv.player.ui.settings.tvFocusBorder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Ajout / édition d'une source IPTV (Xtream, Stalker, M3U) inspiré du
 * design `AddPlaylistScreen` de vionix_native : onglets propres, formulaire
 * clair, bouton « Connecter & Charger » toujours visible, carte de progression
 * en direct et résumé des chaînes chargées.
 */
class SettingsActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_NEW = "new_playlist"
        const val EXTRA_PLAYLIST_ID = "playlist_id"
    }

    private sealed class SyncUiState {
        object Idle : SyncUiState()
        object Loading : SyncUiState()
        data class Progress(val message: String, val pct: Float = -1f) : SyncUiState()
        data class Done(val channels: Int, val movies: Int, val series: Int, val label: String) : SyncUiState()
        data class Error(val message: String) : SyncUiState()
    }

    private val repo: Repo by lazy { (application as App).repo }
    private var creatingNew = false
    private var editingId = ""

    private val syncState = mutableStateOf<SyncUiState>(SyncUiState.Idle)
    private val playlistsState = mutableStateOf<List<PlaylistConfig>>(emptyList())
    private val activeIdState = mutableStateOf("")
    private val pickedUriState = mutableStateOf("")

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
        pickedUriState.value = uri.toString()
        Toast.makeText(this, "Playlist locale sélectionnée", Toast.LENGTH_SHORT).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        creatingNew = intent.getBooleanExtra(EXTRA_NEW, false)
        val store = repo.store
        editingId = if (creatingNew) "" else intent.getStringExtra(EXTRA_PLAYLIST_ID).orEmpty()
            .ifBlank { store.activePlaylistId }
        refreshPlaylistList()

        val existing = if (creatingNew) null else {
            store.playlists.firstOrNull { it.id == editingId } ?: store.activePlaylist
        }
        val initialTab = when (existing?.mode ?: if (creatingNew) Store.MODE_XTREAM else store.sourceMode) {
            Store.MODE_XTREAM -> 0
            Store.MODE_STALKER -> 1
            else -> 2
        }
        val initialName = existing?.name.orEmpty()
        val initialServer = when (initialTab) {
            0 -> existing?.host ?: if (creatingNew) "" else store.xtreamHost
            1 -> existing?.stalkerUrl ?: if (creatingNew) "" else store.stalkerUrl
            else -> existing?.url ?: if (creatingNew) "" else store.playlistUrl
        }
        val initialUser = existing?.user ?: if (creatingNew) "" else store.xtreamUser
        val initialPass = existing?.pass ?: if (creatingNew) "" else store.xtreamPass
        val initialMac = (existing?.mac ?: if (creatingNew) "" else store.stalkerMac)
            .ifBlank { store.suggestedMac }
        val initialEpg = existing?.epgUrl ?: if (creatingNew) "" else store.epgUrl

        setContent {
            val accent = NexoraColors.accentFromId(store.appAccent)
            val bg = NexoraColors.bgFromTheme(store.appTheme, store.oledMode)
            val state by syncState
            val playlists by playlistsState
            val activeId by activeIdState
            val pickedUri by pickedUriState

            MaterialTheme {
                AddPlaylistComposeScreen(
                    bg = bg,
                    accent = accent,
                    isEditing = !creatingNew && existing != null,
                    editingLabel = existing?.displayName().orEmpty(),
                    initialTab = initialTab,
                    initialName = initialName,
                    initialServer = initialServer,
                    initialUser = initialUser,
                    initialPass = initialPass,
                    initialMac = initialMac,
                    initialEpg = initialEpg,
                    pickedUri = pickedUri,
                    onConsumePickedUri = { pickedUriState.value = "" },
                    syncState = state,
                    onResetState = { syncState.value = SyncUiState.Idle },
                    playlists = playlists,
                    activeId = activeId,
                    onPaste = { readClipboard() },
                    onPickLocalFile = {
                        runCatching { pickPlaylist.launch(arrayOf("*/*")) }
                            .onFailure { Toast.makeText(this, "Sélecteur indisponible", Toast.LENGTH_SHORT).show() }
                    },
                    onConnect = { tab, name, server, user, pass, mac, epg ->
                        connectAndSync(tab, name, server, user, pass, mac, epg)
                    },
                    onOpenHome = {
                        startActivity(Intent(this, HomeActivity::class.java))
                        finish()
                    },
                    onActivatePlaylist = { id -> activatePlaylist(id) },
                    onEditPlaylist = { id ->
                        startActivity(
                            Intent(this, SettingsActivity::class.java)
                                .putExtra(EXTRA_NEW, false)
                                .putExtra(EXTRA_PLAYLIST_ID, id)
                        )
                        finish()
                    },
                    onSyncPlaylist = { id -> syncSinglePlaylist(id) },
                    onSyncAll = { syncAllPlaylists() },
                    onDeletePlaylist = { id -> deletePlaylist(id) },
                    onBack = { finish() }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshPlaylistList()
    }

    private fun refreshPlaylistList() {
        playlistsState.value = repo.store.playlists
        activeIdState.value = repo.store.activePlaylistId
    }

    private fun readClipboard(): String {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return ""
        return cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim().orEmpty()
    }

    private fun connectAndSync(
        tab: Int,
        name: String,
        server: String,
        user: String,
        pass: String,
        mac: String,
        epg: String
    ) {
        if (syncState.value is SyncUiState.Loading || syncState.value is SyncUiState.Progress) return
        val store = repo.store
        val mode = when (tab) {
            0 -> Store.MODE_XTREAM
            1 -> Store.MODE_STALKER
            else -> Store.MODE_M3U
        }
        val cleanServer = server.trim()
        val cleanMac = mac.trim().ifBlank { store.suggestedMac }
        val cleanName = name.trim().ifBlank {
            when (mode) {
                Store.MODE_XTREAM -> "Xtream · ${cleanServer.removePrefix("http://").removePrefix("https://").substringBefore('/')}"
                Store.MODE_STALKER -> "Stalker · ${cleanServer.removePrefix("http://").removePrefix("https://").substringBefore('/')}"
                else -> "Playlist M3U"
            }
        }

        if (cleanServer.isBlank()) {
            syncState.value = SyncUiState.Error("Adresse du serveur ou URL requise.")
            return
        }
        if (tab == 0 && (user.trim().isBlank() || pass.isBlank())) {
            syncState.value = SyncUiState.Error("Nom d'utilisateur et mot de passe requis pour Xtream.")
            return
        }

        store.sourceMode = mode
        when (mode) {
            Store.MODE_XTREAM -> {
                store.xtreamHost = cleanServer
                store.xtreamUser = user.trim()
                store.xtreamPass = pass
                store.epgUrl = epg.trim()
            }
            Store.MODE_STALKER -> {
                store.stalkerUrl = cleanServer
                store.stalkerMac = cleanMac
                store.epgUrl = ""
            }
            else -> {
                store.playlistUrl = cleanServer
                store.epgUrl = epg.trim()
            }
        }

        val saved = if (creatingNew || editingId.isBlank()) {
            store.saveCurrentSource(cleanName)
        } else {
            val updated = PlaylistConfig(
                id = editingId,
                name = cleanName,
                mode = mode,
                url = if (mode == Store.MODE_M3U) cleanServer else "",
                epgUrl = if (mode == Store.MODE_STALKER) "" else epg.trim(),
                host = if (mode == Store.MODE_XTREAM) cleanServer else "",
                user = if (mode == Store.MODE_XTREAM) user.trim() else "",
                pass = if (mode == Store.MODE_XTREAM) pass else "",
                stalkerUrl = if (mode == Store.MODE_STALKER) cleanServer else "",
                mac = if (mode == Store.MODE_STALKER) cleanMac else ""
            )
            store.savePlaylist(updated)
            store.activatePlaylist(updated.id)
            updated
        }

        repo.resetMemory()
        refreshPlaylistList()
        syncState.value = SyncUiState.Loading

        lifecycleScope.launch {
            val res = repo.refresh(includeEpg = true) { status ->
                runOnUiThread {
                    syncState.value = SyncUiState.Progress(status)
                }
            }
            refreshPlaylistList()
            if (res.isSuccess) {
                val movies = withContext(Dispatchers.IO) { runCatching { repo.store.loadVod("movie").size }.getOrDefault(0) }
                val series = withContext(Dispatchers.IO) { runCatching { repo.store.loadVod("series").size }.getOrDefault(0) }
                syncState.value = SyncUiState.Done(
                    channels = repo.channelCount,
                    movies = movies,
                    series = series,
                    label = saved.displayName()
                )
            } else {
                syncState.value = SyncUiState.Error(
                    repo.lastError ?: res.exceptionOrNull()?.message ?: "Connexion impossible au serveur."
                )
            }
        }
    }

    private fun activatePlaylist(id: String) {
        if (id == repo.store.activePlaylistId) return
        repo.store.activatePlaylist(id)
        repo.resetMemory()
        refreshPlaylistList()
        syncState.value = SyncUiState.Loading
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { repo.loadFromCache() }
            refreshPlaylistList()
            val name = repo.store.activePlaylist?.displayName().orEmpty()
            syncState.value = SyncUiState.Done(
                channels = repo.channelCount,
                movies = 0,
                series = 0,
                label = name
            )
        }
    }

    private fun syncSinglePlaylist(id: String) {
        if (syncState.value is SyncUiState.Loading || syncState.value is SyncUiState.Progress) return
        val previousId = repo.store.activePlaylistId
        repo.store.activatePlaylist(id)
        repo.resetMemory()
        syncState.value = SyncUiState.Loading
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { repo.loadFromCache() }
            val res = repo.refresh(includeEpg = repo.store.epgOnPlaylistChange) { status ->
                runOnUiThread { syncState.value = SyncUiState.Progress(status) }
            }
            val name = repo.store.activePlaylist?.displayName().orEmpty()
            if (res.isSuccess) {
                syncState.value = SyncUiState.Done(repo.channelCount, 0, 0, name)
            } else {
                syncState.value = SyncUiState.Error(repo.lastError ?: "Échec de mise à jour de $name")
            }
            if (previousId.isNotBlank() && previousId != id && repo.store.playlists.any { it.id == previousId }) {
                repo.store.activatePlaylist(previousId)
                repo.resetMemory()
                withContext(Dispatchers.IO) { repo.loadFromCache() }
            }
            refreshPlaylistList()
        }
    }

    private fun syncAllPlaylists() {
        if (syncState.value is SyncUiState.Loading || syncState.value is SyncUiState.Progress) return
        val ids = repo.store.playlists.map { it.id }
        if (ids.isEmpty()) return
        val previousId = repo.store.activePlaylistId
        syncState.value = SyncUiState.Progress("Mise à jour de ${ids.size} liste(s)…", 0f)
        lifecycleScope.launch {
            var ok = 0
            var fail = 0
            ids.forEachIndexed { idx, id ->
                repo.store.activatePlaylist(id)
                repo.resetMemory()
                withContext(Dispatchers.IO) { repo.loadFromCache() }
                val pct = (idx.toFloat()) / ids.size.coerceAtLeast(1)
                val res = repo.refresh(includeEpg = repo.store.epgOnPlaylistChange) { status ->
                    runOnUiThread {
                        syncState.value = SyncUiState.Progress("(${idx + 1}/${ids.size}) $status", pct)
                    }
                }
                if (res.isSuccess) ok++ else fail++
            }
            if (previousId.isNotBlank() && repo.store.playlists.any { it.id == previousId }) {
                repo.store.activatePlaylist(previousId)
                repo.resetMemory()
                withContext(Dispatchers.IO) { repo.loadFromCache() }
            }
            refreshPlaylistList()
            syncState.value = if (fail == 0) {
                SyncUiState.Done(repo.channelCount, 0, 0, "$ok liste(s) synchronisée(s)")
            } else {
                SyncUiState.Error("$ok réussie(s), $fail en échec.")
            }
        }
    }

    private fun deletePlaylist(id: String) {
        repo.store.deletePlaylist(id)
        repo.resetMemory()
        repo.loadFromCache()
        refreshPlaylistList()
        Toast.makeText(this, "IPTV supprimée", Toast.LENGTH_SHORT).show()
    }

    @Composable
    private fun AddPlaylistComposeScreen(
        bg: Color,
        accent: Color,
        isEditing: Boolean,
        editingLabel: String,
        initialTab: Int,
        initialName: String,
        initialServer: String,
        initialUser: String,
        initialPass: String,
        initialMac: String,
        initialEpg: String,
        pickedUri: String,
        onConsumePickedUri: () -> Unit,
        syncState: SyncUiState,
        onResetState: () -> Unit,
        playlists: List<PlaylistConfig>,
        activeId: String,
        onPaste: () -> String,
        onPickLocalFile: () -> Unit,
        onConnect: (Int, String, String, String, String, String, String) -> Unit,
        onOpenHome: () -> Unit,
        onActivatePlaylist: (String) -> Unit,
        onEditPlaylist: (String) -> Unit,
        onSyncPlaylist: (String) -> Unit,
        onSyncAll: () -> Unit,
        onDeletePlaylist: (String) -> Unit,
        onBack: () -> Unit
    ) {
        var selectedTab by remember { mutableIntStateOf(initialTab) }
        var name by remember { mutableStateOf(initialName) }
        var server by remember { mutableStateOf(initialServer) }
        var username by remember { mutableStateOf(initialUser) }
        var password by remember { mutableStateOf(initialPass) }
        var macAddress by remember { mutableStateOf(initialMac) }
        var epgUrl by remember { mutableStateOf(initialEpg) }
        var deleteTarget by remember { mutableStateOf<PlaylistConfig?>(null) }

        if (pickedUri.isNotBlank()) {
            selectedTab = 2
            server = pickedUri
            onConsumePickedUri()
        }

        val tabs = listOf("Xtream", "Stalker", "M3U")
        val isLoading = syncState is SyncUiState.Loading || syncState is SyncUiState.Progress
        val tabFocusRequester = remember { FocusRequester() }
        LaunchedEffect(Unit) {
            kotlinx.coroutines.delay(200)
            runCatching { tabFocusRequester.requestFocus() }
        }

        BackHandler(enabled = isLoading) {
            // Protège la synchronisation en cours
        }

        if (deleteTarget != null) {
            val target = deleteTarget!!
            AlertDialog(
                onDismissRequest = { deleteTarget = null },
                containerColor = NexoraColors.BgSurface,
                title = { Text("Supprimer « ${target.displayName()} » ?", color = NexoraColors.TextPrimary) },
                text = {
                    Text(
                        "Les chaînes, le guide et le cache associés à cette IPTV seront supprimés.",
                        color = NexoraColors.TextSecondary
                    )
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            onDeletePlaylist(target.id)
                            deleteTarget = null
                        },
                        modifier = Modifier.tvFocusBorder(NexoraColors.Red, RoundedCornerShape(50))
                    ) { Text("Supprimer", color = NexoraColors.Red, fontWeight = FontWeight.Bold) }
                },
                dismissButton = {
                    TextButton(
                        onClick = { deleteTarget = null },
                        modifier = Modifier.tvFocusBorder(accent, RoundedCornerShape(50))
                    ) {
                        Text("Annuler", color = NexoraColors.TextSecondary)
                    }
                }
            )
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(bg)
                .verticalScroll(rememberScrollState())
        ) {
            NexoraHeader(
                icon = if (isEditing) Icons.Default.Edit else Icons.Default.AddCircleOutline,
                title = if (isEditing) "Modifier « $editingLabel »" else "Ajouter une playlist IPTV",
                subtitle = "Xtream Codes · Portail Stalker (MAC) · Playlist M3U/M3U8",
                accent = accent,
                trailing = {
                    OutlinedButton(
                        onClick = onBack,
                        enabled = !isLoading,
                        modifier = Modifier.tvFocusBorder(accent, RoundedCornerShape(50))
                    ) {
                        Text("Fermer", color = NexoraColors.TextPrimary, fontSize = 12.sp)
                    }
                }
            )

            Column(modifier = Modifier.padding(horizontal = 20.dp, vertical = 14.dp)) {
                // Onglets Xtream / Stalker / M3U (identiques à AddPlaylistScreen)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    tabs.forEachIndexed { idx, title ->
                        val selected = selectedTab == idx
                        var tabFocused by remember(title) { mutableStateOf(false) }
                        Surface(
                            onClick = {
                                if (!isLoading) {
                                    selectedTab = idx
                                    onResetState()
                                }
                            },
                            color = when {
                                tabFocused -> accent.copy(alpha = 0.35f)
                                selected -> accent
                                else -> NexoraColors.BgCard
                            },
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(
                                if (tabFocused) 2.dp else 1.5.dp,
                                if (tabFocused) Color.White else if (selected) accent else NexoraColors.GlassBorder
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .then(if (selected) Modifier.focusRequester(tabFocusRequester) else Modifier)
                                .onFocusChanged { tabFocused = it.isFocused }
                        ) {
                            Text(
                                text = title,
                                color = if (selected) Color.White else NexoraColors.TextSecondary,
                                fontSize = 14.sp,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.padding(vertical = 12.dp)
                            )
                        }
                    }
                }

                Spacer(Modifier.height(16.dp))

                NxField("Nom de la playlist (optionnel)", name, accent = accent) { name = it }
                Spacer(Modifier.height(10.dp))

                when (selectedTab) {
                    0 -> {
                        NxField("Serveur (ex : http://serveur.com:8080)", server, accent = accent) { server = it }
                        Spacer(Modifier.height(10.dp))
                        NxField("Nom d'utilisateur", username, accent = accent) { username = it }
                        Spacer(Modifier.height(10.dp))
                        NxField(
                            "Mot de passe",
                            password,
                            visualTransformation = PasswordVisualTransformation(),
                            accent = accent
                        ) { password = it }
                        Spacer(Modifier.height(10.dp))
                        NxField("URL EPG XMLTV (optionnel)", epgUrl, accent = accent) { epgUrl = it }
                    }
                    1 -> {
                        NxField("URL du portail (ex : http://portal.com/c/)", server, accent = accent) { server = it }
                        Spacer(Modifier.height(10.dp))
                        NxField("Adresse MAC (ex : 00:1a:79:xx:xx:xx)", macAddress, accent = accent) { macAddress = it }
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "Repli automatique HTTPS → HTTP et DNS chiffré DoH IPv4 actifs.",
                            color = NexoraColors.TextSecondary,
                            fontSize = 11.5.sp
                        )
                    }
                    2 -> {
                        NxField("URL M3U / M3U8 ou fichier local", server, accent = accent) { server = it }
                        Spacer(Modifier.height(10.dp))
                        NxField("URL EPG XMLTV (optionnel)", epgUrl, accent = accent) { epgUrl = it }
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = onPickLocalFile,
                                modifier = Modifier.tvFocusBorder(accent, RoundedCornerShape(50))
                            ) {
                                Icon(Icons.Default.FolderOpen, null, tint = accent, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Fichier local", color = NexoraColors.TextPrimary, fontSize = 12.sp)
                            }
                            OutlinedButton(
                                onClick = {
                                    val pasted = onPaste()
                                    if (pasted.isNotBlank()) server = pasted
                                },
                                modifier = Modifier.tvFocusBorder(accent, RoundedCornerShape(50))
                            ) {
                                Icon(Icons.Default.ContentPaste, null, tint = accent, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Coller l'URL", color = NexoraColors.TextPrimary, fontSize = 12.sp)
                            }
                        }
                    }
                }

                if (selectedTab != 2) {
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = {
                            val pasted = onPaste()
                            if (pasted.isNotBlank()) server = pasted
                        },
                        modifier = Modifier.tvFocusBorder(accent, RoundedCornerShape(50))
                    ) {
                        Icon(Icons.Default.ContentPaste, null, tint = accent, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Coller l'adresse", color = NexoraColors.TextPrimary, fontSize = 12.sp)
                    }
                }

                Spacer(Modifier.height(16.dp))

                // Cartes d'état de synchronisation (identiques à vionix_native)
                when (syncState) {
                    is SyncUiState.Loading -> {
                        Surface(
                            color = accent.copy(alpha = 0.09f),
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, accent.copy(alpha = 0.35f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                                CircularProgressIndicator(color = accent, strokeWidth = 2.dp, modifier = Modifier.size(20.dp))
                                Spacer(Modifier.width(12.dp))
                                Text("Connexion en cours…", color = accent, fontSize = 13.5.sp, fontWeight = FontWeight.Medium)
                            }
                        }
                        Spacer(Modifier.height(14.dp))
                    }
                    is SyncUiState.Progress -> {
                        Surface(
                            color = accent.copy(alpha = 0.09f),
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, accent.copy(alpha = 0.35f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(Modifier.padding(16.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    CircularProgressIndicator(color = accent, strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(10.dp))
                                    Text(syncState.message, color = NexoraColors.TextPrimary, fontSize = 13.sp, modifier = Modifier.weight(1f))
                                }
                                Spacer(Modifier.height(8.dp))
                                if (syncState.pct >= 0f) {
                                    LinearProgressIndicator(
                                        progress = { syncState.pct.coerceIn(0f, 1f) },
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
                        Spacer(Modifier.height(14.dp))
                    }
                    is SyncUiState.Done -> {
                        Surface(
                            color = NexoraColors.Green.copy(alpha = 0.11f),
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, NexoraColors.Green.copy(alpha = 0.4f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(Modifier.padding(16.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(Icons.Default.Check, null, tint = NexoraColors.Green, modifier = Modifier.size(22.dp))
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        "Playlist synchronisée : ${syncState.label}",
                                        color = NexoraColors.Green,
                                        fontSize = 15.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                                Spacer(Modifier.height(8.dp))
                                CountRow("📺 Chaînes TV", syncState.channels, accent)
                                if (syncState.movies > 0) CountRow("🎬 Films", syncState.movies, accent)
                                if (syncState.series > 0) CountRow("🍿 Séries", syncState.series, accent)
                                Spacer(Modifier.height(10.dp))
                                Button(
                                    onClick = onOpenHome,
                                    colors = ButtonDefaults.buttonColors(containerColor = NexoraColors.Green),
                                    shape = RoundedCornerShape(8.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .tvFocusBorder(Color.White, RoundedCornerShape(8.dp))
                                ) {
                                    Text("Accéder à l'accueil", color = Color.White, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                        Spacer(Modifier.height(14.dp))
                    }
                    is SyncUiState.Error -> {
                        Surface(
                            color = NexoraColors.Red.copy(alpha = 0.11f),
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, NexoraColors.Red.copy(alpha = 0.4f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(Modifier.padding(14.dp)) {
                                Row(verticalAlignment = Alignment.Top) {
                                    Icon(Icons.Default.Warning, null, tint = NexoraColors.Red, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(8.dp))
                                    Text(syncState.message, color = NexoraColors.Red, fontSize = 13.sp, modifier = Modifier.weight(1f))
                                }
                                Spacer(Modifier.height(4.dp))
                                TextButton(
                                    onClick = onResetState,
                                    modifier = Modifier.tvFocusBorder(accent, RoundedCornerShape(50))
                                ) {
                                    Text("Réessayer", color = accent, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                        Spacer(Modifier.height(14.dp))
                    }
                    else -> Unit
                }

                // Bouton principal toujours visible
                val canSubmit = !isLoading && when (selectedTab) {
                    0 -> server.isNotBlank() && username.isNotBlank() && password.isNotBlank()
                    1 -> server.isNotBlank() && macAddress.trim().length >= 12
                    else -> server.isNotBlank()
                }
                Button(
                    onClick = { onConnect(selectedTab, name, server, username, password, macAddress, epgUrl) },
                    enabled = canSubmit,
                    colors = ButtonDefaults.buttonColors(containerColor = accent),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp)
                        .tvFocusBorder(Color.White, RoundedCornerShape(10.dp))
                ) {
                    if (isLoading) {
                        CircularProgressIndicator(color = Color.White, strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(10.dp))
                        Text("Chargement en cours…", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    } else {
                        Icon(Icons.Default.PlayArrow, null, tint = Color.White, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            if (isEditing) "Enregistrer & Actualiser" else "Connecter & Charger",
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                            fontSize = 15.sp
                        )
                    }
                }
            }

            if (playlists.isNotEmpty()) {
                SettSection("📡  Sources IPTV enregistrées (${playlists.size})", accent)
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.End
                ) {
                    OutlinedButton(
                        onClick = onSyncAll,
                        enabled = !isLoading,
                        modifier = Modifier.tvFocusBorder(accent, RoundedCornerShape(50))
                    ) {
                        Icon(Icons.Default.Refresh, null, tint = accent, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Tout actualiser", color = NexoraColors.TextPrimary, fontSize = 12.sp)
                    }
                }
                playlists.forEach { pl ->
                    val isActive = pl.id == activeId
                    var areaFocused by remember(pl.id) { mutableStateOf(false) }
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
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 4.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                modifier = Modifier
                                    .weight(1f)
                                    .onFocusChanged { areaFocused = it.isFocused }
                                    .clickable { onActivatePlaylist(pl.id) }
                                    .padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    Icons.Default.Tv,
                                    contentDescription = null,
                                    tint = when (pl.mode) {
                                        Store.MODE_XTREAM -> NexoraColors.Blue
                                        Store.MODE_STALKER -> NexoraColors.Orange
                                        else -> NexoraColors.Green
                                    },
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(Modifier.width(10.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        pl.displayName() + if (isActive) " · ACTIVE" else "",
                                        color = if (isActive) Color.White else NexoraColors.TextPrimary,
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Text(pl.subtitle(), color = NexoraColors.TextSecondary, fontSize = 11.5.sp)
                                }
                            }
                            NexoraIconButton(
                                onClick = { onSyncPlaylist(pl.id) },
                                icon = Icons.Default.Refresh,
                                contentDescription = "Actualiser",
                                tint = accent,
                                accent = accent,
                                enabled = !isLoading
                            )
                            NexoraIconButton(
                                onClick = { onEditPlaylist(pl.id) },
                                icon = Icons.Default.Edit,
                                contentDescription = "Modifier",
                                tint = NexoraColors.TextPrimary,
                                accent = accent,
                                enabled = !isLoading
                            )
                            NexoraIconButton(
                                onClick = { deleteTarget = pl },
                                icon = Icons.Default.Delete,
                                contentDescription = "Supprimer",
                                tint = NexoraColors.Red,
                                accent = accent,
                                enabled = !isLoading
                            )
                            Spacer(Modifier.width(6.dp))
                        }
                    }
                }
                Spacer(Modifier.height(28.dp))
            }
        }
    }

    @Composable
    private fun CountRow(label: String, count: Int, accent: Color) {
        Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
            Text(label, color = NexoraColors.TextPrimary, fontSize = 13.sp, modifier = Modifier.weight(1f))
            Text("$count", color = accent, fontSize = 14.sp, fontWeight = FontWeight.Bold)
        }
    }
}
