package com.novatv.player.playback

import org.junit.Assert.assertTrue
import org.junit.Test

class ThroughputEstimatorTest {
    @Test
    fun sampleComputesEwma() {
        val est = ThroughputEstimator(RecoveryConfig())
        val first = est.sample(1000, 1000) // 8000 bps
        assertTrue(first != null && first > 0)
        est.sample(2000, 1000)
        assertTrue(est.smoothedBps() > 0)
    }

    @Test
    fun invalidSamplesIgnored() {
        val est = ThroughputEstimator(RecoveryConfig())
        org.junit.Assert.assertNull(est.sample(0, 1000))
        org.junit.Assert.assertNull(est.sample(1000, 0))
    }
}
