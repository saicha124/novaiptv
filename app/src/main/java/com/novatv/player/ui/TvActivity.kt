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
import com.novatv.player.model.VodItem
import com.novatv.player.ui.tv.TvColors
import com.novatv.player.ui.tv.TvScreen
import com.novatv.player.ui.tv.TvViewModel
import kotlinx.coroutines.launch

class TvActivity : ComponentActivity() {
    private var isPip by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val vm: TvViewModel = viewModel()
            val state by vm.state.collectAsState()
            androidx.compose.runtime.LaunchedEffect(Unit) { vm.load() }
            val scope = rememberCoroutineScope()
            val repo = (application as App).repo
            MaterialTheme {
                Surface(color = TvColors.Bg) {
                    TvScreen(
                        state = state,
                        onGroupSelect = { vm.selectGroup(it) },
                        onChannelClick = { ch ->
                            scope.launch {
                                val url = repo.streamUrl(ch)
                                val intent = Intent(this@TvActivity, PlayerActivity::class.java)
                                intent.putExtra(PlayerActivity.EXTRA_URL, url)
                                intent.putExtra(PlayerActivity.EXTRA_TITLE, ch.name)
                                startActivity(intent)
                            }
                        },
                        onNavigate = { key ->
                            when (key) {
                                "home" -> finish()
                                "movies" -> startActivity(Intent(this, VodActivity::class.java).putExtra(VodActivity.EXTRA_KIND, VodItem.KIND_MOVIE))
                                "series" -> startActivity(Intent(this, VodActivity::class.java).putExtra(VodActivity.EXTRA_KIND, VodItem.KIND_SERIES))
                                "downloads" -> startActivity(Intent(this, MainActivity::class.java))
                                "settings" -> startActivity(Intent(this, PreferencesActivity::class.java))
                            }
                        },
                        onHomeClick = { finish() },
                        onBack = { finish() },
                        isPipMode = isPip,
                        programsFor = { ch -> vm.programsFor(ch) },
                        programAt = { ch -> vm.programAt(ch) },
                        nextProgram = { ch -> vm.nextProgram(ch) },
                        onEnterPip = { enterPip() },
                        onPlayingChannelChange = { ch -> scope.launch { } }
                    )
                }
            }
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        isPip = isInPictureInPictureMode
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