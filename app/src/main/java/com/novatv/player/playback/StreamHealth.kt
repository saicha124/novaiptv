package com.novatv.player.playback

/** État de santé d'un flux, affiché dans l'attente et le diagnostic. */
enum class StreamHealthStatus {
    OK,
    WIFI_WEAK,
    NO_INTERNET,
    DNS_FAILURE,
    BANDWIDTH_DEFICIT,
    PORTAL_CONCURRENT_LIMIT,
    PORTAL_AUTH_EXPIRED,
    STORAGE_LOW,
    MEMORY_LOW
}

/** Un état et le message en français qui l'explique à l'utilisateur. */
data class StreamHealth(
    val status: StreamHealthStatus = StreamHealthStatus.OK,
    val humanMessage: String = "",
    val marginRatio: Float = 1f,
    val speedMbps: Float = 0f,
    val videoMbps: Float = 0f
) {
    val isOk: Boolean get() = status == StreamHealthStatus.OK
}

/**
 * Lecture d'un état réseau et HTTP (guide §9.8). Le message dit ce qui se passe
 * en français simple, avec les chiffres mesurés quand ils existent.
 */
object StreamDiagnostics {

    fun evaluate(
        httpStatus: Int = 0,
        speedMbps: Float = 0f,
        videoMbps: Float = 0f,
        hasNetwork: Boolean = true,
        dnsFailed: Boolean = false,
        wifiDbm: Int = 0,
        freeStorageBytes: Long = Long.MAX_VALUE,
        heapUsedRatio: Float = 0f
    ): StreamHealth {
        val margin = if (videoMbps > 0.05f) (speedMbps / videoMbps).coerceIn(0f, 3f) else 1f
        val base = StreamHealth(marginRatio = margin, speedMbps = speedMbps, videoMbps = videoMbps)
        if (!hasNetwork) {
            return base.copy(
                status = StreamHealthStatus.NO_INTERNET,
                humanMessage = "Aucune connexion réseau détectée."
            )
        }
        if (dnsFailed) {
            return base.copy(
                status = StreamHealthStatus.DNS_FAILURE,
                humanMessage = "Impossible de joindre le serveur (erreur DNS)."
            )
        }
        if (httpStatus == 401) {
            return base.copy(
                status = StreamHealthStatus.PORTAL_AUTH_EXPIRED,
                humanMessage = "Session du fournisseur expirée (401). Reconnecte l'abonnement."
            )
        }
        if (httpStatus == 403 || httpStatus == 429 || httpStatus == 456) {
            return base.copy(
                status = StreamHealthStatus.PORTAL_CONCURRENT_LIMIT,
                humanMessage = "Accès refusé ($httpStatus). Limite de connexions atteinte."
            )
        }
        if (wifiDbm != 0 && wifiDbm <= -82) {
            return base.copy(
                status = StreamHealthStatus.WIFI_WEAK,
                humanMessage = "Signal Wi-Fi très faible ($wifiDbm dBm). Rapproche la box du routeur."
            )
        }
        if (freeStorageBytes < 100L * 1024L * 1024L) {
            return base.copy(
                status = StreamHealthStatus.STORAGE_LOW,
                humanMessage = "Stockage presque plein : le cache vidéo ne peut pas grandir."
            )
        }
        if (heapUsedRatio > 0.92f) {
            return base.copy(
                status = StreamHealthStatus.MEMORY_LOW,
                humanMessage = "Mémoire faible : le tampon est réduit pour éviter un plantage."
            )
        }
        if (videoMbps > 0.05f && speedMbps > 0.05f && margin < 0.95f) {
            val deficit = ((1.0 - margin) * 100.0).toInt()
            return base.copy(
                status = StreamHealthStatus.BANDWIDTH_DEFICIT,
                humanMessage = "Débit insuffisant (%.1f Mb/s pour un flux à %.1f Mb/s, déficit -%d %%.)"
                    .format(speedMbps, videoMbps, deficit)
            )
        }
        return base
    }

    /** Message court pour la ligne de télémétrie. */
    fun telemetry(speedMbps: Float, videoMbps: Float, marginPercent: Int, ecoSpeed: Float): String {
        val eco = if (ecoSpeed < 0.999f) " • [Éco %.2fx actif]".format(ecoSpeed) else ""
        val mo = speedMbps / 8.0
        return "Débit: %.1f Mb/s (%.2f Mo/s) | Flux: %.1f Mb/s (marge +%d%%)%s"
            .format(speedMbps, mo, videoMbps, marginPercent, eco)
    }
}
