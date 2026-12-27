package com.novatv.player.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TsStampFixerTest {

    private val tick = 90_000L
    private val frame = 3_600L
    private val videoPid = 0x100

    private fun buildPacket(pid: Int, pts: Long): ByteArray {
        val b = ByteArray(188)
        b[0] = 0x47
        b[1] = (0x40 or ((pid shr 8) and 0x1F)).toByte()
        b[2] = (pid and 0xFF).toByte()
        b[3] = 0x10 // afc = 1 (payload seul)
        val pay = 4
        b[pay] = 0
        b[pay + 1] = 0
        b[pay + 2] = 1
        b[pay + 3] = 0xE0.toByte() // flux vidéo
        b[pay + 7] = 0x80.toByte() // PTS seul
        b[pay + 8] = 5
        writePts(b, pay + 9, pts)
        return b
    }

    private fun writePts(b: ByteArray, at: Int, pts: Long) {
        b[at] = (0x21 or (((pts shr 30) and 0x07).toInt() shl 1)).toByte()
        b[at + 1] = ((pts shr 22) and 0xFF).toByte()
        b[at + 2] = ((((pts shr 15) and 0x7F).toInt() shl 1) or 0x01).toByte()
        b[at + 3] = ((pts shr 7) and 0xFF).toByte()
        b[at + 4] = (((pts and 0x7F).toInt() shl 1) or 0x01).toByte()
    }

    private fun readPtsAt(b: ByteArray, at: Int): Long {
        val b0 = b[at].toLong() and 0xFF
        val b1 = b[at + 1].toLong() and 0xFF
        val b2 = b[at + 2].toLong() and 0xFF
        val b3 = b[at + 3].toLong() and 0xFF
        val b4 = b[at + 4].toLong() and 0xFF
        return ((((b0 shr 1) and 0x07) shl 30) or
            (b1 shl 22) or
            (((b2 shr 1) and 0x7F) shl 15) or
            (b3 shl 7) or
            ((b4 shr 1) and 0x7F))
    }

    private fun isNullPacket(b: ByteArray): Boolean {
        val pid = ((b[1].toInt() and 0x1F) shl 8) or (b[2].toInt() and 0xFF)
        return pid == 0x1FFF
    }

    private val padding = ByteArray(188).apply { this[0] = 0x47 }

    private fun feedFrame(fixer: TsStampFixer, pkt: ByteArray) {
        val buf = ByteArray(188 * 2)
        System.arraycopy(pkt, 0, buf, 0, 188)
        System.arraycopy(padding, 0, buf, 188, 188)
        fixer.feed(buf, 0, buf.size)
    }

    private fun outPts(fixer: TsStampFixer): Long {
        val buf = fixer.buffer
        val start = fixer.outStart
        assertTrue(fixer.outLen >= 188)
        val pkt = ByteArray(188)
        System.arraycopy(buf, start, pkt, 0, 188)
        if (isNullPacket(pkt)) return -1L
        return readPtsAt(pkt, 4 + 9)
    }

    /** Flux sain 25 i/s : la cadence apprise est conservée, aucun doublon. */
    @Test
    fun healthyStreamKeepsUniformSpacing() {
        val fixer = TsStampFixer("test")
        var raw = 10_000L
        var prev = -1L
        var emitted = 0
        repeat(60) {
            val pkt = buildPacket(videoPid, raw)
            feedFrame(fixer, pkt)
            val out = outPts(fixer)
            assertTrue("aucun paquet nul attendu", out >= 0L)
            if (prev >= 0L) {
                assertEquals(frame, out - prev)
            }
            prev = out
            emitted++
            raw += frame
        }
        assertEquals(0L, fixer.droppedCount)
        assertEquals(60, emitted)
        assertEquals(prev, fixer.lastOutputPts)
    }

    /** Flux sain 50 i/s : la cadence réelle (1800 ticks) est apprise,
     *  l'espacement reste régulier et aucune image n'est perdue. */
    @Test
    fun healthy50FpsStreamKeepsRegularSpacing() {
        val fixer = TsStampFixer("test")
        val step50 = 1_800L
        var raw = 10_000L
        var prev = -1L
        repeat(45) {
            val pkt = buildPacket(videoPid, raw)
            feedFrame(fixer, pkt)
            val out = outPts(fixer)
            assertTrue("aucun paquet nul attendu", out >= 0L)
            if (prev >= 0L) {
                val delta = out - prev
                assertTrue("espacement régulier", delta == step50 || delta == frame)
            }
            prev = out
            raw += step50
            Thread.sleep(20)
        }
        assertEquals(0L, fixer.droppedCount)
    }

    /** Rafale en mode dérive : le pas reste lié à la durée d'image et le
     *  budget de dérive n'est jamais dépassé (les images en trop sont abandonnées). */
    @Test
    fun burstInDriftModeRespectsBudgetAndSpacing() {
        val fixer = TsStampFixer("test")
        // Source en dérive avec sauts (> FWD_LIMIT) pour que l'apprentissage
        // ne se déclenche pas et que le budget reste sur une seule ancre.
        val rawStep = 200_000L
        val count = 2000
        val input = ByteArray(188 * count)
        var raw = 50_000L
        repeat(count) { i ->
            val pkt = buildPacket(videoPid, raw)
            System.arraycopy(pkt, 0, input, i * 188, 188)
            raw += rawStep
        }
        // Une seule rafale : toutes les images arrivent en même temps.
        fixer.feed(input, 0, input.size)

        var prev = -1L
        var first = -1L
        var nulls = 0L
        for (i in 0 until count) {
            val pkt = ByteArray(188)
            System.arraycopy(fixer.buffer, fixer.outStart + i * 188, pkt, 0, 188)
            if (isNullPacket(pkt)) {
                nulls++
            } else {
                val out = readPtsAt(pkt, 4 + 9)
                if (first < 0L) first = out
                if (prev >= 0L) {
                    val delta = out - prev
                    assertTrue("PTS strictement croissant", delta > 0L)
                    assertEquals("espacement = durée d'image apprise", frame, delta)
                }
                prev = out
            }
        }
        assertTrue("le budget doit abandonner des images en rafale", fixer.droppedCount > 0L)
        assertEquals("chaque image abandonnée devient un paquet nul", fixer.droppedCount, nulls)
        // Avance maximale = marge de 2 s + un pas.
        val lead = prev - first
        val marginTicks = 2 * tick + frame
        assertTrue("avance bornée par la marge de dérive", lead <= marginTicks)
        assertEquals(prev, fixer.lastOutputPts)
    }
}
