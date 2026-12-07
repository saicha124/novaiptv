package com.novatv.player.playback

class ThroughputEstimator(private val config: RecoveryConfig) {
    private var smoothed: Double = 0.0
    private var shortTerm: Double = 0.0
    private var hasValue: Boolean = false

    fun sample(bytes: Long, durationMs: Long): Double? {
        // Ignorer les transferts trop petits/rapides pour être représentatifs (spec §5.3).
        if (bytes < 256 || durationMs < 10) return null
        val bps = bytes * 8.0 * 1000.0 / durationMs
        if (bps <= 0.0 || !bps.isFinite()) return null
        if (!hasValue) {
            smoothed = bps
            shortTerm = bps
            hasValue = true
            return smoothed
        }
        smoothed = config.ewmaAlpha * bps + (1 - config.ewmaAlpha) * smoothed
        // short-term reacts faster to drops
        shortTerm = 0.5 * bps + 0.5 * shortTerm
        return smoothed
    }

    fun smoothedBps(): Double = if (hasValue) smoothed else 0.0
    fun shortTermBps(): Double = if (hasValue) shortTerm else 0.0
    fun hasValue(): Boolean = hasValue

    fun reset() {
        smoothed = 0.0
        shortTerm = 0.0
        hasValue = false
    }
}
