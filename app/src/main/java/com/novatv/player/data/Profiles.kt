package com.novatv.player.data

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.util.UUID

/**
 * Profils utilisateur de l'application. Chaque profil possède ses propres
 * playlists (donc ses chaînes, son guide, son catalogue) et ses favoris : les
 * préférences sont préfixées et les caches rangés dans un dossier à son nom.
 *
 * Le premier profil conserve les données de l'application d'origine, et la
 * liste des profils elle-même vit dans un fichier de préférences à part, sans
 * préfixe, pour rester lisible avant tout choix de profil.
 */
object Profiles {

    const val DEFAULT_ID = "default"

    data class Profile(val id: String = "", val name: String = "")

    private const val PREFS = "novatv_profiles"
    private const val KEY_LIST = "profiles"
    private const val KEY_LAST = "lastProfile"

    private val gson = Gson()

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun list(context: Context): List<Profile> {
        val raw = prefs(context).getString(KEY_LIST, null) ?: return emptyList()
        return runCatching {
            gson.fromJson<List<Profile>>(raw, object : TypeToken<List<Profile>>() {}.type)
        }.getOrNull().orEmpty().filter { it.id.isNotBlank() }
    }

    private fun save(context: Context, list: List<Profile>) {
        prefs(context).edit().putString(KEY_LIST, gson.toJson(list)).apply()
    }

    /** Crée le profil d'origine s'il n'existe pas encore (première ouverture). */
    fun ensure(context: Context): List<Profile> {
        val current = list(context)
        if (current.isNotEmpty()) return current
        val first = listOf(Profile(DEFAULT_ID, "Profil 1"))
        save(context, first)
        return first
    }

    fun add(context: Context, name: String): Profile {
        val profile = Profile(
            id = UUID.randomUUID().toString().take(8),
            name = name.trim().ifBlank { "Profil ${list(context).size + 1}" }
        )
        save(context, list(context) + profile)
        return profile
    }

    fun rename(context: Context, id: String, name: String) {
        val clean = name.trim()
        if (clean.isBlank()) return
        save(context, list(context).map { if (it.id == id) it.copy(name = clean) else it })
    }

    /** Supprime un profil et toutes ses données ; refuse d'effacer le dernier. */
    fun remove(context: Context, id: String): Boolean {
        val rest = list(context).filterNot { it.id == id }
        if (rest.isEmpty()) return false
        save(context, rest)
        Store.clearProfileData(context, id)
        if (last(context) == id) last(context, rest.first().id)
        return true
    }

    /** Dernier profil utilisé, pour le présélectionner au démarrage. */
    fun last(context: Context): String =
        prefs(context).getString(KEY_LAST, "").orEmpty()

    fun last(context: Context, id: String) {
        prefs(context).edit().putString(KEY_LAST, id).apply()
    }

    /** Active un profil : toutes les instances de [Store] le suivent ensuite. */
    fun select(context: Context, id: String) {
        Store.currentProfile = id
        last(context, id)
    }

    /** Nombre de playlists enregistrées par un profil, sans l'activer. */
    fun playlistCount(context: Context, id: String): Int {
        val prefs = context.applicationContext
            .getSharedPreferences("novatv_prefs", Context.MODE_PRIVATE)
        val raw = prefs.getString(Store.profilePrefix(id) + "playlists", null) ?: return 0
        return runCatching {
            gson.fromJson<List<PlaylistConfig>>(
                raw,
                object : TypeToken<List<PlaylistConfig>>() {}.type
            )
        }.getOrNull()?.count { it.id.isNotBlank() } ?: 0
    }
}
