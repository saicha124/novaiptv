package com.novatv.player.ui

import android.app.PictureInPictureParams
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.util.Rational
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.material3.Surface
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewmodel.compose.viewModel
import com.novatv.player.App
import com.novatv.player.ui.tv.TvColors
import com.novatv.player.ui.tv.TvScreen
import com.novatv.player.ui.tv.TvViewModel
import com.novatv.player.ui.tv.openSidebarDestination
import com.novatv.player.util.TimingLog
import kotlinx.coroutines.launch

class TvActivity : ComponentActivity() {
    private var isPip by mutableStateOf(false)
    private var reloadTick by mutableStateOf(0)
    private var resumedOnce = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        TimingLog.log("tv: écran ouvert (onCreate)")
        TimingLog.ensureDownloadPermission(this)
        setContent {
            val vm: TvViewModel = viewModel()
            val state by vm.state.collectAsState()
            androidx.compose.runtime.LaunchedEffect(reloadTick) {
                TimingLog.log("tv: demande de chargement · tick=$reloadTick")
                vm.load()
            }
            val scope = rememberCoroutineScope()
            MaterialTheme {
                Surface(color = TvColors.Bg) {
                    TvScreen(
                        state = state,
                        onGroupSelect = { vm.selectGroup(it) },
                        onChannelClick = { ch ->
                            val intent = Intent(this@TvActivity, PlayerActivity::class.java)
                            intent.putExtra(PlayerActivity.EXTRA_CHANNEL_ID, ch.id)
                            intent.putExtra(PlayerActivity.EXTRA_LIST_KEY, "all")
                            startActivity(intent)
                        },
                        onNavigate = { key ->
                            if (key == "home") finish()
                            else openSidebarDestination(this, key)
                        },
                        onHomeClick = { finish() },
                        onBack = { finish() },
                        isPipMode = isPip,
                        programAt = { ch -> vm.programAt(ch) },
                        nextProgram = { ch -> vm.nextProgram(ch) },
                        onEnterPip = { enterPip() },
                        onPlayingChannelChange = { ch -> scope.launch { } },
                        onToggleFavorite = { id -> vm.toggleFavorite(id) },
                        onToggleGroup = { name -> vm.toggleGroupHidden(name) },
                        onPlaylistSelect = { id -> vm.selectPlaylist(id) },
                        onPlaylistDelete = { id -> vm.deletePlaylist(id) },
                        onManagePlaylists = { openSidebarDestination(this, "sources") }
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Retour des écrans Playlists / Réglages : on relit les playlists et
        // les chaînes pour afficher tout de suite une IPTV ajoutée ou changée.
        if (resumedOnce) {
            TimingLog.log("tv: retour sur l'écran · rechargement (tick=${reloadTick + 1})")
            reloadTick++
        } else resumedOnce = true
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        isPip = isInPictureInPictureMode
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        TimingLog.onDownloadPermissionResult(this, requestCode, grantResults)
    }

    private fun enterPip() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.O) return
        if (repo().store.ecoMode) return
        val params = PictureInPictureParams.Builder()
            .setAspectRatio(Rational(16, 9))
            .build()
        val ok = runCatching { enterPictureInPictureMode(params) }.getOrDefault(false)
        if (ok) isPip = true
    }

    private fun repo() = (application as App).repo
}