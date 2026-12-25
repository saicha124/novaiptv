package com.novatv.player.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AddCircleOutline
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.CleaningServices
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FormatSize
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Hd
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.NightsStay
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Pin
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.SurroundSound
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import androidx.media3.exoplayer.offline.Download
import com.novatv.player.App
import com.novatv.player.R
import com.novatv.player.data.Backup
import com.novatv.player.data.Profiles
import com.novatv.player.data.Repo
import com.novatv.player.data.START_RETARD_CHOICES
import com.novatv.player.data.Store
import com.novatv.player.ui.settings.NexoraColors
import com.novatv.player.ui.settings.NexoraHeader
import com.novatv.player.ui.settings.NxField
import com.novatv.player.ui.settings.SettAction
import com.novatv.player.ui.settings.SettChoice
import com.novatv.player.ui.settings.SettSection
import com.novatv.player.ui.settings.SettToggle
import com.novatv.player.util.DecoderSelector
import com.novatv.player.util.Doh
import com.novatv.player.util.LiveDvr
import com.novatv.player.util.OfflineDownloads
import com.novatv.player.util.ProviderHealth
import com.novatv.player.util.TimingLog
import com.novatv.player.util.Updater
import com.novatv.player.util.VodCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Écran de réglages unifié dans le style Nexora TV (vionix_native) :
 * - En-tête dégradé bleu → violet avec résumé actif
 * - Cartes sombres à bordure translucide et focus D-pad net (Mi Box S)
 * - Listes déroulantes inline auto-focusées ([SettChoice])
 * - Gestion IPTV (ajout, actualisation, sauvegarde), Apparence, Lecture vidéo
 *   (retard 0 s → 1 min 30, bouclier soirée, Anti-Bridage FAI), DNS/DoH, Audio,
 *   EPG, Enregistrements, Rappels, Télécommande, Contrôle parental,
 *   Téléchargements hors-ligne, Diagnostic & Logs, Sauvegarde et À propos.
 */
@androidx.media3.common.util.UnstableApi
class PreferencesActivity : AppCompatActivity() {

    private val repo: Repo by lazy { (application as App).repo }
    private val refreshTick = mutableIntStateOf(0)
    private val syncBanner = mutableStateOf("")
    private val syncing = mutableStateOf(false)

