package com.novatv.player.playback

class NetworkClassifier(private val config: RecoveryConfig) {
    fun classify(
        throughputBps: Double,
        mediaBitrateBps: Double,
        bufferSec: Double,
        consecutiveFailures: Int,
        recentRebuffer: Boolean,
        shortTermBps: Double = 0.0
    ): NetworkState {
        if (throughputBps <= 0.0) {
            return if (consecutiveFailures > 0 || bufferSec < 3.0) NetworkState.UNSTABLE else NetworkState.VARIABLE
        }
        val required = if (mediaBitrateBps > 0.0) mediaBitrateBps else throughputBps * 0.5
        val safeTarget = required / config.safetyMargin
        val enough = throughputBps >= safeTarget
        val bufferLow = bufferSec < 5.0
        val bufferDeclining = bufferSec < 8.0
        // Détection de chute soudaine via l'estimation court terme (spec §5.3).
        val shortTerm = if (shortTermBps > 0.0) shortTermBps else throughputBps
        val suddenDrop = if (mediaBitrateBps > 0.0) {
            shortTerm < required * 0.5 && throughputBps < required
        } else {
            throughputBps > 0.0 && shortTerm < throughputBps * 0.5
        }
        return when {
            enough && !bufferDeclining && consecutiveFailures == 0 && !recentRebuffer && !suddenDrop ->
                NetworkState.STABLE
            throughputBps < required || bufferLow || consecutiveFailures >= 2 || recentRebuffer || suddenDrop ->
                NetworkState.UNSTABLE
            else -> NetworkState.VARIABLE
        }
    }
}
