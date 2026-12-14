package com.novatv.player.ui.tv

import android.app.Activity
import android.content.Intent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.LocalMovies
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.ViewList
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.Nightlife
import androidx.compose.material.icons.filled.AccessTime
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.PlaylistAdd
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.HelpOutline
import androidx.compose.material.icons.filled.Spa
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.novatv.player.model.VodItem
import com.novatv.player.ui.GuideActivity
import com.novatv.player.ui.MainActivity
import com.novatv.player.ui.MultiScreenActivity
import com.novatv.player.ui.PlaylistsActivity
import com.novatv.player.ui.PreferencesActivity
import com.novatv.player.ui.ProfileActivity
import com.novatv.player.ui.RecordingsActivity
import com.novatv.player.ui.SearchActivity
import com.novatv.player.ui.VodActivity

data class SidebarItem(val label: String, val icon: ImageVector, val key: String)

val SIDEBAR_ITEMS = listOf(
    SidebarItem("Accueil", Icons.Default.Home, "home"),
    SidebarItem("TV", Icons.Default.Tv, "tv"),
    SidebarItem("Films", Icons.Default.Movie, "movies"),
    SidebarItem("Séries", Icons.Default.LocalMovies, "series"),
    SidebarItem("Favoris", Icons.Default.Star, "favorites"),
    SidebarItem("Ma liste", Icons.Default.BookmarkBorder, "mylist"),
    SidebarItem("Bouquet", Icons.Default.ViewList, "bouquet"),
    SidebarItem("Mosaïque", Icons.Default.Dashboard, "mosaic"),
    SidebarItem("Soirée TV", Icons.Default.Nightlife, "evening"),
    SidebarItem("Maintenant", Icons.Default.AccessTime, "now"),
    SidebarItem("Guide", Icons.Default.DateRange, "guide"),
    SidebarItem("Historique", Icons.Default.History, "history"),
    SidebarItem("Recherche", Icons.Default.Search, "search"),
    SidebarItem("Comptes", Icons.Default.AccountCircle, "accounts"),
    SidebarItem("Sources IPTV", Icons.Default.PlaylistAdd, "sources"),
    SidebarItem("Téléchargements", Icons.Default.Download, "downloads"),
    SidebarItem("Enregistrements", Icons.Default.FiberManualRecord, "recordings"),
    SidebarItem("Paramètres", Icons.Default.Settings, "settings"),
    SidebarItem("Aide", Icons.Default.HelpOutline, "help"),
    SidebarItem("Ambiance", Icons.Default.Spa, "ambiance")
)

/**
 * Ouvre l'écran d'une entrée du menu principal.
 *
 * Le même code sert à l'accueil et à l'écran TV : une entrée a donc partout
 * la même icône, le même libellé et la même fonction. Renvoie false quand
 * l'entrée n'ouvre rien de nouveau (« Accueil », déjà affiché).
 */
fun openSidebarDestination(activity: Activity, key: String): Boolean {
    val intent: Intent = when (key) {
        "home" -> return false
        // Ces entrées restent sur l'écran TV, qui montre bouquets, catégories
        // et programmes du moment.
        "tv", "bouquet", "now", "evening", "history" ->
            Intent(activity, MainActivity::class.java)
        "movies" -> Intent(activity, VodActivity::class.java)
            .putExtra(VodActivity.EXTRA_KIND, VodItem.KIND_MOVIE)
        "series" -> Intent(activity, VodActivity::class.java)
            .putExtra(VodActivity.EXTRA_KIND, VodItem.KIND_SERIES)
        "favorites" -> Intent(activity, VodActivity::class.java)
            .putExtra(VodActivity.EXTRA_KIND, VodItem.KIND_MOVIE)
            .putExtra(VodActivity.EXTRA_CATEGORY, VodActivity.CATEGORY_FAVORITES)
        "mylist" -> Intent(activity, VodActivity::class.java)
            .putExtra(VodActivity.EXTRA_KIND, VodItem.KIND_MOVIE)
            .putExtra(VodActivity.EXTRA_CATEGORY, VodActivity.CATEGORY_MYLIST)
        "downloads" -> Intent(activity, VodActivity::class.java)
            .putExtra(VodActivity.EXTRA_KIND, VodItem.KIND_MOVIE)
            .putExtra(VodActivity.EXTRA_CATEGORY, VodActivity.CATEGORY_DOWNLOADS)
        "mosaic" -> Intent(activity, MultiScreenActivity::class.java)
        "guide" -> Intent(activity, GuideActivity::class.java)
        "search" -> Intent(activity, SearchActivity::class.java)
        "accounts" -> Intent(activity, ProfileActivity::class.java)
        "sources" -> Intent(activity, PlaylistsActivity::class.java)
        "recordings" -> Intent(activity, RecordingsActivity::class.java)
        else -> Intent(activity, PreferencesActivity::class.java)
    }
    activity.startActivity(intent)
    return true
}

