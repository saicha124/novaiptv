package com.novatv.player.util

import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Pré-chauffe DNS + TCP en arrière-plan (« Pre-connect ») afin de réduire de
 * 1 à 3 s le temps avant la première image sur les réseaux chargés (18h–00h).
 */
object PreconnectHelper {

    private const val COOLDOWN_MS = 30_000L
    private const val CONNECT_TIMEOUT_MS = 2_000
    private val lastWarmAt = ConcurrentHashMap<String, Long>()

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "novatv-preconnect").apply { isDaemon = true }
    }

    /** Pré-résout (Happy Eyeballs IPv4) et ouvre/ferme brièvement une socket TCP vers l'hôte d'une URL. */
    fun warmUrl(url: String) {
        val trimmed = url.trim()
        if (!trimmed.startsWith("http://", ignoreCase = true) &&
            !trimmed.startsWith("https://", ignoreCase = true)
        ) return
        val host = runCatching { java.net.URI(trimmed).host.orEmpty() }.getOrDefault("")
        if (host.isBlank() || host == "127.0.0.1" || host.equals("localhost", true)) return
        val port = runCatching {
            val u = java.net.URI(trimmed)
            if (u.port > 0) u.port else if (trimmed.startsWith("https://", true)) 443 else 80
        }.getOrDefault(80)
        val now = System.currentTimeMillis()
        val key = "$host:$port"
        val prev = lastWarmAt[key] ?: 0L
        if (now - prev < COOLDOWN_MS) return
        lastWarmAt[key] = now
        executor.execute {
            runCatching {
                val addrs = Doh.lookup(host)
                val target = addrs.firstOrNull() ?: return@runCatching
                Socket().use { s ->
                    s.tcpNoDelay = true
                    s.connect(InetSocketAddress(target, port), CONNECT_TIMEOUT_MS)
                }
            }
        }
    }
}
