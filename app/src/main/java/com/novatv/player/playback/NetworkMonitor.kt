package com.novatv.player.playback

/**
 * Collecte des métriques de transfert pour le moteur (spec §5). Les mesures
 * proviennent des transferts média réels, pas de tests de débit indépendants.
 */
class NetworkMonitor(private val engine: PlaybackRecoveryEngine) {
    private var consecutiveFailures: Int = 0
    private var recentRebuffer: Boolean = false
    private var lastThroughputBps: Double = 0.0

    fun recordTransfer(bytes: Long, durationMs: Long, httpStatus: Int) {
        val sample = engine.recordSample(bytes, durationMs)
        if (sample != null) lastThroughputBps = sample
        if (httpStatus in 200..299 || httpStatus == 0) {
            if (consecutiveFailures > 0) consecutiveFailures = 0
        } else {
            consecutiveFailures++
        }
        engine.diagnostics.record("network", "bytes=$bytes dur=${durationMs}ms http=$httpStatus")
    }

    fun recordFailure() { consecutiveFailures++ }

    fun resetFailures() { consecutiveFailures = 0 }

    fun setRecentRebuffer(v: Boolean) { recentRebuffer = v }

    fun consecutiveFailures(): Int = consecutiveFailures

    fun recentRebuffer(): Boolean = recentRebuffer

    fun lastThroughputBps(): Double = lastThroughputBps

    fun throughputEstimator(): ThroughputEstimator = engine.throughput
}