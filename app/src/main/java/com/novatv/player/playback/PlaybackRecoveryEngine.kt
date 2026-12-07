package com.novatv.player.playback

class PlaybackRecoveryEngine(val config: RecoveryConfig = RecoveryConfig()) {
    val throughput = ThroughputEstimator(config)
    val classifier = NetworkClassifier(config)
    val decisions = AdaptiveDecisionEngine(config)
    val recovery = PlaybackRecoveryManager(config)
    val diagnostics = DiagnosticsManager()

    fun recordSample(bytes: Long, durationMs: Long): Double? {
        val v = throughput.sample(bytes, durationMs)
        if (v != null) diagnostics.record("throughput", "%.0f bps".format(v))
        return v
    }

    fun classifyNetwork(
        mediaBitrateBps: Double,
        bufferSec: Double,
        consecutiveFailures: Int,
        recentRebuffer: Boolean,
        shortTermBps: Double = throughput.shortTermBps()
    ): NetworkState =
        classifier.classify(throughput.smoothedBps(), mediaBitrateBps, bufferSec, consecutiveFailures, recentRebuffer, shortTermBps)

    fun decide(
        mediaBitrateBps: Double,
        bufferSec: Double,
        mediaType: MediaType,
        hasAlternativeRendition: Boolean,
        consecutiveFailures: Int = 0,
        recentRebuffer: Boolean = false
    ): AdaptiveDecision {
        val state = classifyNetwork(mediaBitrateBps, bufferSec, consecutiveFailures, recentRebuffer, throughput.shortTermBps())
        return decisions.decide(throughput.smoothedBps(), mediaBitrateBps, bufferSec, state, hasAlternativeRendition, mediaType)
    }

    fun onError(httpStatus: Int, cause: Throwable?): ErrorCategory {
        val cat = recovery.classifyError(httpStatus, cause)
        diagnostics.record("error", "${cat.name} http=$httpStatus")
        return cat
    }

    fun isEveningHour(hour: Int): Boolean =
        hour in config.eveningStartHour until config.eveningEndHour
}
