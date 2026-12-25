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
import com.novatv.player.util.TimingLog

/**
 * Page d'accueil : c'est le premier écran après le choix du profil. Elle
 * affiche le menu principal à gauche, le film à l'affiche et les rangées
 * choisies dans « Personnaliser les lignes ».
 */
class HomeActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        TimingLog.ensureDownloadPermission(this)
        setContent {
            val activity = this
            val vm: HomeViewModel = viewModel()
            val stateHolder = vm.state.collectAsState()
            val state by stateHolder
            val selectedMovieGenreHolder = vm.selectedRandomMovieGenre.collectAsState()
            val selectedMovieGenre by selectedMovieGenreHolder
            val selectedSeriesGenreHolder = vm.selectedRandomSeriesGenre.collectAsState()
            val selectedSeriesGenre by selectedSeriesGenreHolder
            val showExit = androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
            androidx.compose.runtime.LaunchedEffect(Unit) { vm.load() }
            // Au retour dans l'application, un quart d'heure a pu passer
            // pendant que l'appareil était en veille : on renouvelle alors
            // les rangées tout de suite.
            androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
                vm.refreshIfNewSlot()
                // Met à jour les chaînes récentes (une chaîne vient peut-être
                // d'être regardée ou retirée).
                vm.refreshRecentChannels()
                // Retour de l'écran TV ou d'un autre écran : si le direct de
                // l'accueil est vide alors que les chaînes sont maintenant
                // disponibles (playlist téléchargée entre-temps), on recharge.
                val live = stateHolder.value.rails.firstOrNull { it.id == "live" }
                if (!stateHolder.value.loading && stateHolder.value.hasSource &&
                    live?.cards.isNullOrEmpty()
                ) {
                    vm.load()
                }
                onPauseOrDispose { }
            }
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
                                intent.putExtra(
                                    PlayerActivity.EXTRA_LIST_KEY,
                                    if (ch.group.isNotBlank()) "g:${ch.group}" else "all"
                                )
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
                        onRecentChannelRemove = { id -> vm.removeRecentChannel(id) },
                        onBack = { showExit.value = true },
                        onRetry = { vm.load() },
                        onAddSource = {
                            activity.startActivity(Intent(activity, SettingsActivity::class.java))
                        },
                        rotatingMovies = state.rotatingMovies,
                        rotatingSeries = state.rotatingSeries,
                        selectedRandomMovieGenreKey = selectedMovieGenre.key,
                        selectedRandomSeriesGenreKey = selectedSeriesGenre.key,
                        onRandomMovieGenreSelect = { vm.selectRandomMovieGenre(it) },
                        onRandomMovieRefresh = { vm.triggerRandomMoviesRefresh() },
                        onRandomSeriesGenreSelect = { vm.selectRandomSeriesGenre(it) },
                        onRandomSeriesRefresh = { vm.triggerRandomSeriesRefresh() },
                        stateProvider = { stateHolder.value },
                        movieGenreKeyProvider = { selectedMovieGenreHolder.value.key },
                        seriesGenreKeyProvider = { selectedSeriesGenreHolder.value.key }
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

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        TimingLog.onDownloadPermissionResult(this, requestCode, grantResults)
    }
}