    private val createBackup = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch(Dispatchers.IO) {
            val result = Backup.export(this@PreferencesActivity, uri)
            withContext(Dispatchers.Main) {
                toast(
                    if (result.isSuccess) "Sauvegarde créée"
                    else "Erreur : ${result.exceptionOrNull()?.message}"
                )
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
                            toast("Restauration terminée")
                            refreshTick.intValue++
                        } else {
                            toast("Erreur : ${result.exceptionOrNull()?.message}")
                        }
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val tick by refreshTick
            val banner by syncBanner
            val isSyncing by syncing
            MaterialTheme {
                PreferencesScreen(
                    tick = tick,
                    syncBanner = banner,
                    isSyncing = isSyncing
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshTick.intValue++
    }

    @Composable
    private fun PreferencesScreen(
        tick: Int,
        syncBanner: String,
        isSyncing: Boolean
    ) {
        val store = repo.store
        val firstFocusRequester = remember { FocusRequester() }
        LaunchedEffect(Unit) {
            kotlinx.coroutines.delay(200)
            runCatching { firstFocusRequester.requestFocus() }
        }
        var appTheme by remember(tick) { mutableStateOf(store.appTheme) }
        var appAccent by remember(tick) { mutableStateOf(store.appAccent) }
        var oledMode by remember(tick) { mutableStateOf(store.oledMode) }
        var showLogos by remember(tick) { mutableStateOf(store.showLogos) }
        var bigText by remember(tick) { mutableStateOf(store.bigText) }
        var channelGrid by remember(tick) { mutableStateOf(store.channelGrid) }

        var bufferLevel by remember(tick) { mutableIntStateOf(store.bufferLevel.coerceIn(0, 3)) }
        var videoQuality by remember(tick) { mutableIntStateOf(store.videoQuality.coerceIn(0, 3)) }
        var livePriority by remember(tick) { mutableStateOf(store.livePriority) }
        var autoFrameRate by remember(tick) { mutableStateOf(store.autoFrameRate) }
        var startRetardSec by remember(tick) { mutableIntStateOf(store.startRetardSec) }
        var antiBridage by remember(tick) { mutableStateOf(store.antiBridageShield) }
        var preferHevcEvening by remember(tick) { mutableStateOf(store.preferHevcEvening) }
        var hardwareTunneling by remember(tick) { mutableStateOf(store.hardwareTunneling) }
        var eveningMode by remember(tick) { mutableStateOf(store.eveningMode) }
        var smoothPidSpeed by remember(tick) { mutableStateOf(store.smoothPidSpeed) }
        var autoEveningRetard by remember(tick) { mutableStateOf(store.autoEveningRetard) }
        var reconnectAuto by remember(tick) { mutableStateOf(store.reconnectAuto) }
        var reconnectAttempts by remember(tick) { mutableIntStateOf(store.reconnectAttempts) }
        var videoDecoder by remember(tick) { mutableStateOf(store.videoDecoder) }
        var vodCache by remember(tick) { mutableStateOf(store.vodCache) }
        var cacheSizeBytes by remember(tick) { mutableStateOf(VodCache.size(this)) }

        var audioPassthrough by remember(tick) { mutableStateOf(store.audioPassthrough) }
        var selectSurround by remember(tick) { mutableStateOf(store.selectSurround) }
        var audioDecoder by remember(tick) { mutableStateOf(store.audioDecoder) }
        var skipSec by remember(tick) { mutableIntStateOf(store.skipSec) }

        var epgIntervalHrs by remember(tick) { mutableIntStateOf(store.epgIntervalHrs) }
        var epgDays by remember(tick) { mutableIntStateOf(store.epgDays) }
        var epgStoreDesc by remember(tick) { mutableStateOf(store.epgStoreDesc) }
        var epgOnStart by remember(tick) { mutableStateOf(store.epgOnStart) }
        var epgOnPlaylistChange by remember(tick) { mutableStateOf(store.epgOnPlaylistChange) }

        var zapUpDown by remember(tick) { mutableStateOf(store.zapUpDown) }
        var menuOpensGuide by remember(tick) { mutableStateOf(store.menuOpensGuide) }
        var numericZap by remember(tick) { mutableStateOf(store.numericZap) }
        var searchAllChannels by remember(tick) { mutableStateOf(store.searchAllChannels) }

        var hideAdult by remember(tick) { mutableStateOf(store.hideAdult) }
        var lockAdult by remember(tick) { mutableStateOf(store.lockAdult) }
        var parentalEnabled by remember(tick) { mutableStateOf(store.parentalEnabled) }
        var parentalPinSet by remember(tick) { mutableStateOf(store.parentalPin.isNotBlank()) }

        var dnsMode by remember(tick) { mutableStateOf(store.dnsMode) }
        var dohEnabled by remember(tick) { mutableStateOf(store.dohEnabled) }
        var proxyEnabled by remember(tick) { mutableStateOf(store.proxyEnabled) }
        var proxyType by remember(tick) { mutableStateOf(store.proxyType) }
        var proxyHost by remember(tick) { mutableStateOf(store.proxyHost) }
        var proxyPort by remember(tick) { mutableIntStateOf(store.proxyPort) }
        var showProxyDialog by remember { mutableStateOf(false) }
        var proxyHostInput by remember { mutableStateOf("") }
        var proxyPortInput by remember { mutableStateOf("") }

        var downloadWifiOnly by remember(tick) { mutableStateOf(store.downloadWifiOnly) }
        var vodDeleteAfterWatch by remember(tick) { mutableStateOf(store.vodDeleteAfterWatch) }
        var vodAutoplayNext by remember(tick) { mutableStateOf(store.vodAutoplayNext) }
        var lowEndMode by remember(tick) { mutableStateOf(store.lowEndMode) }
        var ecoMode by remember(tick) { mutableStateOf(store.ecoMode) }

        var showLogsDialog by remember { mutableStateOf(false) }
        var logsContent by remember { mutableStateOf("") }
        var showPinDialog by remember { mutableStateOf(false) }
        var pinInput by remember { mutableStateOf("") }

        val accent = NexoraColors.accentFromId(appAccent)
        val bg = NexoraColors.bgFromTheme(appTheme, oledMode)
        val versionName = remember { Updater.currentVersionName(this) }
        val reserve = LiveDvr.ANTI_CUT_RESERVE_SEC

        if (showProxyDialog) {
            AlertDialog(
                onDismissRequest = { showProxyDialog = false },
                containerColor = NexoraColors.BgSurface,
                title = { Text("Proxy HTTP / SOCKS5", color = NexoraColors.TextPrimary) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            "Contourne le bridage de peering FAI (ex. proxy local, VPS ou passerelle WARP/WireGuard).",
                            color = NexoraColors.TextSecondary,
                            fontSize = 12.sp
                        )
                        NxField(
                            value = proxyHostInput,
                            onValueChange = { proxyHostInput = it },
                            label = "Hôte (IP ou domaine)",
                            accent = accent
                        )
                        NxField(
                            value = proxyPortInput,
                            onValueChange = { proxyPortInput = it.filter(Char::isDigit).take(5) },
                            label = "Port (ex. 1080 ou 8080)",
                            accent = accent
                        )
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        val host = proxyHostInput.trim()
                        val port = proxyPortInput.toIntOrNull()?.coerceIn(0, 65535) ?: 0
                        proxyHost = host
                        proxyPort = port
                        store.proxyHost = host
                        store.proxyPort = port
                        showProxyDialog = false
                        toast(
                            if (host.isNotBlank() && port in 1..65535) "Proxy enregistré : $host:$port"
                            else "Proxy incomplet (désactivé)"
                        )
                    }) { Text("Enregistrer", color = accent) }
                },
                dismissButton = {
                    TextButton(onClick = { showProxyDialog = false }) {
                        Text("Annuler", color = NexoraColors.TextSecondary)
                    }
                }
            )
        }

        if (showLogsDialog) {
            AlertDialog(
                onDismissRequest = { showLogsDialog = false },
                containerColor = NexoraColors.BgSurface,
                title = { Text("Journal de lecture & Diagnostic", color = NexoraColors.TextPrimary) },
                text = {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 380.dp)
                            .verticalScroll(rememberScrollState())
                    ) {
                        Text(
                            logsContent.ifBlank { "(journal vide pour l'instant)" },
                            color = NexoraColors.TextSecondary,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                },
                confirmButton = {
                    TextButton(onClick = { showLogsDialog = false }) {
                        Text("Fermer", color = accent, fontWeight = FontWeight.Bold)
                    }
                }
            )
        }

