package com.novatv.player.util

import com.google.gson.JsonParser
import com.novatv.player.data.Store
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.Inet4Address
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Résolution DNS chiffrée anti-blocage (DoH) inspirée de vionix_native :
 *
 * - Amorçage direct par IP (1.1.1.1, 8.8.8.8, 9.9.9.9) sans récursion DNS.
 * - Priorité IPv4 (`Inet4Address`) : évite les timeouts IPv6 fréquents sur
 *   certains serveurs IPTV et box Android TV.
 * - Rejet des IP usurpées / sinkhole FAI (ex. Algérie Télécom `105.105.*`,
 *   `105.101.*`, `197.200.0.*`).
 * - Mémorisation du dernier résolveur fonctionnel + cache mémoire 10 min.
 * - Repli transparent sur le DNS système en cas d'indisponibilité DoH.
 */
object Doh {

    private data class Endpoint(val url: String, val accept: String)

    private val ENDPOINTS = listOf(
        Endpoint("https://cloudflare-dns.com/dns-query", "application/dns-json"),
        Endpoint("https://1.1.1.1/dns-query", "application/dns-json"),
        Endpoint("https://8.8.8.8/resolve", "application/json"),
        Endpoint("https://9.9.9.9/dns-query", "application/dns-json")
    )

    private const val TTL_MS = 60 * 60 * 1000L

