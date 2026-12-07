package com.novatv.player.discovery

import android.content.Context
import android.content.SharedPreferences

/**
 * Résolution de la clé API TMDB : priorité aux préférences utilisateur
 * (saisie dans les réglages), puis au BuildConfig injecté au build.
 * Aucune clé n'est codée en dur.
 */
object DiscoveryConfig {
    private const val PREFS = "discovery"
    private const val KEY_TMDB = "tmdb_api_key"
    private const val KEY_TRAKT = "trakt_client_id"

    fun apiKey(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val fromPrefs = prefs.getString(KEY_TMDB, "").orEmpty().trim()
        if (fromPrefs.isNotBlank()) return fromPrefs
        return runCatching { com.novatv.player.BuildConfig.TMDB_API_KEY }.getOrNull().orEmpty().trim()
    }

    fun setApiKey(context: Context, key: String) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_TMDB, key.trim()).apply()
    }

    fun traktClientId(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val fromPrefs = prefs.getString(KEY_TRAKT, "").orEmpty().trim()
        if (fromPrefs.isNotBlank()) return fromPrefs
        return runCatching { com.novatv.player.BuildConfig.TRAKT_CLIENT_ID }.getOrNull().orEmpty().trim()
    }
}
