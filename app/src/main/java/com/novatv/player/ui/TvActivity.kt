package com.novatv.player.ui

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.novatv.player.model.VodItem
import com.novatv.player.ui.tv.TvColors
import com.novatv.player.ui.tv.TvScreen
import com.novatv.player.ui.tv.TvViewModel
import kotlinx.coroutines.launch

class TvActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val vm: TvViewModel = viewModel()
            val state by vm.state.collectAsState()
            androidx.compose.runtime.LaunchedEffect(Unit) { vm.load() }
            val scope = rememberCoroutineScope()
            MaterialTheme {
                Surface(color = TvColors.Bg) {
                    TvScreen(
                        state = state,
                        onGroupSelect = { vm.selectGroup(it) },
                        onChannelClick = { ch ->
                            scope.launch {
                                val url = (application as com.novatv.player.App).repo.streamUrl(ch)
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
                        onBack = { finish() }
                    )
                }
            }
        }
    }
}