    private val bootstrapDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> = when (hostname.lowercase()) {
            "cloudflare-dns.com", "1.1.1.1" -> listOf(
                InetAddress.getByAddress("1.1.1.1", byteArrayOf(1, 1, 1, 1)),
                InetAddress.getByAddress("1.0.0.1", byteArrayOf(1, 0, 0, 1))
            )
            "dns.google", "8.8.8.8" -> listOf(
                InetAddress.getByAddress("8.8.8.8", byteArrayOf(8, 8, 8, 8)),
                InetAddress.getByAddress("8.8.4.4", byteArrayOf(8, 8, 4, 4))
            )
            "dns.quad9.net", "9.9.9.9" -> listOf(
                InetAddress.getByAddress("9.9.9.9", byteArrayOf(9, 9, 9, 9))
            )
            else -> Dns.SYSTEM.lookup(hostname)
        }
    }

    private val client = OkHttpClient.Builder()
        .dns(bootstrapDns)
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .callTimeout(5, TimeUnit.SECONDS)
        .build()

    private val cache = ConcurrentHashMap<String, Pair<Long, List<InetAddress>>>()

    @Volatile
    private var lastWorkingIdx = 0

    /** Résolveur OkHttp : DoH anti-blocage selon `store.dnsMode`, IPv4 d'abord. */
    fun resolver(store: Store): Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val clean = hostname.trim()
            if (isIpLiteral(clean)) return listOf(InetAddress.getByName(clean))
            val mode = store.dnsMode
            if (mode == "system" && !store.dohEnabled && !store.antiBridageShield) {
                return prioritizeIpv4(Dns.SYSTEM.lookup(clean))
            }
            val preferred = when (mode) {
                "cloudflare" -> listOf(ENDPOINTS[1], ENDPOINTS[0])
                "google" -> listOf(ENDPOINTS[2])
                "quad9" -> listOf(ENDPOINTS[3])
                "system" -> emptyList()
                else -> ENDPOINTS
            }
            if (preferred.isEmpty()) return prioritizeIpv4(Dns.SYSTEM.lookup(clean))
            return try {
                prioritizeIpv4(this@Doh.lookupWith(clean, preferred))
            } catch (_: Exception) {
                prioritizeIpv4(Dns.SYSTEM.lookup(clean))
            }
        }
    }

    /** Trie IPv4 en premier (évite les timeouts IPv6 sur les portails IPTV). */
    fun prioritizeIpv4(addresses: List<InetAddress>): List<InetAddress> =
        addresses.sortedBy { if (it is Inet4Address) 0 else 1 }

    /** Vrai si la chaîne est une adresse IP littérale (IPv4 ou IPv6). */
    private fun isIpLiteral(host: String): Boolean {
        val parts = host.split(".")
        if (parts.size == 4 && parts.all { p -> p.toIntOrNull()?.let { it in 0..255 } == true }) {
            return true
        }
        return host.contains(":")
    }

    /** Filtre les IP locales / usurpées / sinkhole FAI connues. */
    private fun isPoisoned(addr: InetAddress, host: String): Boolean {
        if (host.equals("localhost", ignoreCase = true) || host.endsWith(".local", ignoreCase = true)) {
            return false
        }
        val ip = addr.hostAddress ?: return true
        if (ip == "0.0.0.0" || ip.startsWith("127.") || ip == "255.255.255.255") return true
        if (addr.isAnyLocalAddress || addr.isLoopbackAddress) return true
        if (ip.startsWith("105.105.") || ip.startsWith("105.101.") || ip.startsWith("197.200.0.")) {
            return true
        }
        return false
    }

    /** Résolution A (IPv4) prioritaire via DoH multi-fournisseurs avec cache 10 min. */
    fun lookup(host: String): List<InetAddress> = lookupWith(host, ENDPOINTS)

    private fun lookupWith(host: String, targets: List<Endpoint>): List<InetAddress> {
        val now = System.currentTimeMillis()
        val stale = cache[host]
        if (stale != null && now - stale.first < TTL_MS && stale.second.isNotEmpty()) {
            return stale.second
        }
        val n = targets.size
        val start = if (n > 0) lastWorkingIdx.coerceIn(0, n - 1) else 0
        for (offset in 0 until n) {
            val idx = (start + offset) % n
            val ep = targets[idx]
            // Requête IPv4 (« A ») uniquement : supprime la latence IPv6 (« AAAA »)
            // synchrone lors des reconnexions en soirée (18h-00h).
            val found = runCatching {
                query(ep, host, "A")
                    .distinct()
                    .filter { !isPoisoned(it, host) }
            }.getOrDefault(emptyList())
            if (found.isNotEmpty()) {
                val sorted = rankFastestIpv4(prioritizeIpv4(found))
                lastWorkingIdx = idx
                cache[host] = now to sorted
                return sorted
            }
        }
        // Stale-while-revalidate : si DoH échoue pendant un pic, réutiliser
        // la dernière IP valide au lieu de bloquer la lecture.
        if (stale != null && stale.second.isNotEmpty()) return stale.second
        throw UnknownHostException(host)
    }

    private fun query(endpoint: Endpoint, host: String, type: String): List<InetAddress> {
        val request = Request.Builder()
            .url("${endpoint.url}?name=$host&type=$type")
            .header("Accept", endpoint.accept)
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return emptyList()
            val body = response.body?.string().orEmpty()
            if (body.isBlank()) return emptyList()
            val json = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
                ?: return emptyList()
            val answers = json.getAsJsonArray("Answer") ?: return emptyList()
            val expectedType = if (type == "A") 1 else 28
            return answers.mapNotNull { element ->
                val record = element.asJsonObject
                if (record.get("type")?.asInt != expectedType) return@mapNotNull null
                val data = record.get("data")?.asString ?: return@mapNotNull null
                runCatching { InetAddress.getByName(data.trim()) }.getOrNull()
            }
        }
    }

    /**
     * « Happy Eyeballs » TCP : lorsque le DoH renvoie plusieurs IPv4 pour un
     * même CDN, teste en parallèle leur latence de connexion (port 80, 1,2 s)
     * et place l'IP la moins congestionnée en tête de liste.
     */
    private fun rankFastestIpv4(addresses: List<InetAddress>): List<InetAddress> {
        val v4 = addresses.filterIsInstance<Inet4Address>().take(4)
        if (v4.size < 2) return addresses
        val results = java.util.concurrent.ConcurrentHashMap<String, Long>()
        val latch = java.util.concurrent.CountDownLatch(v4.size)
        v4.forEach { addr ->
            Thread {
                val start = System.nanoTime()
                val ok = runCatching {
                    java.net.Socket().use { s ->
                        s.tcpNoDelay = true
                        s.connect(java.net.InetSocketAddress(addr, 80), 1_200)
                    }
                    true
                }.getOrDefault(false)
                results[addr.hostAddress.orEmpty()] = if (ok) {
                    System.nanoTime() - start
                } else {
                    Long.MAX_VALUE
                }
                latch.countDown()
            }.apply { isDaemon = true; name = "novatv-happy-eyeballs"; start() }
        }
        runCatching { latch.await(1_400L, TimeUnit.MILLISECONDS) }
        return addresses.sortedBy { addr ->
            if (addr is Inet4Address) results[addr.hostAddress.orEmpty()] ?: (Long.MAX_VALUE - 1)
            else Long.MAX_VALUE
        }
    }

    fun clearCache() = cache.clear()
}
