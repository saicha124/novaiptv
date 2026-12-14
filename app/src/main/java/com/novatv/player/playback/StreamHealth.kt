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
}

/**
 * Lecture d'un état réseau et HTTP (guide §9.8). Le message dit ce qui se passe
 * en français simple, avec les chiffres mesurés quand ils existent.
 */
object StreamDiagnostics {

    /** Message court pour la ligne de télémétrie. */
    fun telemetry(speedMbps: Float, videoMbps: Float, marginPercent: Int, ecoSpeed: Float): String {
        val eco = if (ecoSpeed < 0.999f) " • [Éco %.2fx actif]".format(ecoSpeed) else ""
        val mo = speedMbps / 8.0
        return "Débit: %.1f Mb/s (%.2f Mo/s) | Flux: %.1f Mb/s (marge +%d%%)%s"
            .format(speedMbps, mo, videoMbps, marginPercent, eco)
    }
}
