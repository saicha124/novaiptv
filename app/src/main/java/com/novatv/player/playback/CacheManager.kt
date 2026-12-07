package com.novatv.player.playback

import android.content.Context

/**
 * Abstraction de cache (spec §10). Délègue au cache disque existant VodCache.
 * Le cache n'est utilisé qu'en VOD (ou tampon direct), jamais pour un flux
 * live illimité.
 */
class CacheManager(private val context: Context) {
    fun vodCacheSizeBytes(): Long = com.novatv.player.util.VodCache.size(context)
    fun clear() = com.novatv.player.util.VodCache.clear(context)
}