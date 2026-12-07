package com.novatv.player.playback

import org.junit.Assert.assertEquals
import org.junit.Test

class NetworkClassifierTest {
    @Test
    fun stableWhenEnoughThroughput() {
        val c = NetworkClassifier(RecoveryConfig())
        val state = c.classify(16_000_000.0, 8_000_000.0, 20.0, 0, false)
        assertEquals(NetworkState.STABLE, state)
    }

    @Test
    fun unstableWhenLowBuffer() {
        val c = NetworkClassifier(RecoveryConfig())
        val state = c.classify(12_000_000.0, 8_000_000.0, 2.0, 0, false)
        assertEquals(NetworkState.UNSTABLE, state)
    }
}
