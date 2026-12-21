package com.novatv.player.ui.tv

import android.app.Activity
import android.content.Intent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.material.icons.filled.Explore
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.Image
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.booleanResource
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.dimensionResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import com.novatv.player.R
import com.novatv.player.util.Screen
import com.novatv.player.model.VodItem
import com.novatv.player.ui.DiscoveryActivity
import com.novatv.player.ui.GuideActivity
import com.novatv.player.ui.ReplayActivity
import com.novatv.player.ui.MainActivity
import com.novatv.player.ui.MultiScreenActivity
import com.novatv.player.ui.PlaylistsActivity
import com.novatv.player.ui.PreferencesActivity
import com.novatv.player.ui.ProfileActivity
import com.novatv.player.ui.RecordingsActivity
import com.novatv.player.ui.SearchActivity
import com.novatv.player.ui.TvActivity
import com.novatv.player.ui.VodActivity

data class SidebarItem(val label: String, val icon: ImageVector, val key: String)

val SIDEBAR_PRIMARY_ITEMS = listOf(
    SidebarItem("Accueil", Icons.Default.Home, "home"),
    SidebarItem("TV", Icons.Default.Tv, "tv"),
    SidebarItem("Guide", Icons.Default.DateRange, "guide"),
    SidebarItem("Films", Icons.Default.Movie, "movies"),
    SidebarItem("Séries", Icons.Default.LocalMovies, "series"),
    SidebarItem("Ma liste", Icons.Default.BookmarkBorder, "mylist"),
    SidebarItem("Replay", Icons.Default.History, "replay"),
    SidebarItem("Multi", Icons.Default.Dashboard, "mosaic"),
    SidebarItem("Enreg.", Icons.Default.FiberManualRecord, "recordings"),
    SidebarItem("Téléch.", Icons.Default.Download, "downloads"),
    SidebarItem("Sources", Icons.AutoMirrored.Filled.PlaylistAdd, "sources")
)

