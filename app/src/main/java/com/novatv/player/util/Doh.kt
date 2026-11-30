package com.novatv.player.util

import com.google.gson.JsonParser
import com.novatv.player.data.Store
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Résolution DNS chiffrée (DNS over HTTPS), à la demande.
 *
 * Certains fournisseurs d'accès redirigent ou bloquent la résolution des
 * portails IPTV : le nom échoue alors que le serveur répond très bien en
 * direct. En passant par Cloudflare en HTTPS, la résolution ne peut plus être
 * réécrite en route. En cas d'échec (réseau filtré, DoH injoignable), on
 * retombe silencieusement sur le DNS du système : la lecture n'est jamais
 * bloquée par ce réglage.
 */
object Doh {

    private const val ENDPOINT = "https://cloudflare-dns.com/dns-query"
    private const val TTL_MS = 10 * 60 * 1000L

    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .callTimeout(6, TimeUnit.SECONDS)
        .build()

    private val cache = ConcurrentHashMap<String, Pair<Long, List<InetAddress>>>()

    /** Résolveur à installer sur les clients OkHttp : DoH si activé, sinon système. */
    fun resolver(store: Store): Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            if (!store.dohEnabled) return Dns.SYSTEM.lookup(hostname)
            return try {
                this@Doh.lookup(hostname)
            } catch (error: Exception) {
                Dns.SYSTEM.lookup(hostname)
            }
        }
    }

    /** Résolution A puis AAAA via DoH, avec cache mémoire de dix minutes. */
    fun lookup(host: String): List<InetAddress> {
        val now = System.currentTimeMillis()
        cache[host]?.let { (stamp, addresses) ->
            if (now - stamp < TTL_MS && addresses.isNotEmpty()) return addresses
        }
        val addresses = (query(host, "A") + query(host, "AAAA")).distinct()
        if (addresses.isEmpty()) throw UnknownHostException(host)
        cache[host] = now to addresses
        return addresses
    }

    private fun query(host: String, type: String): List<InetAddress> {
        val request = Request.Builder()
            .url("$ENDPOINT?name=$host&type=$type")
            .header("Accept", "application/dns-json")
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return emptyList()
            val body = response.body?.string().orEmpty()
            if (body.isBlank()) return emptyList()
            val json = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
                ?: return emptyList()
            val answers = json.getAsJsonArray("Answer") ?: return emptyList()
            return answers.mapNotNull { element ->
                val record = element.asJsonObject
                if (record.get("type")?.asInt != if (type == "A") 1 else 28) return@mapNotNull null
                val data = record.get("data")?.asString ?: return@mapNotNull null
                runCatching { InetAddress.getByName(data.trim()) }.getOrNull()
            }
        }
    }

    fun clearCache() = cache.clear()
}
