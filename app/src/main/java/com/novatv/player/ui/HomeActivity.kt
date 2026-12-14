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

/**
 * Page d'accueil : c'est le premier écran après le choix du profil. Elle
 * affiche le menu principal à gauche, le film à l'affiche et les rangées
 * choisies dans « Personnaliser les lignes ».
 */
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
                        onNavigate = { key ->
                            when (key) {
                                "home" -> { /* déjà ici */ }
                                "tv" -> startActivity(Intent(this, MainActivity::class.java))
                                "guide" -> startActivity(Intent(this, GuideActivity::class.java))
                                "movies" -> startActivity(
                                    Intent(this, VodActivity::class.java)
                                        .putExtra(VodActivity.EXTRA_KIND, VodItem.KIND_MOVIE)
                                )
                                "series" -> startActivity(
                                    Intent(this, VodActivity::class.java)
                                        .putExtra(VodActivity.EXTRA_KIND, VodItem.KIND_SERIES)
                                )
                                "myList" -> startActivity(
                                    Intent(this, VodActivity::class.java)
                                        .putExtra(VodActivity.EXTRA_KIND, VodItem.KIND_MOVIE)
                                        .putExtra(VodActivity.EXTRA_CATEGORY, VodActivity.CATEGORY_MYLIST)
                                )
                                "replay" -> startActivity(Intent(this, ReplayActivity::class.java))
                                "multi" -> startActivity(Intent(this, MultiScreenActivity::class.java))
                                "recordings" -> startActivity(Intent(this, RecordingsActivity::class.java))
                                "downloads" -> startActivity(Intent(this, MainActivity::class.java))
                                "sources" -> startActivity(Intent(this, PlaylistsActivity::class.java))
                                "search" -> startActivity(Intent(this, SearchActivity::class.java))
                                "discovery" -> startActivity(Intent(this, DiscoveryActivity::class.java))
                                "settings" -> startActivity(Intent(this, PreferencesActivity::class.java))
                            }
                        },
                        onCardClick = { card ->
                            card.vodItem?.let { item ->
                                val intent = Intent(this, VodDetailActivity::class.java)
                                intent.putExtra(VodDetailActivity.EXTRA_ITEM, item)
                                startActivity(intent)
                            }
                            card.channel?.let { ch ->
                                val intent = Intent(this, PlayerActivity::class.java)
                                intent.putExtra(PlayerActivity.EXTRA_CHANNEL_ID, ch.id)
                                intent.putExtra(PlayerActivity.EXTRA_LIST_KEY, "all")
                                startActivity(intent)
                            }
                        },
                        onFeaturedClick = {
                            state.featured?.vodItem?.let { item ->
                                val intent = Intent(this, VodDetailActivity::class.java)
                                intent.putExtra(VodDetailActivity.EXTRA_ITEM, item)
                                startActivity(intent)
                            }
                        },
                        onMix = { vm.mix() },
                        onRailHidden = { id, hidden -> vm.setRailHidden(id, hidden) },
                        onBack = { finish() }
                    )
                }
            }
        }
    }
}