@Composable
fun SidebarColumn(
    width: androidx.compose.ui.unit.Dp,
    activeFocusArea: String,
    onFocusAreaChange: (String) -> Unit,
    onHomeClick: () -> Unit,
    onNavigate: (String) -> Unit = {},
    onBouquetClick: () -> Unit = {}
) {
    val compact = width.value <= 70f
    Column(
        modifier = Modifier
            .width(width)
            .fillMaxHeight()
            .background(TvColors.SidebarBg)
            .padding(vertical = 12.dp)
            .verticalScroll(rememberScrollState())
    ) {
        Text(
            text = "tv",
            color = TvColors.Accent,
            fontSize = if (width.value > 100f) 28.sp else 20.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = (-1).sp,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
        )
        SIDEBAR_ITEMS.forEach { item ->
            SidebarItemRow(
                item = item,
                compact = compact,
                selected = item.key == "tv",
                onFocus = { onFocusAreaChange("CATEGORIES") },
                onClick = {
                    when (item.key) {
                        "home" -> onHomeClick()
                        "movies" -> onNavigate("movies")
                        "series" -> onNavigate("series")
                        "downloads" -> onNavigate("downloads")
                        "settings" -> onNavigate("settings")
                        "bouquet" -> onBouquetClick()
                        else -> onFocusAreaChange("GROUPS")
                    }
                }
            )
        }
    }
}

@Composable
fun SidebarItemRow(
    item: SidebarItem,
    compact: Boolean,
    selected: Boolean,
    onFocus: () -> Unit,
    onClick: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(
        targetValue = if (focused) 1.06f else 1.0f,
        animationSpec = tween(160),
        label = "scale"
    )
    val bg = when {
        focused && selected -> TvColors.Accent.copy(alpha = 0.40f)
        focused -> Color.White.copy(alpha = 0.22f)
        selected -> TvColors.Accent.copy(alpha = 0.18f)
        else -> Color.Transparent
    }
    val border = when {
        focused -> 2.dp
        selected -> 1.dp
        else -> 0.dp
    }
    val borderColor = when {
        focused -> TvColors.Accent
        selected -> TvColors.Accent.copy(alpha = 0.5f)
        else -> Color.Transparent
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 6.dp, vertical = 2.dp)
            .scale(scale)
            .background(bg, RoundedCornerShape(8.dp))
            .border(border, borderColor, RoundedCornerShape(8.dp))
            .clickable { onClick() }
            .focusable()
            .onFocusChanged { focused = it.isFocused; if (it.isFocused) onFocus() }
            .padding(horizontal = if (compact) 12.dp else 18.dp, vertical = 10.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = item.icon,
                contentDescription = item.label,
                tint = Color.White,
                modifier = Modifier.size(20.dp)
            )
            if (!compact) {
                Spacer(Modifier.width(10.dp))
                Text(
                    text = item.label,
                    color = if (focused || selected) Color.White else Color.White.copy(alpha = 0.72f),
                    fontSize = 13.sp,
                    fontWeight = if (focused || selected) FontWeight.Bold else FontWeight.Normal,
                    maxLines = 1
                )
            }
        }
    }
}