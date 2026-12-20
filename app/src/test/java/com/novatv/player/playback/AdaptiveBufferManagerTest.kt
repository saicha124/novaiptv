package com.novatv.player.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveBufferManagerTest {

    @Test
    fun throughputDecaysDuringSilence() {
        val mgr = AdaptiveBufferManager()
        mgr.reset(bitrateBps = 4_000_000.0, nowMs = 0L)
        // 1 MB/s = 8 Mbps pendant 2 s
        mgr.recordBytesDownloaded(1_000_000L, nowMs = 500L)
        mgr.recordBytesDownloaded(1_000_000L, nowMs = 1_500L)
        val initial = mgr.downloadMbps()
        assertTrue("Initial speed should be > 4 Mbps, got $initial", initial > 4.0)

        // Silence réseau de 10 s (non causé par un tampon plein).
        mgr.onTick(nowMs = 11_500L, bufferFullPaused = false)
        val afterSilence = mgr.downloadMbps()
        assertTrue("Speed should decay during silence ($afterSilence < $initial)", afterSilence < initial * 0.5)
        assertTrue(mgr.isStalled(nowMs = 11_500L))
    }

    @Test
    fun throughputDoesNotDecayWhenPausedForFullBuffer() {
        val mgr = AdaptiveBufferManager()
        mgr.reset(bitrateBps = 4_000_000.0, nowMs = 0L)
        mgr.recordBytesDownloaded(1_000_000L, nowMs = 500L)
        mgr.recordBytesDownloaded(1_000_000L, nowMs = 1_500L)
        val initial = mgr.downloadMbps()

        mgr.onTick(nowMs = 15_000L, bufferFullPaused = true)
        assertEquals(initial, mgr.downloadMbps(), 0.001)
    }

    @Test
    fun deficitDetectedCorrectly() {
        val mgr = AdaptiveBufferManager()
        val t0 = 10_000L
        mgr.reset(bitrateBps = 5_000_000.0, nowMs = t0)
        assertEquals(5.0, mgr.videoMbps(), 0.001)
        mgr.recordBytesDownloaded(200_000L, nowMs = t0 + 1_000L) // 1.6 Mbps
        assertEquals(1.6, mgr.downloadMbps(), 0.01)
        assertTrue(mgr.isBandwidthDeficit())

        mgr.recordBytesDownloaded(1_500_000L, nowMs = t0 + 2_000L) // 12 Mbps
        mgr.recordBytesDownloaded(1_500_000L, nowMs = t0 + 3_000L)
        mgr.recordBytesDownloaded(1_500_000L, nowMs = t0 + 4_000L)
        mgr.recordBytesDownloaded(1_500_000L, nowMs = t0 + 5_000L)
        assertFalse("Should not be in deficit at ${mgr.downloadMbps()} Mbps vs ${mgr.videoMbps()} Mbps", mgr.isBandwidthDeficit())
        assertTrue(mgr.ratio() > 1.0)
    }

    @Test
    fun bitrateHintDetectsResolutionFromTitle() {
        val uhd = AdaptiveBufferManager()
        uhd.updateBitrateHint("Dune Part Two 4K UHD HDR")
        assertEquals(14.0, uhd.videoMbps(), 0.01)

        val fhd = AdaptiveBufferManager()
        fhd.updateBitrateHint("Gladiator II 1080p BluRay")
        assertEquals(6.5, fhd.videoMbps(), 0.01)

        val hd = AdaptiveBufferManager()
        hd.updateBitrateHint("Serie S01E01 720p HD")
        assertEquals(3.5, hd.videoMbps(), 0.01)

        val plain = AdaptiveBufferManager()
        plain.updateBitrateHint("Film VF")
        assertEquals(5.0, plain.videoMbps(), 0.01)
    }
}
