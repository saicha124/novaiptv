package com.novatv.player.playback

class AdaptiveDecisionEngine(private val config: RecoveryConfig) {
    private var lastQualityChangeMs: Long = 0L

    fun decide(
        throughputBps: Double,
        mediaBitrateBps: Double,
        bufferSec: Double,
        networkState: NetworkState,
        hasAlternativeRendition: Boolean,
        mediaType: MediaType,
        nowMs: Long = System.currentTimeMillis()
    ): AdaptiveDecision {
        val required = if (mediaBitrateBps > 0.0) mediaBitrateBps else throughputBps * 0.5
        val stableBufferThreshold = if (mediaType == MediaType.LIVE) 8.0 else 12.0
        val result = when {
            networkState == NetworkState.STABLE && bufferSec >= stableBufferThreshold -> AdaptiveDecision.KEEP
            throughputBps < required && hasAlternativeRendition -> AdaptiveDecision.SWITCH_RENDITION
            throughputBps < required && !hasAlternativeRendition ->
                if (bufferSec < 5.0) AdaptiveDecision.PREPARE_RECOVERY else AdaptiveDecision.REDUCE_QUALITY
            bufferSec < 5.0 -> AdaptiveDecision.PREPARE_RECOVERY
            networkState == NetworkState.VARIABLE -> AdaptiveDecision.INCREASE_BUFFER
            networkState == NetworkState.STABLE -> AdaptiveDecision.KEEP
            else -> AdaptiveDecision.WAIT_STABILITY
        }
        // Hystérèse bornée : évite le basculement qualité dans la fenêtre stable.
        val isQualityChange = result in setOf(
            AdaptiveDecision.REDUCE_QUALITY, AdaptiveDecision.SWITCH_RENDITION,
            AdaptiveDecision.INCREASE_BUFFER, AdaptiveDecision.PREPARE_RECOVERY
        )
        if (isQualityChange && lastQualityChangeMs > 0L &&
            nowMs - lastQualityChangeMs < config.stableWaitMs
        ) {
            return AdaptiveDecision.KEEP
        }
        if (isQualityChange) lastQualityChangeMs = nowMs
        return result
    }

    fun resetHysteresis() { lastQualityChangeMs = 0L }

    fun bufferTarget(mediaType: MediaType): Int =
        if (mediaType == MediaType.LIVE) config.liveMaxBufferSec else config.vodMaxBufferSec

    fun startupBuffer(mediaType: MediaType, rebuffer: Boolean): Int =
        if (mediaType == MediaType.LIVE) {
            if (rebuffer) config.liveRebufferStartupSec else config.liveStartupBufferSec
        } else {
            if (rebuffer) config.vodRebufferStartupSec else config.vodStartupBufferSec
        }
}