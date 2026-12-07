package com.novatv.player.playback

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackRecoveryManagerTest {
    @Test
    fun shouldNotRetry404() {
        val m = PlaybackRecoveryManager(RecoveryConfig())
        assertFalse(m.shouldRetry(ErrorCategory.HTTP_404, 0))
    }

    @Test
    fun shouldRetryTimeout() {
        val m = PlaybackRecoveryManager(RecoveryConfig())
        assertTrue(m.shouldRetry(ErrorCategory.NETWORK_TIMEOUT, 0))
    }

    @Test
    fun retryDelayWithinBounds() {
        val m = PlaybackRecoveryManager(RecoveryConfig())
        val d = m.nextRetryDelayMs(1, false)
        assertTrue(d >= 1000L)
    }
}
