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

    /** PTS vidéo présent dans la sortie du filtre, ou -1 si aucun paquet vidéo. */
    private fun videoOutPts(fixer: TsStampFixer): Long {
        var p = fixer.outStart
        val end = fixer.outStart + fixer.outLen
        while (p + 188 <= end) {
            val pid = ((fixer.buffer[p + 1].toInt() and 0x1F) shl 8) or
                (fixer.buffer[p + 2].toInt() and 0xFF)
            if (pid == videoPid) return readPtsAt(fixer.buffer, p + 4 + 9)
            p += 188
        }
        return -1L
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

    /** Rafale de préchargement (DVR) : aucune image n'est abandonnée, les PTS
     *  restent strictement croissants et régulièrement espacés. */
    @Test
    fun burstPrefetchKeepsAllFramesAndSpacing() {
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
        assertEquals("aucune image abandonnée", 0L, fixer.droppedCount)
        assertEquals("aucun paquet nul", 0L, nulls)
        assertEquals("toutes les images sortent", (count - 1).toLong() * frame, prev - first)
        assertEquals(prev, fixer.lastOutputPts)
    }

    /** Préchargement DVR d'un flux 50 i/s : 300 images livrées d'un coup puis
     *  en temps réel. La cadence 1800 ticks est apprise malgré la rafale et
     *  aucune image n'est abandonnée (pas de ralenti). */
    @Test
    fun burstPrefetch50FpsLearnsCadenceAndKeepsAllFrames() {
        val fixer = TsStampFixer("test")
        val step50 = 1_800L
        var raw = 10_000L
        val burstCount = 300
        val burst = ByteArray(188 * burstCount)
        repeat(burstCount) { i ->
            val pkt = buildPacket(videoPid, raw)
            System.arraycopy(pkt, 0, burst, i * 188, 188)
            raw += step50
        }
        // Toute la rafale arrive dans la même milliseconde.
        fixer.feed(burst, 0, burst.size)
        assertEquals("aucune image abandonnée pendant la rafale", 0L, fixer.droppedCount)

        var prev = -1L
        var lastDelta = 0L
        for (i in 0 until burstCount) {
            val pkt = ByteArray(188)
            System.arraycopy(fixer.buffer, fixer.outStart + i * 188, pkt, 0, 188)
            assertTrue("aucun paquet nul", !isNullPacket(pkt))
            val out = readPtsAt(pkt, 4 + 9)
            if (prev >= 0L) {
                val delta = out - prev
                assertTrue("PTS strictement croissant", delta > 0L)
                lastDelta = delta
            }
            prev = out
        }
        assertEquals("pas 50 i/s appris", step50, lastDelta)
    }

    /** Flux 25 i/s avec images B (PTS réordonnés, ordre IPBB) : en ordre
     *  d'affichage les PTS de sortie restent strictement croissants et
     *  espacés de 3600 ticks, sans aucun abandon. */
    @Test
    fun reorderedPtsStreamKeepsStandardStep() {
        val fixer = TsStampFixer("test")
        // Ordre de décodage type IPBB : 0, 3, 1, 2, 6, 4, 5, ...
        val frames = ArrayList<Long>()
        frames.add(10_000L)
        var k = 3
        while (frames.size + 3 <= 120) {
            frames.add(10_000L + k * frame)
            frames.add(10_000L + (k - 2) * frame)
            frames.add(10_000L + (k - 1) * frame)
            k += 3
        }
        // PTS de sortie indexé par PTS source, puis trié en ordre d'affichage.
        val outByRaw = HashMap<Long, Long>()
        for (raw in frames) {
            feedFrame(fixer, buildPacket(videoPid, raw))
            val out = outPts(fixer)
            assertTrue("aucun paquet nul attendu", out >= 0L)
            outByRaw[raw] = out
        }
        val sorted = outByRaw.keys.sorted()
        var prev = -1L
        var lastDelta = 0L
        for (raw in sorted) {
            val out = outByRaw.getValue(raw)
            if (prev >= 0L) {
                val delta = out - prev
                assertEquals("espacement régulier en ordre d'affichage", frame, delta)
                lastDelta = delta
            }
            prev = out
        }
        assertEquals(frame, lastDelta)
        assertEquals(0L, fixer.droppedCount)
        // L'ordre de décodage garde ses PTS réordonnés (image B avant sa
        // référence), comme dans le flux source.
        val outDecode = frames.map { outByRaw.getValue(it) }
        assertTrue("image B garde un PTS antérieur", outDecode[2] < outDecode[1])
    }

    /** Même PTS répété dans deux paquets PES (image coupée en deux) :
     *  le pas appris reste 1800 ticks (50 i/s), pas 1500. */
    @Test
    fun repeatedPtsInSplitPesKeepsCadence() {
        val fixer = TsStampFixer("test")
        val step50 = 1_800L
        var raw = 10_000L
        var prev = -1L
        var lastDelta = 0L
        repeat(120) {
            repeat(2) {
                feedFrame(fixer, buildPacket(videoPid, raw))
                val out = outPts(fixer)
                assertTrue("aucun paquet nul attendu", out >= 0L)
                if (prev >= 0L) lastDelta = out - prev
                prev = out
            }
            raw += step50
        }
        assertEquals("pas 50 i/s stable malgré les PTS répétés", step50, lastDelta)
        assertEquals(0L, fixer.droppedCount)
    }

    /** Flux 50 i/s avec images B réordonnées : en ordre d'affichage le pas
     *  reste 1800 ticks, strictement croissant, sans trou. */
    @Test
    fun reorderedPtsStream50FpsKeepsCadence() {
        val fixer = TsStampFixer("test")
        val step50 = 1_800L
        val frames = ArrayList<Long>()
        frames.add(10_000L)
        var k = 3
        while (frames.size + 3 <= 240) {
            frames.add(10_000L + k * step50)
            frames.add(10_000L + (k - 2) * step50)
            frames.add(10_000L + (k - 1) * step50)
            k += 3
        }
        val outByRaw = HashMap<Long, Long>()
        for (raw in frames) {
            feedFrame(fixer, buildPacket(videoPid, raw))
            val out = outPts(fixer)
            assertTrue("aucun paquet nul attendu", out >= 0L)
            outByRaw[raw] = out
        }
        val sorted = outByRaw.keys.sorted()
        var prev = -1L
        var lastDelta = 0L
        for (raw in sorted) {
            val out = outByRaw.getValue(raw)
            if (prev >= 0L) {
                val delta = out - prev
                assertTrue("PTS strictement croissant en ordre d'affichage", delta > 0L)
                lastDelta = delta
            }
            prev = out
        }
        assertEquals("pas 50 i/s en ordre d'affichage", step50, lastDelta)
        // Les 60 dernières images (après apprentissage) sont espacées de 1800.
        val tail = sorted.takeLast(60).map { outByRaw.getValue(it) }
        for (i in 1 until tail.size) {
            assertEquals(step50, tail[i] - tail[i - 1])
        }
        assertEquals(0L, fixer.droppedCount)
    }

    /** Après un saut, la première image reçue est une image P (pas la
     *  première en ordre d'affichage) : les images B qui suivent, avec un
     *  PTS source plus petit, doivent rester au-dessus du maximum déjà sorti,
     *  sans doublon, et la grille reste régulière. */
    @Test
    fun bFramesAfterJumpStayAbovePreviousMax() {
        val fixer = TsStampFixer("test")
        val base = 10_000L
        // Flux IPBB 25 i/s sain : 0, 3, 1, 2, 6, 4, 5, 9, 7, 8, ...
        val learn = ArrayList<Long>()
        learn.add(base)
        var p = 3
        while (learn.size < 400) {
            learn.add(base + p * frame)
            learn.add(base + (p - 2) * frame)
            learn.add(base + (p - 1) * frame)
            p += 3
        }
        var lastRaw = base
        var maxBefore = -1L
        for (raw in learn) {
            feedFrame(fixer, buildPacket(videoPid, raw))
            val out = outPts(fixer)
            assertTrue("aucun paquet nul attendu", out >= 0L)
            if (out > maxBefore) maxBefore = out
            lastRaw = raw
        }
        assertTrue(maxBefore > 0L)

        // Saut de +10 s : la première image reçue est une image P (k+2),
        // suivie des images B k et k+1 qui la précèdent à l'affichage.
        val k = p
        val newBase = lastRaw + 900_000L + 10_000L
        val raws = ArrayList<Long>()
        raws.add(newBase + (k + 2) * frame)
        raws.add(newBase + k * frame)
        raws.add(newBase + (k + 1) * frame)
        for (j in 1 until 10) {
            val c = k + j * 3
            raws.add(newBase + (c + 2) * frame)
            raws.add(newBase + c * frame)
            raws.add(newBase + (c + 1) * frame)
        }
        val after = ArrayList<Pair<Long, Long>>() // (PTS source, PTS sortie)
        for (raw in raws) {
            feedFrame(fixer, buildPacket(videoPid, raw))
            val out = outPts(fixer)
            assertTrue("aucun paquet nul attendu", out >= 0L)
            after.add(raw to out)
        }
        // Tous les PTS sortis après le saut sont > maxBefore et uniques.
        val outs = after.map { it.second }
        assertEquals("aucun doublon de PTS", outs.size, outs.toSet().size)
        for (o in outs) {
            assertTrue("PTS après saut au-dessus du maximum précédent", o > maxBefore)
        }
        // En ordre d'affichage, la grille reste régulière (pas de trou).
        val sorted = after.sortedBy { it.first }
        for (i in 1 until sorted.size) {
            assertTrue("PTS strictement croissant", sorted[i].second > sorted[i - 1].second)
            assertEquals("espacement régulier", frame, sorted[i].second - sorted[i - 1].second)
        }
        assertEquals(0L, fixer.droppedCount)
    }

    /** Après une reconnexion, la source renvoie du contenu déjà vu (saut
     *  d'horodatage négatif) : ce contenu est ignoré jusqu'à rattraper la
     *  position déjà affichée, puis la grille reprend sans trou. */
    @Test
    fun negativeJumpSkipsReplayedContentUntilCatchUp() {
        val fixer = TsStampFixer("test")
        val base = 10_000L
        var raw = base
        repeat(220) {
            feedFrame(fixer, buildPacket(videoPid, raw))
            raw += frame
        }
        val maxBefore = outPts(fixer)
        val lastRaw = raw - frame
        // Saut négatif de 10 s : la source rejoue le contenu déjà vu.
        var replayRaw = lastRaw - 10 * tick
        var skipped = 0
        while (replayRaw <= lastRaw) {
            feedFrame(fixer, buildPacket(videoPid, replayRaw))
            assertEquals("contenu rejoué ignoré", -1L, videoOutPts(fixer))
            replayRaw += frame
            skipped++
        }
        assertTrue("du contenu rejoué a été ignoré", skipped > 100)
        // La source rattrape la position affichée : la sortie reprend.
        var prev = maxBefore
        val kept = ArrayList<Long>()
        repeat(20) {
            feedFrame(fixer, buildPacket(videoPid, replayRaw))
            val out = videoOutPts(fixer)
            assertTrue("reprise au-dessus de la position affichée", out > prev)
            assertEquals("grille régulière après reprise", frame, out - prev)
            kept.add(out)
            prev = out
            replayRaw += frame
        }
        assertEquals("aucun doublon après reprise", 20, kept.toSet().size)
        assertEquals(0L, fixer.droppedCount)
    }

    /** Relance de l'amont sur un film ou un seek : l'état d'ignorance du
     *  rejeu est remis à zéro ; le premier paquet de la nouvelle lecture sort. */
    @Test
    fun resetReplayGuardClearsOldSkipState() {
        val fixer = TsStampFixer("test")
        var raw = 10_000L
        repeat(220) {
            feedFrame(fixer, buildPacket(videoPid, raw))
            raw += frame
        }
        val lastRaw = raw - frame
        // Saut négatif de 10 s : le rejeu est ignoré.
        var replayRaw = lastRaw - 10 * tick
        repeat(10) {
            feedFrame(fixer, buildPacket(videoPid, replayRaw))
            assertEquals("contenu rejoué ignoré", -1L, videoOutPts(fixer))
            replayRaw += frame
        }
        // Nouvelle lecture (film ou seek) : on oublie le rejeu en cours.
        fixer.resetReplayGuard()
        val freshRaw = lastRaw + 20 * tick
        feedFrame(fixer, buildPacket(videoPid, freshRaw))
        val first = videoOutPts(fixer)
        assertTrue("la nouvelle lecture sort sans être ignorée", first >= 0L)
        var prev = first
        var r = freshRaw + frame
        repeat(10) {
            feedFrame(fixer, buildPacket(videoPid, r))
            val out = videoOutPts(fixer)
            assertTrue("PTS strictement croissant", out > prev)
            assertEquals("grille régulière", frame, out - prev)
            prev = out
            r += frame
        }
        assertEquals(0L, fixer.droppedCount)
    }

    /** Tampon DVR bas : le contenu rejoué n'est plus jeté, la lecture continue
     *  au-dessus du maximum déjà sorti sans gel. */
    @Test
    fun replaySkipStopsWhenBufferIsLow() {
        var bufferOk = true
        val fixer = TsStampFixer("test") { bufferOk }
        var raw = 10_000L
        repeat(220) {
            feedFrame(fixer, buildPacket(videoPid, raw))
            raw += frame
        }
        val maxBefore = outPts(fixer)
        val lastRaw = raw - frame
        // Rejeu de 10 s alors que le tampon est encore suffisant : ignoré.
        var replayRaw = lastRaw - 10 * tick
        repeat(10) {
            feedFrame(fixer, buildPacket(videoPid, replayRaw))
            assertEquals("contenu rejoué ignoré", -1L, videoOutPts(fixer))
            replayRaw += frame
        }
        // Le tampon devient bas : on arrête de jeter, la sortie reprend.
        bufferOk = false
        feedFrame(fixer, buildPacket(videoPid, replayRaw))
        val first = videoOutPts(fixer)
        assertTrue("reprise immédiate au-dessus de la position affichée", first > maxBefore)
        var prev = first
        replayRaw += frame
        repeat(10) {
            feedFrame(fixer, buildPacket(videoPid, replayRaw))
            val out = videoOutPts(fixer)
            assertTrue("PTS strictement croissant", out > prev)
            assertEquals("grille régulière", frame, out - prev)
            prev = out
            replayRaw += frame
        }
        assertEquals(0L, fixer.droppedCount)
    }

    /** Générateur de flux MPEG-TS à PES multi-paquets, comme le direct FHD :
     *  une image vidéo = 1 paquet d'en-tête PES + 9 paquets de suite, une trame
     *  audio = 1 paquet d'en-tête PES + 1 paquet de suite. */
    private inner class PesFlux {
        private val out = java.io.ByteArrayOutputStream()
        private val cc = IntArray(4)
        val videoPid = 0x100
        val audioPid = 0x101
        val videoPackets = 10
        val audioPackets = 2

        private fun writePid(pid: Int, pusi: Boolean, payload: ByteArray) {
            val slot = if (pid == videoPid) 0 else 1
            val b = ByteArray(188)
            b[0] = 0x47
            b[1] = ((if (pusi) 0x40 else 0) or ((pid shr 8) and 0x1F)).toByte()
            b[2] = (pid and 0xFF).toByte()
            b[3] = ((cc[slot]++ and 0x0F) or 0x10).toByte()
            System.arraycopy(payload, 0, b, 4, minOf(payload.size, 184))
            out.write(b)
        }

        private fun pesHeader(streamId: Int, pts: Long): ByteArray {
            val h = ByteArray(184)
            h[0] = 0
            h[1] = 0
            h[2] = 1
            h[3] = streamId.toByte()
            h[6] = 0x80.toByte()
            h[7] = 0x80.toByte() // PTS seul
            h[8] = 5
            writePts(h, 9, pts)
            return h
        }

        fun video(raw: Long) {
            writePid(videoPid, true, pesHeader(0xE0, raw))
            val cont = ByteArray(184) { 0x5A }
            repeat(videoPackets - 1) { writePid(videoPid, false, cont) }
        }

        fun audio(raw: Long) {
            writePid(audioPid, true, pesHeader(0xC0, raw))
            writePid(audioPid, false, ByteArray(184) { 0x5A })
        }

        /** Une image vidéo et sa trame audio (audio en avance d'une image). */
        fun frame(raw: Long) {
            video(raw)
            audio(raw + 1_800L)
        }

        fun bytes(): ByteArray = out.toByteArray()
    }

    private fun feedAll(fixer: TsStampFixer, data: ByteArray, ring: java.io.ByteArrayOutputStream) {
        var off = 0
        while (off < data.size) {
            val n = minOf(64 * 1024, data.size - off)
            fixer.feed(data, off, n)
            if (fixer.outLen > 0) ring.write(fixer.buffer, fixer.outStart, fixer.outLen)
            off += n
        }
    }

    /** Journal 2.13.383 (CANAL+ FOOT FHD) : silence amont au démarrage, puis
     *  reconnexion qui renvoie 19 s de contenu déjà vu, puis le direct (+10 s).
     *  Le rejeu ignoré ne doit laisser AUCUN paquet dans l'anneau (ni en-tête
     *  ni paquet de suite) : pas de PES géante, pas d'audio rejoué, PTS de
     *  sortie strictement croissants et espacés de part et d'autre. */
    @Test
    fun replayedMultiPacketPesIsCompletelyIgnored() {
        val fixer = TsStampFixer("test")
        val step = 1_800L
        val base = 10_000_000L
        val ring = java.io.ByteArrayOutputStream()
        val framesA = 375
        val a = PesFlux()
        for (i in 0 until framesA) a.frame(base + i * step)
        feedAll(fixer, a.bytes(), ring)
        val lenA = ring.size()
        assertEquals("toutes les images de A sortent", framesA * (10 + 2) * 188, lenA)
        val lastRawA = base + (framesA - 1) * step
        val lastOutA = fixer.lastOutputPts

        // Reconnexion après silence : la source rejoue 19 s puis revient au direct.
        fixer.reset()
        val replay = PesFlux()
        val replayStart = lastRawA - 19 * tick
        repeat(170) { replay.frame(replayStart + it * step) }
        val rb = replay.bytes()
        var roff = 0
        while (roff < rb.size) {
            val n = minOf(4_096, rb.size - roff)
            fixer.feed(rb, roff, n)
            assertEquals("rejeu ignoré : aucun paquet écrit", 0, fixer.outLen)
            roff += n
        }
        assertEquals("anneau inchangé après le rejeu", lenA, ring.size())

        val live = PesFlux()
        val liveFrames = 200
        val liveStart = lastRawA + 10 * tick
        for (i in 0 until liveFrames) live.frame(liveStart + i * step)
        feedAll(fixer, live.bytes(), ring)

        // Analyse du flux livré au lecteur : chaque PES garde sa taille normale.
        val bytes = ring.toByteArray()
        val videoPts = ArrayList<Long>()
        val audioPts = ArrayList<Long>()
        var curPid = -1
        var curPackets = 0
        var videoFrames = 0
        var audioFrames = 0
        fun closePes() {
            if (curPid == 0x100) {
                assertEquals("une image vidéo = 10 paquets", 10, curPackets)
                videoFrames++
            } else if (curPid == 0x101) {
                assertEquals("une trame audio = 2 paquets", 2, curPackets)
                audioFrames++
            }
            curPid = -1
            curPackets = 0
        }
        var p = 0
        while (p + 188 <= bytes.size) {
            val pid = ((bytes[p + 1].toInt() and 0x1F) shl 8) or (bytes[p + 2].toInt() and 0xFF)
            val pusi = (bytes[p + 1].toInt() and 0x40) != 0
            if (pusi) {
                closePes()
                curPid = pid
                if (pid == 0x100) videoPts.add(readPtsAt(bytes, p + 4 + 9))
                else if (pid == 0x101) audioPts.add(readPtsAt(bytes, p + 4 + 9))
            }
            if (pid == curPid) curPackets++
            p += 188
        }
        closePes()
        assertEquals("images vidéo attendues", framesA + liveFrames, videoFrames)
        assertEquals("trames audio attendues", framesA + liveFrames, audioFrames)
        for (i in 1 until videoPts.size) {
            assertEquals("PTS vidéo régulier", step, videoPts[i] - videoPts[i - 1])
        }
        for (i in 1 until audioPts.size) {
            assertEquals("PTS audio régulier", step, audioPts[i] - audioPts[i - 1])
        }
        assertEquals("direct juste après A, sans trou", lastOutA + step, videoPts[framesA])
        assertEquals(0L, fixer.droppedCount)
    }

    /** Tampon DVR bas pendant un rejeu : une trame audio ne doit ni sortir ni
     *  terminer le rejeu ; seul un en-tête PES vidéo y met fin, et les PTS de
     *  sortie reprennent au-dessus du maximum déjà sorti. */
    @Test
    fun replaySkipIsNotEndedByAudioPes() {
        var bufferOk = true
        val fixer = TsStampFixer("test") { bufferOk }
        val step = 1_800L
        val base = 10_000_000L
        val ring = java.io.ByteArrayOutputStream()
        val framesA = 220
        val a = PesFlux()
        for (i in 0 until framesA) a.frame(base + i * step)
        feedAll(fixer, a.bytes(), ring)
        val lastRawA = base + (framesA - 1) * step
        val lastOutA = fixer.lastOutputPts

        fixer.reset()
        val replay = PesFlux()
        val replayStart = lastRawA - 10 * tick
        for (i in 0 until 100) replay.frame(replayStart + i * step)
        val before = ring.size()
        feedAll(fixer, replay.bytes(), ring)
        assertEquals("rejeu ignoré", before, ring.size())

        // Tampon bas : une trame audio au-dessus de la cible arrive avant que
        // l'image vidéo n'ait rattrapé. Elle doit rester ignorée.
        bufferOk = false
        val early = PesFlux()
        early.audio(lastRawA + 5 * step)
        fixer.feed(early.bytes(), 0, early.bytes().size)
        assertEquals("audio du rejeu toujours ignoré", 0, fixer.outLen)

        // L'image vidéo, encore dans le rejeu, met fin au rejeu (reprise forcée).
        val v = PesFlux()
        v.video(lastRawA)
        fixer.feed(v.bytes(), 0, v.bytes().size)
        assertTrue("la vidéo reprend", fixer.outLen >= 188)
        var prev = fixer.lastOutputPts
        assertTrue("reprise au-dessus du maximum sorti", prev > lastOutA)
        val live = PesFlux()
        for (i in 1..20) live.frame(lastRawA + i * step)
        feedAll(fixer, live.bytes(), ring)
        // Contrôle des PTS vidéo de sortie de la reprise.
        val bytes = ring.toByteArray()
        val pts = ArrayList<Long>()
        var p = before
        while (p + 188 <= bytes.size) {
            val pid = ((bytes[p + 1].toInt() and 0x1F) shl 8) or (bytes[p + 2].toInt() and 0xFF)
            val pusi = (bytes[p + 1].toInt() and 0x40) != 0
            if (pusi && pid == 0x100) pts.add(readPtsAt(bytes, p + 4 + 9))
            p += 188
        }
        assertTrue("images sorties après reprise", pts.size >= 20)
        for (i in 1 until pts.size) {
            assertEquals("PTS vidéo régulier après reprise", step, pts[i] - pts[i - 1])
        }
        assertEquals(0L, fixer.droppedCount)
    }

    /** Trous PTS périodiques (paquets manquants) : ils sont ignorés pour
     *  l'apprentissage et l'espacement garde la durée réelle (pas de trou
     *  dans le temps). */
    @Test
    fun periodicGapsDoNotChangeCadence() {
        val fixer = TsStampFixer("test")
        val step50 = 1_800L
        var raw = 10_000L
        val outs = ArrayList<Long>()
        repeat(240) { i ->
            feedFrame(fixer, buildPacket(videoPid, raw))
            val out = outPts(fixer)
            assertTrue("aucun paquet nul attendu", out >= 0L)
            outs.add(out)
            raw += step50
            if (i % 40 == 39) raw += 30_000L
        }
        // Après apprentissage (96 images) : 1800 sans trou, 18 pas avec le trou.
        var normal = 0L
        for (i in 1 until outs.size) {
            val delta = outs[i] - outs[i - 1]
            assertTrue("PTS strictement croissant", delta > 0L)
            if (i >= 100) {
                assertTrue("multiple du pas appris", delta % step50 == 0L)
                if (i % 40 != 0) {
                    assertEquals(step50, delta)
                    normal = delta
                } else {
                    assertTrue("trou conservé (≈ 18 pas)", delta >= 17L * step50)
                }
            }
        }
        assertEquals(step50, normal)
        assertEquals(0L, fixer.droppedCount)
    }
}
