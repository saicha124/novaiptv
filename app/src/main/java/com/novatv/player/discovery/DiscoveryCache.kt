package com.novatv.player.discovery

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.io.File

class DiscoveryCache {
    private val dir: File
    private val gson = Gson()

    constructor(context: Context) {
        dir = File(context.applicationContext.cacheDir, "discovery").apply { mkdirs() }
    }

    constructor(dir: File) {
        this.dir = dir.apply { mkdirs() }
    }

    data class Entry<T>(val savedAt: Long, val data: T)

    fun <T> read(key: String, ttlMs: Long, type: java.lang.reflect.Type): T? {
        val file = File(dir, safe(key))
        if (!file.exists()) return null
        return runCatching {
            val json = file.readText()
            val entry = gson.fromJson<Entry<T>>(json, TypeToken.getParameterized(Entry::class.java, type).type)
            if (System.currentTimeMillis() - entry.savedAt > ttlMs) null else entry.data
        }.getOrNull()
    }

    fun <T> readStale(key: String, type: java.lang.reflect.Type): T? {
        val file = File(dir, safe(key))
        if (!file.exists()) return null
        return runCatching {
            val json = file.readText()
            val entry = gson.fromJson<Entry<T>>(json, TypeToken.getParameterized(Entry::class.java, type).type)
            entry.data
        }.getOrNull()
    }

    fun <T> write(key: String, data: T) {
        val file = File(dir, safe(key))
        runCatching {
            val entry = Entry(System.currentTimeMillis(), data)
            file.writeText(gson.toJson(entry))
        }
    }

    fun clear() {
        dir.listFiles()?.forEach { runCatching { it.delete() } }
    }

    private fun safe(key: String): String =
        key.replace(Regex("[^a-zA-Z0-9._-]"), "_") + ".json"
}