        if (showPinDialog) {
            AlertDialog(
                onDismissRequest = { showPinDialog = false },
                containerColor = NexoraColors.BgSurface,
                title = { Text("Code PIN parental (4 chiffres)", color = NexoraColors.TextPrimary) },
                text = {
                    NxField(
                        label = "Nouveau PIN",
                        value = pinInput,
                        visualTransformation = PasswordVisualTransformation(),
                        accent = accent
                    ) { next ->
                        if (next.length <= 4 && next.all { it.isDigit() }) pinInput = next
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        if (pinInput.length == 4) {
                            store.parentalPin = pinInput
                            store.parentalEnabled = true
                            parentalPinSet = true
                            parentalEnabled = true
                            showPinDialog = false
                            toast("Code PIN enregistré")
                        } else {
                            toast(getString(R.string.parental_pin_error))
                        }
                    }) { Text("Enregistrer", color = accent, fontWeight = FontWeight.Bold) }
                },
                dismissButton = {
                    TextButton(onClick = { showPinDialog = false }) {
                        Text("Annuler", color = NexoraColors.TextSecondary)
                    }
                }
            )
        }

        val summary = buildString {
            append(store.activePlaylist?.displayName() ?: "Aucune IPTV")
            append(" · ${store.playlists.size} source(s)")
            if (repo.hasChannels) append(" · ${repo.channelCount} chaînes")
            append(" · NovaTV v$versionName")
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(bg)
                .verticalScroll(rememberScrollState())
        ) {
            NexoraHeader(
                icon = Icons.Default.Settings,
                title = "Réglages",
                subtitle = summary,
                accent = accent
            )

            // Bandeau de synchronisation inline (style vionix_native)
            if (syncBanner.isNotBlank()) {
                val isOk = syncBanner.startsWith("✅")
                val isErr = syncBanner.startsWith("❌")
                val tint = when {
                    isOk -> NexoraColors.Green
                    isErr -> NexoraColors.Red
                    else -> accent
                }
                Surface(
                    color = tint.copy(alpha = 0.12f),
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, tint.copy(alpha = 0.4f)),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
                ) {
                    Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (isSyncing) {
                            CircularProgressIndicator(color = tint, strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(10.dp))
                        }
                        Text(syncBanner, color = if (isOk || isErr) tint else NexoraColors.TextPrimary, fontSize = 13.sp)
                    }
                }
            }

            // === PLAYLISTS & IPTV ===
            SettSection("📺  Playlists & IPTV", accent)
            SettAction(
                label = "Ajouter une playlist IPTV",
                subtitle = "Xtream Codes, portail Stalker (MAC) ou URL/fichier M3U",
                icon = Icons.Default.AddCircleOutline,
                iconTint = accent,
                accent = accent,
                modifier = Modifier.focusRequester(firstFocusRequester)
            ) {
                startActivity(Intent(this@PreferencesActivity, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_NEW, true))
            }
            SettAction(
                label = "Gérer mes IPTV",
                subtitle = "Modifier, renommer, activer, importer/exporter JSON & TXT",
                value = store.activePlaylist?.displayName() ?: "Aucune",
                icon = Icons.Default.Tv,
                iconTint = NexoraColors.Orange,
                accent = accent
            ) {
                startActivity(Intent(this@PreferencesActivity, PlaylistsActivity::class.java))
            }
            SettAction(
                label = "Actualiser toutes les listes IPTV",
                subtitle = "Recharge chaînes et guide EPG de chaque source",
                icon = Icons.Default.Refresh,
                iconTint = NexoraColors.Green,
                accent = accent
            ) {
                if (!isSyncing) syncAllPlaylists()
            }

            // === APPARENCE ===
            SettSection("🎨  Apparence", accent)
            val themeOptions = listOf("Sombre", "OLED Noir", "Automatique")
            SettChoice(
                label = "Thème",
                current = when (appTheme) {
                    "oled" -> "OLED Noir"
                    "auto" -> "Automatique"
                    else -> "Sombre"
                },
                options = themeOptions,
                icon = Icons.Default.Palette,
                accent = accent
            ) { pick ->
                val id = when (pick) {
                    "OLED Noir" -> "oled"
                    "Automatique" -> "auto"
                    else -> "dark"
                }
                appTheme = id
                store.appTheme = id
            }
            val accentOptions = listOf("Bleu", "Cyan", "Violet", "Or", "Vert", "Rouge")
            SettChoice(
                label = "Couleur d'accent",
                current = when (appAccent) {
                    "cyan" -> "Cyan"
                    "violet" -> "Violet"
                    "gold" -> "Or"
                    "green" -> "Vert"
                    "red" -> "Rouge"
                    else -> "Bleu"
                },
                options = accentOptions,
                icon = Icons.Default.AutoAwesome,
                accent = accent
            ) { pick ->
                val id = when (pick) {
                    "Cyan" -> "cyan"
                    "Violet" -> "violet"
                    "Or" -> "gold"
                    "Vert" -> "green"
                    "Rouge" -> "red"
                    else -> "blue"
                }
                appAccent = id
                store.appAccent = id
            }
            SettToggle("Mode OLED anti burn-in", oledMode, Icons.Default.NightsStay, accent = accent) {
                oledMode = it
                store.oledMode = it
            }
            SettToggle("Logos des chaînes", showLogos, Icons.Default.Image, "Afficher le logo à côté du nom", accent) {
                showLogos = it
                store.showLogos = it
            }
            SettToggle("Grand texte", bigText, Icons.Default.FormatSize, "Agrandit les libellés de l'interface", accent) {
                bigText = it
                store.bigText = it
            }
            SettToggle("Chaînes en grille", channelGrid, Icons.Default.GridView, "Vignettes au lieu de rangées dans TV", accent) {
                channelGrid = it
                store.channelGrid = it
            }

            // === LECTURE VIDÉO & ANTI-COUPURE ===
            SettSection("▶  Lecture vidéo & Anti-coupure (18h–00h)", accent)
            val retardOptions = START_RETARD_CHOICES.map { sec -> retardChoiceLabel(sec, reserve) }
            SettChoice(
                label = "Retard accepté / Tampon de départ",
                current = retardShortLabel(startRetardSec),
                options = retardOptions,
                icon = Icons.Default.Timer,
                subtitle = "Global (aussi personnalisable chaîne par chaîne dans le lecteur)",
                accent = accent
            ) { pick ->
                val idx = retardOptions.indexOf(pick).coerceAtLeast(0)
                val sec = START_RETARD_CHOICES[idx]
                startRetardSec = sec
                store.startRetardSec = sec
                TimingLog.log("réglage: retard global = ${sec}s")
                toast(
                    if (sec <= 0) "Direct au bord"
                    else "Retard ${retardShortLabel(sec)} (+ ${reserve}s DVR) enregistré"
                )
            }
            val bufferOptions = listOf("30 s", "60 s", "90 s", "120 s")
            SettChoice(
                label = "Buffer anti-coupure",
                current = bufferOptions[bufferLevel.coerceIn(0, 3)],
                options = bufferOptions,
                icon = Icons.Default.Speed,
                accent = accent
            ) { pick ->
                val idx = bufferOptions.indexOf(pick).coerceAtLeast(0)
                bufferLevel = idx
                store.bufferLevel = idx
                TimingLog.log("réglage: buffer anti-coupure = ${bufferOptions[idx]} (réglages)")
                toast(
                    if (eveningMode && idx == 0)
                        "Mode soirée actif : tampon étendu à 90 s (désactivez-le pour 30 s)"
                    else "Buffer ${bufferOptions[idx]} enregistré · appliqué à la prochaine lecture"
                )
            }
            val prioOptions = listOf("Continuité (Recommandé)", "Direct (Faible latence)")
            SettChoice(
                label = "Priorité Live TV",
                current = if (livePriority == "low") prioOptions[1] else prioOptions[0],
                options = prioOptions,
                icon = Icons.Default.PlayArrow,
                accent = accent
            ) { pick ->
                val value = if (pick.startsWith("Direct")) "low" else "stable"
                livePriority = value
                store.livePriority = value
            }
            val qualityOptions = listOf("Automatique", "1080p maximum", "720p maximum", "480p maximum")
            SettChoice(
                label = "Qualité vidéo",
                current = qualityOptions[videoQuality.coerceIn(0, 3)],
                options = qualityOptions,
                icon = Icons.Default.Hd,
                accent = accent
            ) { pick ->
                val idx = qualityOptions.indexOf(pick).coerceAtLeast(0)
                videoQuality = idx
                store.videoQuality = idx
                toast("Appliqué à la prochaine lecture")
            }
            SettToggle(
                "Bouclier Anti-Bridage FAI (Algérie Télécom)",
                antiBridage,
                Icons.Default.Shield,
                "DNS DoH IPv4 + TCP Window Booster (2 Mo Mi Box S)",
                accent
            ) {
                antiBridage = it
                store.antiBridageShield = it
            }
            SettToggle(
                "Mode soirée (amortisseur doux VOD / Live)",
                eveningMode,
                Icons.Default.NightsStay,
                "VOD : 0,95×→0,85× invisible + matelas disque · Live : 0,94×→0,60×",
                accent
            ) {
                eveningMode = it
                store.eveningMode = it
            }
            SettToggle(
                "Régulateur continu PID (0,90× ↔ 1,03×)",
                smoothPidSpeed,
                Icons.Default.Speed,
                "Variation fluide + rattrapage doux dès que le tampon dépasse la cible",
                accent
            ) {
                smoothPidSpeed = it
                store.smoothPidSpeed = it
            }
            SettToggle(
                "Retard Auto Soirée (18h-00h)",
                autoEveningRetard,
                Icons.Default.Timer,
                "Pré-charge élastique jusqu'à 60–90 s dès 18h (départ rapide si ligne libre)",
                accent
            ) {
                autoEveningRetard = it
                store.autoEveningRetard = it
            }
            SettToggle(
                "Préférer HEVC / H.265 en soirée",
                preferHevcEvening,
                Icons.Default.Hd,
                "~40 % de débit en moins à qualité égale (décodage matériel Mi Box S)",
                accent
            ) {
                preferHevcEvening = it
                store.preferHevcEvening = it
            }
            SettToggle(
                "Tunneling matériel (Mi Box S)",
                hardwareTunneling,
                Icons.Default.Build,
                "Décodage direct HDMI (optionnel — désactiver si un flux saccade)",
                accent
            ) {
                hardwareTunneling = it
                store.hardwareTunneling = it
            }
            SettToggle("Auto frame rate", autoFrameRate, Icons.Default.PlayArrow, "Android 11+ uniquement", accent) { on ->
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                    toast("Indisponible avant Android 11")
                } else {
                    autoFrameRate = on
                    store.autoFrameRate = on
                }
            }
            SettToggle("Reconnexion automatique", reconnectAuto, Icons.Default.Refresh, accent = accent) {
                reconnectAuto = it
                store.reconnectAuto = it
            }
            val retryValues = intArrayOf(0, 20, 10, 5, 3)
            val retryLabels = listOf("Illimité (Recommandé)", "20", "10", "5", "3")
            SettChoice(
                label = "Tentatives de reconnexion",
                current = retryLabels[retryValues.indexOf(reconnectAttempts).coerceAtLeast(0)],
                options = retryLabels,
                icon = Icons.Default.Refresh,
                accent = accent
            ) { pick ->
                val idx = retryLabels.indexOf(pick).coerceAtLeast(0)
                reconnectAttempts = retryValues[idx]
                store.reconnectAttempts = retryValues[idx]
            }
            val decIds = listOf(DecoderSelector.MODE_AUTO, DecoderSelector.MODE_HARDWARE, DecoderSelector.MODE_SOFTWARE)
            val decLabels = listOf("Automatique", "Matériel uniquement", "Logiciel uniquement")
            SettChoice(
                label = "Décodeur vidéo",
                current = decLabels[decIds.indexOf(videoDecoder).coerceAtLeast(0)],
                options = decLabels,
                icon = Icons.Default.Build,
                accent = accent
            ) { pick ->
                val id = decIds[decLabels.indexOf(pick).coerceAtLeast(0)]
                videoDecoder = id
                store.videoDecoder = id
            }
            SettToggle(
                "Cache Popcorn (Films & Séries)",
                vodCache,
                Icons.Default.Storage,
                "Blocs de 2 Mo sur disque (plafonné à 350 Mo sur Mi Box S)",
                accent
            ) {
                vodCache = it
                store.vodCache = it
            }
            SettToggle(
                "Mode Mi Box S (mémoire réduite)",
                lowEndMode,
                Icons.Default.Speed,
                "Limite la RAM et le cache flash pour fluidité maximale",
                accent
            ) {
                lowEndMode = it
                store.lowEndMode = it
            }
            SettToggle(
                "Mode économie",
                ecoMode,
                Icons.Default.CleaningServices,
                "Tampon minimal et ralentissement soirée désactivé",
                accent
            ) {
                ecoMode = it
                store.ecoMode = it
            }
            SettAction(
                label = "Vider le cache vidéo (Films & Séries)",
                subtitle = "Taille actuelle : ${formatBytes(cacheSizeBytes)}",
                icon = Icons.Default.Delete,
                iconTint = NexoraColors.Red,
                showChevron = false,
                accent = accent
            ) {
                VodCache.clear(this@PreferencesActivity)
                cacheSizeBytes = 0L
                toast("Cache vidéo vidé")
            }

            // === AUDIO ===
            SettSection("🔊  Audio", accent)
            SettToggle("Audio passthrough", audioPassthrough, Icons.Default.VolumeUp, "Sortie directe vers ampli / barre de son", accent) {
                audioPassthrough = it
                store.audioPassthrough = it
            }
            SettToggle("Piste surround 5.1 par défaut", selectSurround, Icons.Default.SurroundSound, accent = accent) {
                selectSurround = it
                store.selectSurround = it
            }
            SettChoice(
                label = "Décodeur audio",
                current = decLabels[decIds.indexOf(audioDecoder).coerceAtLeast(0)],
                options = decLabels,
                icon = Icons.Default.Build,
                accent = accent
            ) { pick ->
                val id = decIds[decLabels.indexOf(pick).coerceAtLeast(0)]
                audioDecoder = id
                store.audioDecoder = id
            }
            val skipChoices = listOf("5 s", "10 s", "15 s", "30 s", "60 s")
            SettChoice(
                label = "Saut avant / arrière",
                current = "${skipSec} s",
                options = skipChoices,
                icon = Icons.Default.SkipNext,
                accent = accent
            ) { pick ->
                val sec = pick.substringBefore(' ').toIntOrNull() ?: 10
                skipSec = sec
                store.skipSec = sec
            }

            // === GUIDE TV (EPG) ===
            SettSection("📅  Guide des programmes (EPG)", accent)
            val epgIntVals = intArrayOf(0, 3, 6, 12, 24)
            val epgIntLabels = listOf("Désactivé", "Toutes les 3 h", "Toutes les 6 h", "Toutes les 12 h", "Toutes les 24 h")
            SettChoice(
                label = "Intervalle de mise à jour",
                current = epgIntLabels[epgIntVals.indexOf(epgIntervalHrs).coerceAtLeast(0)],
                options = epgIntLabels,
                icon = Icons.Default.Schedule,
                accent = accent
            ) { pick ->
                val v = epgIntVals[epgIntLabels.indexOf(pick).coerceAtLeast(0)]
                epgIntervalHrs = v
                store.epgIntervalHrs = v
            }
            val epgDayVals = intArrayOf(1, 3, 7, 14)
            val epgDayLabels = listOf("1 jour", "3 jours", "7 jours", "14 jours")
            SettChoice(
                label = "Jours passés conservés",
                current = epgDayLabels[epgDayVals.indexOf(epgDays).coerceAtLeast(1)],
                options = epgDayLabels,
                icon = Icons.Default.CalendarMonth,
                accent = accent
            ) { pick ->
                val v = epgDayVals[epgDayLabels.indexOf(pick).coerceAtLeast(1)]
                epgDays = v
                store.epgDays = v
            }
            SettToggle("Mémoriser les descriptions", epgStoreDesc, Icons.Default.Info, accent = accent) {
                epgStoreDesc = it
                store.epgStoreDesc = it
            }
            SettToggle("Mise à jour au démarrage", epgOnStart, Icons.Default.Refresh, accent = accent) {
                epgOnStart = it
                store.epgOnStart = it
            }
            SettToggle("Mise à jour au changement d'IPTV", epgOnPlaylistChange, Icons.Default.SwapVert, accent = accent) {
                epgOnPlaylistChange = it
                store.epgOnPlaylistChange = it
            }
            SettAction("Actualiser le guide EPG maintenant", "Force la synchronisation des programmes", Icons.Default.Refresh, accent, showChevron = false, accent = accent) {
                updateEpg()
            }
            SettAction("Vider le cache EPG", "Dépannage : guide manquant ou vide", Icons.Default.DeleteSweep, NexoraColors.Red, showChevron = false, accent = accent) {
                repo.clearEpg()
                toast("Cache EPG vidé")
            }

            // === ENREGISTREMENTS & RAPPELS ===
            SettSection("⏺  Enregistrements & Rappels", accent)
            SettAction("Dossier d'enregistrement", store.recordingsDir().absolutePath, Icons.Default.Folder, accent, showChevron = false, accent = accent) {
                toast(store.recordingsDir().absolutePath)
            }
            SettAction("Enregistrements programmés", "Voir et modifier les programmations", Icons.Default.Schedule, accent, accent = accent) {
                startActivity(Intent(this@PreferencesActivity, SchedulesActivity::class.java))
            }
            SettAction("Mes enregistrements", "${store.recordings().size} fichier(s)", Icons.Default.FiberManualRecord, NexoraColors.Red, accent = accent) {
                startActivity(Intent(this@PreferencesActivity, RecordingsActivity::class.java))
            }
            SettAction("Mes rappels", "${store.reminders.size} rappel(s) programmé(s)", Icons.Default.Notifications, NexoraColors.Orange, accent = accent) {
                startActivity(Intent(this@PreferencesActivity, RemindersActivity::class.java))
            }

            // === RÉSEAU & DNS STALKER ===
            SettSection("🌐  Réseau & DNS (Anti-Blocage FAI)", accent)
            val dnsIds = listOf("smart", "cloudflare", "google", "quad9", "system")
            val dnsLabels = listOf(
                "DNS Intelligent (Auto-DoH IPv4)",
                "Cloudflare DoH (1.1.1.1)",
                "Google DoH (8.8.8.8)",
                "Quad9 DoH (9.9.9.9)",
                "DNS Système (Box)"
            )
            SettChoice(
                label = "Résolveur DNS IPTV / Stalker",
                current = dnsLabels[dnsIds.indexOf(dnsMode).coerceAtLeast(0)],
                options = dnsLabels,
                icon = Icons.Default.Dns,
                subtitle = "Contourne le blocage/poisoning DNS d'Algérie Télécom",
                accent = accent
            ) { pick ->
                val id = dnsIds[dnsLabels.indexOf(pick).coerceAtLeast(0)]
                dnsMode = id
                store.dnsMode = id
                dohEnabled = id != "system"
                store.dohEnabled = dohEnabled
                Doh.clearCache()
                toast("DNS configuré : $pick")
            }
            SettToggle(
                "Proxy HTTP / SOCKS5 (anti-bridage)",
                proxyEnabled,
                Icons.Default.Security,
                "Optionnel · actif immédiatement · compatible WireGuard / WARP système",
                accent
            ) {
                proxyEnabled = it
                store.proxyEnabled = it
            }
            if (proxyEnabled) {
                val proxyTypes = listOf("HTTP", "SOCKS5")
                SettChoice(
                    label = "Type de proxy",
                    current = if (proxyType == "socks") "SOCKS5" else "HTTP",
                    options = proxyTypes,
                    icon = Icons.Default.Wifi,
                    accent = accent
                ) { pick ->
                    val id = if (pick == "SOCKS5") "socks" else "http"
                    proxyType = id
                    store.proxyType = id
                }
                val proxySummary = if (proxyHost.isNotBlank() && proxyPort in 1..65535) {
                    "${proxyType.uppercase(Locale.ROOT)} · $proxyHost:$proxyPort"
                } else {
                    "Non configuré — appuyez pour saisir hôte et port"
                }
                SettAction(
                    label = "Adresse & port du proxy",
                    subtitle = proxySummary,
                    icon = Icons.Default.Settings,
                    iconTint = accent,
                    accent = accent
                ) {
                    proxyHostInput = proxyHost
                    proxyPortInput = if (proxyPort > 0) proxyPort.toString() else ""
                    showProxyDialog = true
                }
            }

            // === TÉLÉCOMMANDE & CONTRÔLES ===
            SettSection("🎮  Télécommande & Contrôles", accent)
            SettToggle("Zapping avec Haut / Bas", zapUpDown, Icons.Default.SwapVert, accent = accent) {
                zapUpDown = it
                store.zapUpDown = it
            }
            SettToggle("Touche MENU ouvre le guide", menuOpensGuide, Icons.Default.Menu, accent = accent) {
                menuOpensGuide = it
                store.menuOpensGuide = it
            }
            SettToggle("Zapping numérique (0-9)", numericZap, Icons.Default.Pin, accent = accent) {
                numericZap = it
                store.numericZap = it
            }
            SettToggle("Recherche dans toutes les chaînes", searchAllChannels, Icons.Default.Search, accent = accent) {
                searchAllChannels = it
                store.searchAllChannels = it
            }

            // === CONTRÔLE PARENTAL ===
            SettSection("🔒  Contrôle parental", accent)
            SettToggle("Cacher le contenu adulte (+18)", hideAdult, Icons.Default.VisibilityOff, accent = accent) {
                hideAdult = it
                store.hideAdult = it
            }
            SettToggle("Verrouiller le contenu adulte", lockAdult, Icons.Default.Lock, accent = accent) {
                lockAdult = it
                store.lockAdult = it
            }
            SettToggle("Contrôle parental actif", parentalEnabled, Icons.Default.Security, accent = accent) { on ->
                if (on && !parentalPinSet) {
                    pinInput = ""
                    showPinDialog = true
                } else {
                    parentalEnabled = on
                    store.parentalEnabled = on
                }
            }
            SettAction(
                label = if (parentalPinSet) "Modifier le code PIN" else "Créer un code PIN",
                value = if (parentalPinSet) "Défini" else "Non défini",
                icon = Icons.Default.Key,
                iconTint = NexoraColors.Orange,
                accent = accent
            ) {
                pinInput = ""
                showPinDialog = true
            }
            SettAction("Chaînes et catégories verrouillées", "Choisir ce qui demande le PIN", Icons.Default.Lock, NexoraColors.Orange, accent = accent) {
                startActivity(Intent(this@PreferencesActivity, LockPickerActivity::class.java))
            }

            // === TÉLÉCHARGEMENTS HORS-LIGNE ===
            SettSection("⬇  Téléchargements hors-ligne", accent)
            SettToggle("Wi-Fi uniquement", downloadWifiOnly, Icons.Default.Wifi, accent = accent) {
                downloadWifiOnly = it
                store.downloadWifiOnly = it
            }
            SettToggle("Supprimer après lecture", vodDeleteAfterWatch, Icons.Default.Delete, accent = accent) {
                vodDeleteAfterWatch = it
                store.vodDeleteAfterWatch = it
            }
            SettToggle("Épisode suivant automatique", vodAutoplayNext, Icons.Default.SkipNext, accent = accent) {
                vodAutoplayNext = it
                store.vodAutoplayNext = it
            }
            SettAction(
                label = "Espace de stockage hors-ligne",
                subtitle = "${formatBytes(OfflineDownloads.cacheSizeBytes(this@PreferencesActivity))} utilisés · ${formatBytes(OfflineDownloads.freeSpaceBytes(this@PreferencesActivity))} libres",
                icon = Icons.Default.CloudDownload,
                iconTint = accent,
                accent = accent
            ) {
                downloadStorageDialog()
            }

            // === DIAGNOSTIC & LOGS ===
            SettSection("📋  Diagnostic & Logs de streaming", accent)
            SettAction("Consulter les logs de lecture", "Débit, tampon, coupures et codes HTTP", Icons.Default.Info, NexoraColors.Cyan, accent = accent) {
                logsContent = TimingLog.snapshot(this@PreferencesActivity).takeLast(20_000)
                showLogsDialog = true
            }
            SettAction("Santé du fournisseur", "Analyse des coupures par hôte et par heure", Icons.Default.Speed, NexoraColors.Green, accent = accent) {
                val report = ProviderHealth.analyze(TimingLog.read(this@PreferencesActivity))
                logsContent = ProviderHealth.format(report)
                showLogsDialog = true
            }
            SettAction("Exporter le journal", "Écrit un fichier daté dans Download et propose le partage", Icons.Default.Folder, NexoraColors.Cyan, accent = accent) {
                val export = TimingLog.export(
                    this@PreferencesActivity,
                    TimingLog.header(this@PreferencesActivity, repo.channelCount)
                )
                val share = TimingLog.shareIntent(export)
                if (share != null) {
                    runCatching { startActivity(share) }
                        .onFailure { toast("Journal écrit dans ${export.displayPath}") }
                } else {
                    toast("Journal écrit dans ${export.displayPath}")
                }
            }
            SettAction(
                label = "Où est le journal ?",
                subtitle = TimingLog.journalLocation(this@PreferencesActivity),
                icon = Icons.Default.Folder,
                iconTint = NexoraColors.Cyan,
                showChevron = false,
                accent = accent
            ) {
                toast(TimingLog.journalLocation(this@PreferencesActivity))
            }

            // === SAUVEGARDE & MISES À JOUR ===
            SettSection("💾  Sauvegarde & Mises à jour", accent)
            SettAction("Exporter une sauvegarde (ZIP)", "Playlists, réglages, favoris et guide", Icons.Default.Upload, NexoraColors.Green, accent = accent) {
                runCatching { createBackup.launch("novatv_backup.zip") }.onFailure { toast("Sélecteur indisponible") }
            }
            SettAction("Importer une sauvegarde (ZIP)", "Restaure une archive existante", Icons.Default.Download, NexoraColors.Orange, accent = accent) {
                runCatching { openBackup.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) }.onFailure { toast("Sélecteur indisponible") }
            }
            SettAction("Vérifier les mises à jour", "Version installée : v$versionName", Icons.Default.SystemUpdate, accent, accent = accent) {
                checkUpdate()
            }
            SettAction("Vider le cache complet", "Chaînes, guide et catalogue seront rechargés", Icons.Default.CleaningServices, NexoraColors.Red, showChevron = false, accent = accent) {
                repo.clearCache()
                toast(getString(R.string.cache_cleared))
            }

            // === À PROPOS ===
            SettSection("ℹ  À propos", accent)
            Surface(
                color = NexoraColors.BgCard,
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, NexoraColors.GlassBorder),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)
            ) {
                Column(Modifier.padding(16.dp)) {
                    Text("NovaTV", color = accent, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(4.dp))
                    Text("Version $versionName — Anti-Bridage 18h-00h & Mi Box S", color = NexoraColors.TextPrimary, fontSize = 12.5.sp)
                    Text("Moteurs : LiveDvr + PopcornProxy + EveningShield + DoH IPv4", color = NexoraColors.TextSecondary, fontSize = 11.5.sp)
                }
            }
            Spacer(Modifier.height(36.dp))
        }
    }

    private fun syncAllPlaylists() {
        val ids = repo.store.playlists.map { it.id }
        if (ids.isEmpty()) {
            toast("Aucune IPTV enregistrée")
            return
        }
        val previousId = repo.store.activePlaylistId
        syncing.value = true
        syncBanner.value = "Synchronisation de ${ids.size} liste(s)…"
        lifecycleScope.launch {
            var ok = 0
            var fail = 0
            ids.forEachIndexed { idx, id ->
                repo.store.activatePlaylist(id)
                repo.resetMemory()
                withContext(Dispatchers.IO) { repo.loadFromCache() }
                val res = repo.refresh(includeEpg = repo.store.epgOnPlaylistChange) { status ->
                    runOnUiThread { syncBanner.value = "(${idx + 1}/${ids.size}) $status" }
                }
                if (res.isSuccess) ok++ else fail++
            }
            if (previousId.isNotBlank() && repo.store.playlists.any { it.id == previousId }) {
                repo.store.activatePlaylist(previousId)
                repo.resetMemory()
                withContext(Dispatchers.IO) { repo.loadFromCache() }
            }
            syncing.value = false
            syncBanner.value = if (fail == 0) "✅ $ok liste(s) synchronisée(s)" else "❌ $ok réussie(s) · $fail en échec"
            refreshTick.intValue++
        }
    }

    private fun updateEpg() {
        lifecycleScope.launch {
            toast("Mise à jour du guide EPG…")
            repo.refresh(includeEpg = true) {}
            toast("${repo.epg.size} sources EPG chargées")
            refreshTick.intValue++
        }
    }

    private fun checkUpdate() {
        lifecycleScope.launch {
            toast("Vérification des mises à jour…")
            val result = Updater.check(this@PreferencesActivity)
            result.onSuccess { info ->
                if (info == null) {
                    toast("NovaTV est à jour (${Updater.currentVersionName(this@PreferencesActivity)})")
                } else {
                    AlertDialog.Builder(this@PreferencesActivity)
                        .setTitle("Mise à jour ${info.versionName}")
                        .setMessage((if (info.changelog.isNotBlank()) info.changelog + "\n\n" else "") + "Télécharger et installer ?")
                        .setPositiveButton("Mettre à jour") { _, _ ->
                            lifecycleScope.launch {
                                toast("Téléchargement…")
                                Updater.download(this@PreferencesActivity, info.apkUrl)
                                    .onSuccess { file -> Updater.install(this@PreferencesActivity, file) }
                                    .onFailure { err -> toast("Erreur : ${err.message}") }
                            }
                        }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                }
            }.onFailure { err -> toast("Vérification impossible : ${err.message}") }
        }
    }

    private fun downloadStorageDialog() {
        val downloads = OfflineDownloads.allDownloads(this).sortedByDescending {
            if (it.contentLength > 0L) it.contentLength else it.getBytesDownloaded()
        }
        if (downloads.isEmpty()) {
            toast("Aucun téléchargement hors-ligne")
            return
        }
        val labels = downloads.map { dl ->
            val sz = if (dl.contentLength > 0L) dl.contentLength else dl.getBytesDownloaded()
            "${dl.request.id} · ${formatBytes(sz)}"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Téléchargements hors-ligne")
            .setItems(labels) { _, which ->
                val dl = downloads[which]
                OfflineDownloads.remove(this, dl.request.id)
                toast("Téléchargement supprimé")
                refreshTick.intValue++
            }
            .setNegativeButton("Fermer", null)
            .show()
    }

    private fun retardShortLabel(sec: Int): String = when {
        sec <= 0 -> "Aucun"
        sec == 60 -> "1 min"
        sec == 90 -> "1 min 30"
        else -> "$sec s"
    }

    private fun retardChoiceLabel(sec: Int, reserve: Int): String = when (sec) {
        0 -> "Aucun (direct au bord)"
        10 -> "10 s (+ $reserve s DVR) · rapide"
        20 -> "20 s (+ $reserve s DVR) · équilibré"
        30 -> "30 s (+ $reserve s DVR) · conseillé le soir"
        40 -> "40 s (+ $reserve s DVR) · stable"
        60 -> "1 min (+ $reserve s DVR) · anti-coupure fort"
        90 -> "1 min 30 (+ $reserve s DVR) · ultra anti-coupure"
        else -> "$sec s"
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1024L * 1024L * 1024L -> String.format(Locale.FRANCE, "%.1f Go", bytes / 1024.0 / 1024.0 / 1024.0)
        bytes >= 1024L * 1024L -> String.format(Locale.FRANCE, "%.0f Mo", bytes / 1024.0 / 1024.0)
        else -> "${bytes / 1024} Ko"
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
}
