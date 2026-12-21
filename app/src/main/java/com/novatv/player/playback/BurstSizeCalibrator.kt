package com.novatv.player.playback

/**
 * Calibration adaptative de la taille des requêtes Micro-Burst Range
 * (`1 Mo -> 2 Mo -> 4 Mo -> 8 Mo`) pour s'aligner automatiquement sur le seuil
 * `limit_rate_after` du serveur nginx sans déclencher de bridage en fin de bloc.
 */
class BurstSizeCalibrator(
    initialBytes: Long = DEFAULT_BYTES
) {
    companion object {
        val TIERS_BYTES = longArrayOf(
            1L * 1024L * 1024L,
            2L * 1024L * 1024L,
            4L * 1024L * 1024L,
            8L * 1024L * 1024L
        )
        const val DEFAULT_BYTES = 4L * 1024L * 1024L
        const val REQUIRED_HIGH_STREAK = 3
        const val TAIL_DROP_RATIO = 0.55
        const val HIGH_SPEED_MULTIPLIER = 1.30
    }

    @Volatile
    private var tierIndex: Int = TIERS_BYTES.indexOfFirst { it == initialBytes }.let {
        if (it >= 0) it else 2
    }

    @Volatile
    private var highStreak: Int = 0

    val currentBytes: Long get() = TIERS_BYTES[tierIndex]

    fun reset(initialBytes: Long = DEFAULT_BYTES) {
        tierIndex = TIERS_BYTES.indexOfFirst { it == initialBytes }.let {
            if (it >= 0) it else 2
        }
        highStreak = 0
    }

    /**
     * Enregistre le résultat d'un micro-burst complet.
     *
     * @return la nouvelle taille en octets si elle a changé, sinon `null`.
     */
    fun recordBurst(
        firstHalfMbps: Double,
        tailHalfMbps: Double,
        overallMbps: Double,
        requiredMbps: Double
    ): Long? {
        val before = currentBytes
        val tailDropped = firstHalfMbps > 0.0 && tailHalfMbps > 0.0 &&
            tailHalfMbps < firstHalfMbps * TAIL_DROP_RATIO
        if (tailDropped) {
            highStreak = 0
            if (tierIndex > 0) tierIndex--
            return currentBytes.takeIf { it != before }
        }
        val target = requiredMbps.coerceAtLeast(1.0)
        if (overallMbps >= target * HIGH_SPEED_MULTIPLIER) {
            highStreak++
            if (highStreak >= REQUIRED_HIGH_STREAK) {
                highStreak = 0
                if (tierIndex < TIERS_BYTES.lastIndex) tierIndex++
            }
        } else if (overallMbps < target) {
            highStreak = 0
        }
        return currentBytes.takeIf { it != before }
    }
}
