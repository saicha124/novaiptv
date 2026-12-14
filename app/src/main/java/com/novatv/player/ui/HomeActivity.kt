package com.novatv.player.ui

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import androidx.compose.runtime.getValue
import androidx.lifecycle.viewmodel.compose.viewModel
import com.novatv.player.ui.home.HomeColors
import com.novatv.player.ui.home.HomeScreen
import com.novatv.player.ui.home.HomeViewModel
import com.novatv.player.ui.tv.openSidebarDestination

/**
 * Page d'accueil : c'est le premier écran après le choix du profil. Elle
 * affiche le menu principal à gauche, le film à l'affiche et les rangées
 * choisies dans « Personnaliser les lignes ».
 */
class HomeActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val activity = this
            val vm: HomeViewModel = viewModel()
            val state by vm.state.collectAsState()
            val rotatingMovies by vm.rotatingMovies.collectAsState()
            val rotatingSeries by vm.rotatingSeries.collectAsState()
            val selectedMovieGenre by vm.selectedRandomMovieGenre.collectAsState()
            val selectedSeriesGenre by vm.selectedRandomSeriesGenre.collectAsState()
            val showExit = androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
            androidx.compose.runtime.LaunchedEffect(Unit) { vm.load() }
            MaterialTheme {
                Surface(color = HomeColors.Bg) {
                    androidx.compose.foundation.layout.Box(modifier = Modifier.fillMaxSize()) {
                        HomeScreen(
                            state = state,
                        // Même menu que l'écran TV : mêmes icônes, mêmes
                        // libellés et mêmes destinations.
                        onNavigate = { key -> openSidebarDestination(activity, key) },
                        onCardClick = { card ->
                            card.vodItem?.let { item ->
                                val intent = Intent(activity, VodDetailActivity::class.java)
                                intent.putExtra(VodDetailActivity.EXTRA_ITEM, item)
                                activity.startActivity(intent)
                            }
                            card.channel?.let { ch ->
                                val intent = Intent(activity, PlayerActivity::class.java)
                                intent.putExtra(PlayerActivity.EXTRA_CHANNEL_ID, ch.id)
                                intent.putExtra(PlayerActivity.EXTRA_LIST_KEY, "all")
                                activity.startActivity(intent)
                            }
                        },
                        onFeaturedClick = {
                            state.featured?.vodItem?.let { item ->
                                val intent = Intent(activity, VodDetailActivity::class.java)
                                intent.putExtra(VodDetailActivity.EXTRA_ITEM, item)
                                activity.startActivity(intent)
                            }
                        },
                        onMix = { vm.mix() },
                        onRailHidden = { id, hidden -> vm.setRailHidden(id, hidden) },
                        onBack = { showExit.value = true },
                        rotatingMovies = rotatingMovies,
                        rotatingSeries = rotatingSeries,
                        selectedRandomMovieGenreKey = selectedMovieGenre.key,
                        selectedRandomSeriesGenreKey = selectedSeriesGenre.key,
                        onRandomMovieGenreSelect = { vm.selectRandomMovieGenre(it) },
                        onRandomMovieRefresh = { vm.triggerRandomMoviesRefresh() },
                        onRandomSeriesGenreSelect = { vm.selectRandomSeriesGenre(it) },
                        onRandomSeriesRefresh = { vm.triggerRandomSeriesRefresh() }
                        )
                        if (showExit.value) {
                            androidx.compose.material3.AlertDialog(
                                onDismissRequest = { showExit.value = false },
                                title = { androidx.compose.material3.Text("Quitter NovaTV ?") },
                                text = { androidx.compose.material3.Text("Voulez-vous vraiment fermer l'application ?") },
                                confirmButton = {
                                    androidx.compose.material3.TextButton(onClick = { activity.finishAffinity() }) {
                                        androidx.compose.material3.Text("Quitter")
                                    }
                                },
                                dismissButton = {
                                    androidx.compose.material3.TextButton(onClick = { showExit.value = false }) {
                                        androidx.compose.material3.Text("Rester")
                                    }
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}
