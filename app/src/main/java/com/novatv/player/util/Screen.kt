package com.novatv.player.util

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

/**
 * Adaptation téléphone : l'interface reste celle d'Android TV, mais sur un
 * téléphone tenu en paysage (Galaxy S23 Ultra par exemple) on récupère toute la
 * hauteur disponible en masquant les barres système, révélées par un balayage.
 */
object Screen {

    /** true sur Android TV / boîtier TV : la présentation d'origine est conservée. */
    fun isTelevision(context: Context): Boolean {
        val pm = context.packageManager
        if (pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK)) return true
        // Anciens boîtiers TV qui n'annoncent pas leanback.
        if (pm.hasSystemFeature("android.hardware.type.television")) return true
        val uiMode = context.resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK
        return uiMode == Configuration.UI_MODE_TYPE_TELEVISION
    }

    /**
     * Le panneau d'aperçu a sa place sur la TV et sur un téléphone, dans les
     * deux orientations : en portrait (Galaxy S23 Ultra, ~410 dp) le mini-lecteur
     * devient dominant et la fiche prend la largeur restante, en paysage la
     * répartition revient à un tiers de vidéo. Seuls les petits écrans (moins
     * de 360 dp de large) s'en passent.
     */
    fun fitsPreview(context: Context): Boolean {
        if (isTelevision(context)) return true
        return context.resources.configuration.screenWidthDp >= 360
    }

    /** Plein écran immersif : barres masquées, un balayage les fait réapparaître. */
    fun immersive(activity: Activity) {
        val controller = WindowInsetsControllerCompat(activity.window, activity.window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }
}
