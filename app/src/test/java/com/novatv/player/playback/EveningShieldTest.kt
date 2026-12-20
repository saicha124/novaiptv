package com.novatv.player.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EveningShieldTest {

    @Test
    fun startsAtEcoSpeedWhenActive() {
        val shield = EveningShield()
        val speed = shield.configure(active = true)
        assertEquals(EveningShield.START_SPEED, speed, 0.001f)
        assertTrue(shield.active)
    }

    @Test
    fun dropsImmediatelyOnCriticalBuffer() {
        val shield = EveningShield()
        shield.configure(active = true)
        val next = shield.onTick(
            bufferedSec = 6.0,
            deficit = true,
            zeroSpeed = false,
            rebufferCount = 0,
            nowMs = System.currentTimeMillis() + 500L // même pendant le cooldown
        )
        assertEquals(0.60f, next)
    }

    @Test
    fun stepsUpGraduallyAfterRecoveryWithHysteresis() {
        val shield = EveningShield()
        val t0 = System.currentTimeMillis() + 20_000L
        shield.configure(active = true)
        // Chute critique à 0.60x
        val s1 = shield.onTick(bufferedSec = 5.0, deficit = true, zeroSpeed = false, rebufferCount = 0, nowMs = t0)
        assertEquals(0.60f, s1)

        // Pas de changement avant cooldown
        assertNull(shield.onTick(bufferedSec = 30.0, deficit = false, zeroSpeed = false, rebufferCount = 0, nowMs = t0 + 3_000L))

        // À 25 s de buffer après cooldown : remonte à 0.70x (sans devoir attendre 65 s !)
        val s2 = shield.onTick(bufferedSec = 25.0, deficit = false, zeroSpeed = false, rebufferCount = 0, nowMs = t0 + 15_000L)
        assertEquals(0.70f, s2)

        // À 40 s : remonte à 0.80x
        val s3 = shield.onTick(bufferedSec = 40.0, deficit = false, zeroSpeed = false, rebufferCount = 0, nowMs = t0 + 30_000L)
        assertEquals(0.80f, s3)

        // À 80 s depuis 0.80x : remonte progressivement palier par palier (0.90 → 0.94 → 1.00)
        val s4 = shield.onTick(bufferedSec = 80.0, deficit = false, zeroSpeed = false, rebufferCount = 0, nowMs = t0 + 45_000L)
        assertEquals(0.90f, s4)

        val s5 = shield.onTick(bufferedSec = 80.0, deficit = false, zeroSpeed = false, rebufferCount = 0, nowMs = t0 + 60_000L)
        assertEquals(EveningShield.START_SPEED, s5)

        val s6 = shield.onTick(bufferedSec = 80.0, deficit = false, zeroSpeed = false, rebufferCount = 0, nowMs = t0 + 75_000L)
        assertEquals(EveningShield.NORMAL_SPEED, s6)
    }

    @Test
    fun inactiveShieldDoesNothing() {
        val shield = EveningShield()
        assertEquals(EveningShield.NORMAL_SPEED, shield.configure(active = false), 0.001f)
        assertNull(shield.onTick(bufferedSec = 2.0, deficit = true, zeroSpeed = true, rebufferCount = 3))
    }

    @Test
    fun vodModeUsesGentleInvisibleSlowdownBeforeEmergency() {
        val shield = EveningShield()
        val t0 = System.currentTimeMillis() + 20_000L
        assertEquals(EveningShield.VOD_START_SPEED, shield.configure(active = true, vodMode = true), 0.001f)
        // Avec 40 s en cache et débit déficitaire : reste doux à 0.85x (ne plonge pas à 0.60x).
        val s1 = shield.onTick(bufferedSec = 40.0, deficit = true, zeroSpeed = false, rebufferCount = 0, nowMs = t0)
        assertEquals(0.85f, s1)
        // Ne remonte pas tant que le déficit continue (anti yo-yo).
        assertEquals(0.85f, shield.target(bufferedSec = 60.0, deficit = true, zeroSpeed = false), 0.001f)
        // Dès que le débit redevient sain avec 60 s de marge : remonte à 0.90x.
        assertEquals(0.90f, shield.target(bufferedSec = 60.0, deficit = false, zeroSpeed = false), 0.001f)
        // Urgence critique (<10 s) : 0.65x immédiat.
        val s2 = shield.onTick(bufferedSec = 8.0, deficit = true, zeroSpeed = false, rebufferCount = 0, nowMs = t0 + 500L)
        assertEquals(0.65f, s2)
    }
}