val SIDEBAR_SECONDARY_ITEMS = listOf(
    SidebarItem("Recherche", Icons.Default.Search, "search"),
    SidebarItem("Découvertes", Icons.Default.Explore, "discover"),
    SidebarItem("Réglages", Icons.Default.Settings, "settings")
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
        // Ces entrées ouvrent l'écran TV (bouquets, catégories, programmes et
        // mini-player vidéo), pas l'ancien écran XML.
        "tv", "bouquet", "now", "evening", "history" ->
            Intent(activity, TvActivity::class.java)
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
        "replay" -> Intent(activity, ReplayActivity::class.java)
        "discover" -> Intent(activity, DiscoveryActivity::class.java)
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
    onBouquetClick: () -> Unit = {},
    /** Entrée surlignée (« tv » sur l'écran TV, « home » sur l'accueil). */
    selectedKey: String = "tv",
    /** Texte du logo en haut du menu. */
    brand: String = "tv",
    /** true : chaque entrée appelle onNavigate (accueil) au lieu de changer de zone (TV). */
    navigateAll: Boolean = false,
    /** Demandeur de focus placé sur l'entrée surlignée (focus initial / retour arrière). */
    selectedFocusRequester: FocusRequester? = null
) {
    // Même rail que l'écran TV XML (activity_main) : mêmes dimensions, mêmes
    // couleurs, mêmes icônes et même logo NovaTV.
    val compact = width.value <= 80f
    val vertical = booleanResource(R.bool.rail_vertical)
    // Logo et nom NovaTV : toujours affichés quand le rail est déployé
    // (accueil compris, TV ou téléphone), comme sur l'image de référence.
    val showBrand = !compact
    val railPadH = dimensionResource(R.dimen.rail_pad_h)
    val railPadTop = dimensionResource(R.dimen.rail_pad_top)
    val railPadBottom = dimensionResource(R.dimen.rail_pad_bottom)
    val brandSize = dimensionResource(R.dimen.rail_brand)
    val brandPad = dimensionResource(R.dimen.rail_brand_pad)
    val dividerTop = dimensionResource(R.dimen.rail_divider_top)
    val dividerBottom = dimensionResource(R.dimen.rail_divider_bottom)
    val accent = colorResource(R.color.accent)
    val accent2 = colorResource(R.color.accent2)
    Column(
        modifier = Modifier
            .width(width)
            .fillMaxHeight()
            .background(
                Brush.verticalGradient(listOf(Color(0xFF161823), Color(0xFF0A0A0F)))
            )
            .padding(top = railPadTop, bottom = railPadBottom)
            .verticalScroll(rememberScrollState())
    ) {
        if (showBrand) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box(
                    modifier = Modifier
                        .size(brandSize)
                        .clip(RoundedCornerShape(17.dp))
                        .background(Brush.linearGradient(listOf(accent, accent2)))
                        .padding(brandPad),
                    contentAlignment = Alignment.Center
                ) {
                    Image(
                        painter = painterResource(R.drawable.ic_launcher),
                        contentDescription = stringResource(R.string.app_name),
                        modifier = Modifier.fillMaxSize()
                    )
                }
                Text(
                    text = stringResource(R.string.app_name),
                    color = colorResource(R.color.text),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.78.sp,
                    modifier = Modifier.padding(top = 10.dp, bottom = 18.dp)
                )
            }
        }
        SIDEBAR_PRIMARY_ITEMS.forEach { item ->
            SidebarItemRow(
                item = item,
                compact = compact,
                vertical = vertical,
                selected = item.key == selectedKey,
                modifier = if (selectedFocusRequester != null && item.key == selectedKey)
                    Modifier.focusRequester(selectedFocusRequester) else Modifier,
                onFocus = { onFocusAreaChange("CATEGORIES") },
                onClick = {
                    if (navigateAll) {
                        if (item.key == "home") onHomeClick() else onNavigate(item.key)
                    } else when (item.key) {
                        "home" -> onHomeClick()
                        "movies" -> onNavigate("movies")
                        "series" -> onNavigate("series")
                        "downloads" -> onNavigate("downloads")
                        "settings" -> onNavigate("settings")
                        "replay" -> onNavigate("replay")
                        "mosaic" -> onNavigate("mosaic")
                        "recordings" -> onNavigate("recordings")
                        "sources" -> onNavigate("sources")
                        "guide" -> onNavigate("guide")
                        "mylist" -> onNavigate("mylist")
                        else -> onFocusAreaChange("GROUPS")
                    }
                }
            )
        }
        if (!compact) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = railPadH, vertical = 0.dp)
                    .padding(top = dividerTop, bottom = dividerBottom)
                    .height(1.dp)
                    .background(colorResource(R.color.stroke))
            )
        }
        SIDEBAR_SECONDARY_ITEMS.forEach { item ->
            SidebarItemRow(
                item = item,
                compact = compact,
                vertical = vertical,
                selected = item.key == selectedKey,
                modifier = if (selectedFocusRequester != null && item.key == selectedKey)
                    Modifier.focusRequester(selectedFocusRequester) else Modifier,
                onFocus = { onFocusAreaChange("CATEGORIES") },
                onClick = {
                    if (navigateAll) {
                        if (item.key == "home") onHomeClick() else onNavigate(item.key)
                    } else when (item.key) {
                        "search" -> onNavigate("search")
                        "discover" -> onNavigate("discover")
                        "settings" -> onNavigate("settings")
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
    vertical: Boolean = false,
    selected: Boolean,
    onFocus: () -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    var focused by remember { mutableStateOf(false) }
    val accent = colorResource(R.color.accent)
    val accent2 = colorResource(R.color.accent2)
    val accentSoft = colorResource(R.color.accentSoft)
    val textDim = colorResource(R.color.textDim)
    val textColor = if (focused || selected) Color.White else textDim
    val shape = RoundedCornerShape(15.dp)
    val bgBrush = if (focused) Brush.linearGradient(listOf(accent, accent2)) else null
    val bgColor = when {
        selected -> accentSoft
        else -> Color.Transparent
    }
    val itemHeight = dimensionResource(R.dimen.rail_item_height)
    val itemGap = dimensionResource(R.dimen.rail_item_gap)
    val iconSize = dimensionResource(R.dimen.rail_icon)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = dimensionResource(R.dimen.rail_pad_h))
            .padding(top = itemGap)
            .height(itemHeight)
            .then(
                if (bgBrush != null) Modifier.background(bgBrush, shape)
                else Modifier.background(bgColor, shape)
            )
            .onFocusChanged { focused = it.isFocused; if (it.isFocused) onFocus() }
            .clickable { onClick() },
        contentAlignment = if (vertical) Alignment.Center else Alignment.CenterStart
    ) {
        if (selected && !focused) {
            Box(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .width(3.dp)
                    .height((itemHeight.value * 0.45f).coerceAtLeast(12f).dp)
                    .background(accent, RoundedCornerShape(3.dp))
            )
        }
        if (vertical) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(
                    imageVector = item.icon,
                    contentDescription = item.label,
                    tint = textColor,
                    modifier = Modifier.size(iconSize)
                )
                if (!compact) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = item.label,
                        color = textColor,
                        fontSize = 10.sp,
                        letterSpacing = 0.2.sp,
                        maxLines = 1
                    )
                }
            }
        } else {
            Row(
                modifier = Modifier.padding(
                    start = if (compact) 0.dp else dimensionResource(R.dimen.rail_pad_h),
                    end = 4.dp
                ),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = item.icon,
                    contentDescription = item.label,
                    tint = textColor,
                    modifier = Modifier.size(iconSize)
                )
                if (!compact) {
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = item.label,
                        color = textColor,
                        fontSize = 11.sp,
                        letterSpacing = 0.11.sp,
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}
