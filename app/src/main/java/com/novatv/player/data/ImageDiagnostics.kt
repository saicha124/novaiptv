package com.novatv.player.data

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Journal des requêtes d'images (affiches, vignettes, logos) : un enregistrement
 * par hôte, alimenté par l'intercepteur du client d'images de [Repo].
 *
 * Le journal reste en mémoire : il sert à comprendre pourquoi une affiche ne
 * s'affiche pas (code HTTP, identifiants Stalker envoyés ou non, repli sans
 * identifiants) puis à exporter ce constat en texte. Aucune valeur d'en-tête
 * n'est conservée, seulement leur nom.
 */
class ImageDiagnostics {

    data class Entry(
        val host: String,
        val requests: Int,
        val lastCode: Int,
        val lastAt: Long,
        val lastPath: String,
        val sentHeaders: Set<String>,
        val sessionSent: Boolean,
        val fallbackUsed: Boolean,
        val fallbackTriggerCode: Int,
        val fallbackCode: Int,
        val sourceMode: String
    )

    private val lock = Any()
    private val hosts = LinkedHashMap<String, Entry>()

    /** Hôtes observés, du plus récent au plus ancien. */
    fun entries(): List<Entry> = synchronized(lock) {
        hosts.values.sortedByDescending { it.lastAt }
    }

    fun clear() {
        synchronized(lock) { hosts.clear() }
    }

    /**
     * Note une requête d'image. [retried] marque le second essai, celui qui
     * repart sans les identifiants du portail : il ne compte pas comme une
     * nouvelle image et renseigne le repli.
     */
    fun record(
        host: String?,
        path: String,
        code: Int,
        sentHeaders: Set<String>,
        retried: Boolean,
        sourceMode: String
    ) {
        val key = host?.takeIf { it.isNotBlank() } ?: return
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val previous = hosts[key]
            val next = if (previous == null) {
                Entry(
                    host = key,
                    requests = 1,
                    lastCode = code,
                    lastAt = now,
                    lastPath = path,
                    sentHeaders = sentHeaders,
                    sessionSent = !retried && sentHeaders.isNotEmpty(),
                    fallbackUsed = retried,
                    fallbackTriggerCode = 0,
                    fallbackCode = if (retried) code else 0,
                    sourceMode = sourceMode
                )
            } else {
                previous.copy(
                    requests = previous.requests + if (retried) 0 else 1,
                    lastCode = code,
                    lastAt = now,
                    lastPath = path,
                    sentHeaders = if (retried || sentHeaders.isEmpty()) {
                        previous.sentHeaders
                    } else {
                        sentHeaders
                    },
                    sessionSent = previous.sessionSent || (!retried && sentHeaders.isNotEmpty()),
                    fallbackUsed = previous.fallbackUsed || retried,
                    fallbackTriggerCode = if (retried && !previous.fallbackUsed) {
                        previous.lastCode
                    } else {
                        previous.fallbackTriggerCode
                    },
                    fallbackCode = if (retried) code else previous.fallbackCode,
                    sourceMode = sourceMode
                )
            }
            hosts.remove(key)
            hosts[key] = next
            while (hosts.size > MAX_HOSTS) {
                val oldest = hosts.entries.minByOrNull { it.value.lastAt } ?: break
                hosts.remove(oldest.key)
            }
        }
    }

    /** « 18 requêtes · HTTP 200 · 20:14:58 ». */
    fun statusLabel(entry: Entry): String {
        val code = if (entry.lastCode > 0) "HTTP ${entry.lastCode}" else "aucune réponse"
        return "${entry.requests} requête(s) · $code · ${shortTime(entry.lastAt)}"
    }

    /** « Identifiants Stalker envoyés : oui (cookie MAC, jeton) ». */
    fun sessionLabel(entry: Entry): String {
        val prefix = "Identifiants Stalker envoyés : "
        if (entry.sourceMode != Store.MODE_STALKER) {
            return prefix + "non (source ${modeName(entry.sourceMode)} : aucun identifiant Stalker)"
        }
        if (!entry.sessionSent) {
            val reason = if (entry.fallbackUsed) {
                "repli après refus du serveur"
            } else {
                "hôte hors du portail et des stockages annoncés"
            }
            return prefix + "non ($reason)"
        }
        val names = entry.sentHeaders.sorted().map(::headerLabel)
        return prefix + "oui" + if (names.isEmpty()) "" else " (${names.joinToString(", ")})"
    }

    /** « Repli sans identifiants : oui après HTTP 403 → HTTP 200 ». */
    fun fallbackLabel(entry: Entry): String {
        if (!entry.fallbackUsed) return "Repli sans identifiants : non"
        val before = if (entry.fallbackTriggerCode > 0) {
            " après HTTP ${entry.fallbackTriggerCode}"
        } else {
            ""
        }
        val after = if (entry.fallbackCode > 0) {
            " → HTTP ${entry.fallbackCode}"
        } else {
            " → aucune réponse"
        }
        return "Repli sans identifiants : oui$before$after"
    }

    fun modeName(mode: String): String = when (mode) {
        Store.MODE_XTREAM -> "Xtream"
        Store.MODE_STALKER -> "Stalker"
        else -> "M3U"
    }

    /** Rapport en texte brut, exporté depuis l'écran de diagnostic. */
    fun report(appLabel: String, agent: String, portalHost: String?): String {
        val list = entries()
        val total = list.sumOf { it.requests }
        val out = StringBuilder()
        out.appendLine("NovaTV — diagnostic des images")
        out.appendLine("Généré le ${fullTime(System.currentTimeMillis())}")
        out.appendLine("Version : $appLabel")
        out.appendLine("Agent des images : $agent")
        if (!portalHost.isNullOrBlank()) out.appendLine("Portail Stalker : $portalHost")
        out.appendLine()
        if (list.isEmpty()) {
            out.appendLine("Aucune requête d'image enregistrée.")
            out.appendLine("Ouvrez une liste de chaînes, de films ou de séries pour en collecter.")
        } else {
            out.appendLine("${list.size} hôte(s), $total requête(s) d'images.")
            out.appendLine()
            list.forEachIndexed { index, entry ->
                out.appendLine("${index + 1}. ${entry.host}")
                out.appendLine("   ${statusLabel(entry)}")
                out.appendLine("   ${sessionLabel(entry)}")
                out.appendLine("   ${fallbackLabel(entry)}")
                if (entry.lastPath.isNotBlank()) {
                    out.appendLine("   Dernière adresse : ${entry.lastPath}")
                }
                out.appendLine()
            }
        }
        out.appendLine("Rappel : les identifiants Stalker (cookie MAC, jeton, Referer) ne partent")
        out.appendLine("que vers le portail et les stockages qu'il annonce ; l'agent NovaTV")
        out.appendLine("accompagne toutes les images, CDN compris.")
        return out.toString()
    }

    private fun headerLabel(name: String): String = when (name.lowercase(Locale.ROOT)) {
        "cookie" -> "cookie MAC"
        "authorization" -> "jeton"
        "referer" -> "Referer"
        "x-user-agent" -> "X-User-Agent"
        else -> name
    }

    private fun shortTime(at: Long): String =
        SimpleDateFormat("HH:mm:ss", Locale.FRANCE).format(Date(at))

    private fun fullTime(at: Long): String =
        SimpleDateFormat("dd/MM/yyyy à HH:mm:ss", Locale.FRANCE).format(Date(at))

    private companion object {
        /** Au-delà, les plus anciens hôtes sont oubliés (mémoire d'une box). */
        const val MAX_HOSTS = 40
    }
}
