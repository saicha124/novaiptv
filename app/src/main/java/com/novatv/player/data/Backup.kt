package com.novatv.player.data

import android.content.Context
import android.net.Uri
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Sauvegarde et restauration complètes des données de l'application :
 * préférences partagées (tous profils), liste des profils et fichiers de cache
 * (chaînes, guide EPG, catalogues VOD). Les enregistrements vidéo ne sont pas
 * inclus (trop volumineux).
 */
object Backup {

    private val PREF_FILES = listOf("novatv_prefs", "novatv_profiles")
    private val gson = Gson()

    fun export(context: Context, uri: Uri): Result<Unit> = runCatching {
        val app = context.applicationContext
        val base = File(app.filesDir, "novatv")
        val temp = File(app.cacheDir, "novatv_export.zip")
        temp.delete()
        ZipOutputStream(FileOutputStream(temp)).use { zos ->
            // ---- préférences ----
            val prefsObj = JsonObject()
            PREF_FILES.forEach { name ->
                val sp = app.getSharedPreferences(name, Context.MODE_PRIVATE)
                val entries = JsonObject()
                sp.all.forEach { (key, value) ->
                    val e = JsonObject()
                    when (value) {
                        is Boolean -> {
                            e.addProperty("t", "bool")
                            e.addProperty("v", value)
                        }
                        is Int -> {
                            e.addProperty("t", "int")
                            e.addProperty("v", value)
                        }
                        is Long -> {
                            e.addProperty("t", "long")
                            e.addProperty("v", value)
                        }
                        is Float -> {
                            e.addProperty("t", "float")
                            e.addProperty("v", value)
                        }
                        is Set<*> -> {
                            e.addProperty("t", "set")
                            val arr = JsonArray()
                            value.forEach { arr.add(JsonPrimitive(it.toString())) }
                            e.add("v", arr)
                        }
                        else -> {
                            e.addProperty("t", "str")
                            e.addProperty("v", value?.toString().orEmpty())
                        }
                    }
                    entries.add(key, e)
                }
                prefsObj.add(name, entries)
            }
            zos.putNextEntry(ZipEntry("prefs.json"))
            zos.write(gson.toJson(prefsObj).toByteArray(Charsets.UTF_8))
            zos.closeEntry()

            // ---- fichiers de cache ----
            if (base.exists()) {
                base.walkTopDown().forEach { file ->
                    if (file.isDirectory) return@forEach
                    val rel = file.relativeTo(base).path.replace('\\', '/')
                    if (rel.contains("/recordings/") || rel.startsWith("recordings/")) return@forEach
                    if (rel.contains("/recordings")) return@forEach
                    zos.putNextEntry(ZipEntry("files/$rel"))
                    FileInputStream(file).use { it.copyTo(zos) }
                    zos.closeEntry()
                }
            }
        }
        // ---- copie vers l'URI choisi ----
        app.contentResolver.openOutputStream(uri)?.use { out ->
            FileInputStream(temp).use { it.copyTo(out) }
        } ?: error("Impossible d'ouvrir le fichier de destination")
        temp.delete()
    }

    fun import(context: Context, uri: Uri): Result<Unit> = runCatching {
        val app = context.applicationContext
        val base = File(app.filesDir, "novatv")
        val temp = File(app.cacheDir, "novatv_import.zip")
        temp.delete()
        app.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(temp).use { input.copyTo(it) }
        } ?: error("Impossible de lire le fichier sélectionné")

        var prefsJson: String? = null
        val files = mutableListOf<Pair<String, ByteArray>>()
        ZipInputStream(FileInputStream(temp)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val bytes = zis.readBytes()
                    when {
                        entry.name == "prefs.json" -> prefsJson = String(bytes, Charsets.UTF_8)
                        entry.name.startsWith("files/") -> {
                            val rel = entry.name.removePrefix("files/")
                            // Protection contre les chemins traversants d'une archive malveillante.
                            if (rel.isNotBlank() && !rel.contains("..") && !rel.startsWith("/")) {
                                files.add(rel to bytes)
                            }
                        }
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }

        // ---- restauration des préférences ----
        if (prefsJson != null) {
            val parsed = runCatching { gson.fromJson(prefsJson, JsonObject::class.java) }
                .getOrNull() ?: error("Archive de préférences invalide")
            // Valide d'abord, puis efface : pas de perte de données si le JSON est corrompu.
            PREF_FILES.forEach { name ->
                app.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().apply()
            }
            parsed.entrySet().forEach { (name, element) ->
                if (name !in PREF_FILES) return@forEach
                val sp = app.getSharedPreferences(name, Context.MODE_PRIVATE)
                val editor = sp.edit()
                val entries = element.asJsonObject
                entries.entrySet().forEach { (key, e) ->
                    val o = e.asJsonObject
                    when (o.get("t").asString) {
                        "bool" -> editor.putBoolean(key, o.get("v").asBoolean)
                        "int" -> editor.putInt(key, o.get("v").asInt)
                        "long" -> editor.putLong(key, o.get("v").asLong)
                        "float" -> editor.putFloat(key, o.get("v").asFloat)
                        "set" -> {
                            val set = mutableSetOf<String>()
                            o.getAsJsonArray("v").forEach { set.add(it.asString) }
                            editor.putStringSet(key, set)
                        }
                        else -> editor.putString(key, o.get("v").asString)
                    }
                }
                editor.apply()
            }
        }

        // ---- restauration des fichiers ----
        base.mkdirs()
        // efface les anciens fichiers (sauf enregistrements) — collecte d'abord pour
        // ne pas muter la séquence pendant l'itération.
        base.walkTopDown().filter { it.isFile }.toList().forEach { f ->
            val rel = f.relativeTo(base).path.replace('\\', '/')
            if (rel.contains("/recordings/") || rel.startsWith("recordings/")) return@forEach
            runCatching { f.delete() }
        }
        files.forEach { (rel, bytes) ->
            if (rel.contains("/recordings/") || rel.startsWith("recordings/") || rel.contains("..")) return@forEach
            val target = File(base, rel)
            target.parentFile?.mkdirs()
            target.writeBytes(bytes)
        }

        temp.delete()
        // Les préférences ont été réécrites hors du Store : ses caches mémoire
        // doivent être vidés, sinon l'application garderait les anciennes données.
        Store.invalidateCaches()
    }
}