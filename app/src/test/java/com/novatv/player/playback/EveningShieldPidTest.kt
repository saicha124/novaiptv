package com.novatv.player.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EveningShieldPidTest {

    @Test
    fun slowsSmoothlyUnderDeficitAndCatchesUpWhenBufferHuge() {
        val shield = EveningShield()
        shield.configure(active = true, vodMode = true)
        val low = shield.smoothSpeed(bufferedSec = 25.0, deficit = true, zeroSpeed = false)
        assertTrue("expected slowdown under deficit, got $low", low <= 0.90f && low >= 0.85f)

        val shield2 = EveningShield()
        shield2.configure(active = true, vodMode = true)
        val catchUp = shield2.smoothSpeed(bufferedSec = 110.0, deficit = false, zeroSpeed = false)
        assertTrue("expected gentle catch-up >= 1.00, got $catchUp", catchUp in 1.00f..1.03f)

        val shieldOff = EveningShield()
        shieldOff.configure(active = false, vodMode = true)
        assertEquals(1.0f, shieldOff.smoothSpeed(bufferedSec = 5.0, deficit = true, zeroSpeed = true), 0.001f)
    }
}
