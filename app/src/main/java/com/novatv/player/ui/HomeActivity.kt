package com.novatv.player.ui

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.lifecycle.viewmodel.compose.viewModel
import com.novatv.player.model.VodItem
import com.novatv.player.ui.home.HomeColors
import com.novatv.player.ui.home.HomeScreen
import com.novatv.player.ui.home.HomeViewModel

class HomeActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val vm: HomeViewModel = viewModel()
            val state by vm.state.collectAsState()
            androidx.compose.runtime.LaunchedEffect(Unit) { vm.load() }
            MaterialTheme {
                Surface(color = HomeColors.Bg) {
                    HomeScreen(
                        state = state,
                        onHomeClick = {},
                        onTvClick = { startActivity(Intent(this, TvActivity::class.java)) },
                        onMoviesClick = { startActivity(Intent(this, VodActivity::class.java).putExtra("kind", VodItem.KIND_MOVIE)) },
                        onSeriesClick = { startActivity(Intent(this, VodActivity::class.java).putExtra("kind", VodItem.KIND_SERIES)) },
                        onDownloadsClick = { startActivity(Intent(this, MainActivity::class.java)) },
                        onSettingsClick = { startActivity(Intent(this, SettingsActivity::class.java)) },
                        onBack = { finish() }
                    )
                }
            }
        }
    }
}