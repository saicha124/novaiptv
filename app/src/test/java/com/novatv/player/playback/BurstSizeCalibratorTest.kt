package com.novatv.player.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BurstSizeCalibratorTest {

    @Test
    fun startsAtFourMegabytes() {
        val cal = BurstSizeCalibrator()
        assertEquals(4L * 1024L * 1024L, cal.currentBytes)
    }

    @Test
    fun stepsDownWhenTailDropsSharply() {
        val cal = BurstSizeCalibrator()
        val down1 = cal.recordBurst(firstHalfMbps = 10.0, tailHalfMbps = 3.0, overallMbps = 5.0, requiredMbps = 5.0)
        assertEquals(2L * 1024L * 1024L, down1)
        val down2 = cal.recordBurst(firstHalfMbps = 8.0, tailHalfMbps = 2.0, overallMbps = 4.0, requiredMbps = 5.0)
        assertEquals(1L * 1024L * 1024L, down2)
        // Plancher à 1 Mo
        val floor = cal.recordBurst(firstHalfMbps = 8.0, tailHalfMbps = 1.0, overallMbps = 3.0, requiredMbps = 5.0)
        assertNull(floor)
        assertEquals(1L * 1024L * 1024L, cal.currentBytes)
    }

    @Test
    fun stepsUpAfterThreeFastStableBursts() {
        val cal = BurstSizeCalibrator()
        assertNull(cal.recordBurst(firstHalfMbps = 10.0, tailHalfMbps = 9.5, overallMbps = 9.8, requiredMbps = 5.0))
        assertNull(cal.recordBurst(firstHalfMbps = 10.0, tailHalfMbps = 9.5, overallMbps = 9.8, requiredMbps = 5.0))
        val up = cal.recordBurst(firstHalfMbps = 10.0, tailHalfMbps = 9.5, overallMbps = 9.8, requiredMbps = 5.0)
        assertEquals(8L * 1024L * 1024L, up)
        // Plafond à 8 Mo
        repeat(4) {
            assertNull(cal.recordBurst(firstHalfMbps = 15.0, tailHalfMbps = 14.0, overallMbps = 14.5, requiredMbps = 5.0))
        }
        assertEquals(8L * 1024L * 1024L, cal.currentBytes)
    }

    @Test
    fun resetsStreakOnSlowBurst() {
        val cal = BurstSizeCalibrator()
        assertNull(cal.recordBurst(firstHalfMbps = 9.0, tailHalfMbps = 8.5, overallMbps = 8.7, requiredMbps = 5.0))
        assertNull(cal.recordBurst(firstHalfMbps = 9.0, tailHalfMbps = 8.5, overallMbps = 8.7, requiredMbps = 5.0))
        assertNull(cal.recordBurst(firstHalfMbps = 4.0, tailHalfMbps = 3.8, overallMbps = 3.9, requiredMbps = 5.0))
        assertNull(cal.recordBurst(firstHalfMbps = 9.0, tailHalfMbps = 8.5, overallMbps = 8.7, requiredMbps = 5.0))
        assertEquals(4L * 1024L * 1024L, cal.currentBytes)
    }
}
