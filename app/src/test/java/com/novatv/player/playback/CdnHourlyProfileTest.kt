package com.novatv.player.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CdnHourlyProfileTest {

    @Test
    fun learnsAndSerializesHourlyThroughput() {
        val p = CdnHourlyProfile()
        p.record("cdn.example.com", 21, 1.0)
        p.record("cdn.example.com", 21, 1.2)
        p.record("cdn.example.com", 9, 12.0)

        val restored = CdnHourlyProfile(p.serialize())
        assertTrue(restored.shouldPreferLightQuality("cdn.example.com", 21))
        assertFalse(restored.shouldPreferLightQuality("cdn.example.com", 9))
        assertEquals(90, restored.recommendedStartDelaySec("cdn.example.com", 21))
        assertEquals(10, restored.recommendedStartDelaySec("cdn.example.com", 9))
        assertEquals(1L * 1024L * 1024L, restored.recommendedBurstBytes("cdn.example.com", 21))
        assertEquals(8L * 1024L * 1024L, restored.recommendedBurstBytes("cdn.example.com", 9))
    }
}
