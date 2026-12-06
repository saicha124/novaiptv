package com.novatv.player.util

import java.util.Locale

/**
 * Synthèse du journal de lecture par hôte et par heure.
 *
 * Le journal contient déjà, pour chaque coupure, l'hôte fautif (`hôte=…`), le
 * code HTTP, les gels d'image et les relances. Cette classe les agrège pour
 * répondre à la question du soir : « est-ce mon réseau ou le fournisseur ? »
 */
object ProviderHealth {

    data class HostStat(
        val host: String,
        val errors: Int,
        val stalls: Int,
        val reconnects: Int,
        val lastHour: Int
    )

    data class Report(
        val starts: Int,
        val errors: Int,
        val stalls: Int,
        val reconnects: Int,
        val hosts: List<HostStat>,
        val busiestHours: List<Pair<Int, Int>>
    ) {
        fun isEmpty(): Boolean = starts == 0 && errors == 0 && stalls == 0
    }

    private val line = Regex("^(\\d{2}):(\\d{2}):\\d{2}\\.\\d{3}\\s+(.*)$")
    private val host = Regex("hôte=([^\\s·]+)")

    /** Analyse le journal (dernières sessions incluses). */
    fun analyze(journal: String): Report {
        var starts = 0
        var errors = 0
        var stalls = 0
        var reconnects = 0
        val byHost = LinkedHashMap<String, IntArray>() // erreurs, gels, relances, heure
        val byHour = IntArray(24)
        journal.lineSequence().forEach { raw ->
            val match = line.matchEntire(raw.trim()) ?: return@forEach
            val hour = match.groupValues[1].toIntOrNull() ?: return@forEach
            val body = match.groupValues[2]
            val isStart = body.contains("démarrage")
            val isError = body.contains("ERREUR")
            val isStall = body.contains("image figée") || body.contains("buffering de 20 s")
            val isReconnect = body.startsWith("lecture: relance")
            if (isStart) starts++
            if (isError) {
                errors++
                byHour[hour]++
            }
            if (isStall) stalls++
            if (isReconnect) reconnects++
            if (!isError && !isStall && !isReconnect) return@forEach
            val errHost = host.find(body)?.groupValues?.get(1).orEmpty()
            if (errHost.isBlank() || errHost == "-") return@forEach
            val values = byHost.getOrPut(errHost) { intArrayOf(0, 0, 0, hour) }
            if (isError) values[0]++
            if (isStall) values[1]++
            if (isReconnect) values[2]++
            values[3] = hour
        }
        val hosts = byHost.map { (name, values) ->
            HostStat(name, values[0], values[1], values[2], values[3])
        }.sortedWith(
            compareByDescending<HostStat> { it.errors + it.stalls }
                .thenByDescending { it.reconnects }
        ).take(8)
        val busiest = byHour.withIndex()
            .filter { it.value > 0 }
            .sortedByDescending { it.value }
            .take(4)
            .map { it.index to it.value }
        return Report(starts, errors, stalls, reconnects, hosts, busiest)
    }

    /** Coupures récentes attribuées à un hôte, pour prévenir avant de lancer. */
    fun errorsForHost(journal: String, host: String): Int {
        if (host.isBlank()) return 0
        return analyze(journal).hosts.firstOrNull { it.host == host }?.let {
            it.errors + it.stalls
        } ?: 0
    }

    /** Texte lisible affiché dans Réglages → « Santé du fournisseur ». */
    fun format(report: Report): String {
        if (report.isEmpty()) {
            return "Aucune lecture enregistrée pour l'instant.\n\n" +
                "Lancez une chaîne ou un film, puis revenez ici : chaque coupure, " +
                "gel et relance est daté avec l'hôte du flux."
        }
        val text = StringBuilder()
        text.append("Démarrages : ").append(report.starts)
            .append("  ·  coupures : ").append(report.errors)
            .append("  ·  gels : ").append(report.stalls)
            .append("  ·  relances : ").append(report.reconnects).append("\n\n")
        if (report.busiestHours.isNotEmpty()) {
            text.append("Heures les plus touchées : ")
            text.append(
                report.busiestHours.joinToString(", ") { (hour, count) ->
                    String.format(Locale.FRANCE, "%02dh (%d)", hour, count)
                }
            )
            text.append("\n\n")
        }
        if (report.hosts.isEmpty()) {
            text.append("Aucun hôte identifié dans les erreurs : la coupure vient " +
                "probablement du réseau local (Wi-Fi/Ethernet) ou de la box.\n")
        } else {
            text.append("HÔTE                                     COUP.  GELS  RELANCES  DERNIÈRE\n")
            report.hosts.forEach { stat ->
                val name = if (stat.host.length > 38) stat.host.take(37) + "…" else stat.host
                text.append(
                    String.format(
                        Locale.FRANCE,
                        "%-40s %4d  %4d  %8d  %02dh%n",
                        name, stat.errors, stat.stalls, stat.reconnects, stat.lastHour
                    )
                )
            }
            val worst = report.hosts.first()
            text.append("\n")
            text.append(
                when {
                    worst.host.isNotBlank() && worst.errors + worst.stalls >= 5 ->
                        "Conseil : ${worst.host} cumule les incidents. Utilisez " +
                            "« Qualité et source → Source suivante » ou changez de qualité."
                    report.errors > report.starts && report.starts > 0 ->
                        "Conseil : plus de coupures que de démarrages. Vérifiez le câble " +
                            "ou le Wi-Fi, puis le tampon dans Lecture."
                    else ->
                        "Conseil : réseau et fournisseur semblent stables sur cette période."
                }
            )
        }
        return text.toString()
    }
}
