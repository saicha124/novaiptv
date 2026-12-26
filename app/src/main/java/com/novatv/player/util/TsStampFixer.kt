package com.novatv.player.util

/**
 * Répare les sauts d'horodatage (PTS/DTS) d'un flux MPEG-TS live.
 *
 * Le fournisseur recolle son direct sans fermer la socket : les PTS sautent
 * alors de plusieurs secondes, en avant ou en arrière. ExoPlayer suit ces
 * sauts : l'image saute de quelques secondes ou se fige ~1 s, et l'avance du
 * tampon devient fausse. Ce filtre décale tous les PTS/DTS du flux d'un même
 * décalage pour que la suite reste continue (le direct n'avance plus que de
 * 40 ms à chaque raccord).
 *
 * Seul le PID de la piste vidéo sert de référence pour détecter un saut. Le
 * même décalage est appliqué aux autres pistes (audio). Aucun octet n'est
 * ajouté ni retiré : les compteurs de continuité et la structure TS restent
 * valides.
 */
class TsStampFixer(private val sessionId: String) {

    private val carry = ByteArray(188)
    private var carryLen = 0
    private var work = ByteArray(64 * 1024 + 188)

    /** Zone valide produite par le dernier [feed] (dans [buffer]). */
    var outStart = 0
        private set
    var outLen = 0
        private set

    /** Tampon modifiable contenant les octets produits par le dernier [feed]. */
    val buffer: ByteArray
        get() = work

    private var aligned = false
    private var refPid = -1
    private var fallbackPid = -1
    private var lastRefRaw = -1L
    private var shift = 0L
    private var packets = 0L
    private var lastLogAt = 0L

    private companion object {
        const val MOD = 1L shl 33
        const val HALF = 1L shl 32
        const val MASK = MOD - 1
        const val TICK = 90_000L
        /** Saut considéré comme anormal : plus de 2 s en avant, plus de 0,5 s en arrière. */
        const val FWD_LIMIT = 2 * TICK
        const val BACK_LIMIT = -(TICK / 2)
        /** Avance gardée au raccord (40 ms, une image à 25 i/s). */
        const val STEP = 3_600L
    }

    /** Fin de connexion amont : jette le paquet incomplet, garde le décalage. */
    fun reset() {
        carryLen = 0
        aligned = false
        outStart = 0
        outLen = 0
    }

    /**
     * Traite [len] octets de [buf] à partir de [off]. Le résultat est dans
     * [buffer], de [outStart] à [outStart] + [outLen]. Les octets d'un paquet
     * TS incomplet sont gardés pour l'appel suivant.
     */
    fun feed(buf: ByteArray, off: Int, len: Int) {
        outStart = 0
        outLen = 0
        if (len <= 0) return
        val need = carryLen + len
        if (work.size < need) work = work.copyOf(maxOf(need, work.size * 2))
        if (carryLen > 0) System.arraycopy(carry, 0, work, 0, carryLen)
        System.arraycopy(buf, off, work, carryLen, len)
        val total = carryLen + len
        carryLen = 0
        var p = 0
        if (!aligned) {
            var found = -1
            var i = 0
            while (i + 188 < total) {
                if (work[i] == 0x47.toByte() && work[i + 188] == 0x47.toByte()) {
                    found = i
                    break
                }
                i++
            }
            if (found < 0) {
                // Pas encore de double synchro : on garde la fin du tampon.
                val keep = minOf(total, 188)
                System.arraycopy(work, total - keep, carry, 0, keep)
                carryLen = keep
                return
            }
            p = found
            aligned = true
        }
        val start = p
        while (p + 188 <= total) {
            processPacket(work, p)
            p += 188
            packets++
        }
        outStart = start
        outLen = p - start
        val rem = total - p
        if (rem > 0) {
            System.arraycopy(work, p, carry, 0, rem)
            carryLen = rem
        }
    }

    private fun processPacket(b: ByteArray, p: Int) {
        val pusi = (b[p + 1].toInt() and 0x40) != 0
        val afc = (b[p + 3].toInt() shr 4) and 0x03
        if (!pusi || (afc and 1) == 0) return
        val pid = ((b[p + 1].toInt() and 0x1F) shl 8) or (b[p + 2].toInt() and 0xFF)
        var pay = p + 4
        if ((afc and 2) != 0) {
            val afl = b[p + 4].toInt() and 0xFF
            pay = p + 5 + afl
        }
        if (pay + 19 > p + 188) return
        if (b[pay].toInt() != 0 || b[pay + 1].toInt() != 0 || b[pay + 2].toInt() != 1) return
        val streamId = b[pay + 3].toInt() and 0xFF
        // Flux sans horodatage (padding, remplissage, tables).
        if (streamId == 0xBC || streamId == 0xBE || streamId == 0xBF ||
            streamId == 0xF0 || streamId == 0xF1 || streamId == 0xFF ||
            streamId == 0xF2 || streamId == 0xF8
        ) return
        val stampFlags = b[pay + 7].toInt() and 0xC0
        if (stampFlags != 0x80 && stampFlags != 0xC0) return
        val hdrLen = b[pay + 8].toInt() and 0xFF
        if (hdrLen < 5) return
        val pts = readStamp(b, pay + 9)
        if (fallbackPid < 0) fallbackPid = pid
        if (refPid < 0 && streamId in 0xE0..0xEF) refPid = pid
        if (refPid < 0 && packets > 4_000L && fallbackPid >= 0) refPid = fallbackPid

        if (pid == refPid) {
            if (lastRefRaw >= 0L) {
                val rawDelta = wrapDelta(pts, lastRefRaw)
                if (rawDelta > FWD_LIMIT || rawDelta < BACK_LIMIT) {
                    shift = norm(shift + STEP - rawDelta)
                    val now = System.currentTimeMillis()
                    if (now - lastLogAt >= 2_000L) {
                        lastLogAt = now
                        val sec = rawDelta / TICK
                        val sign = if (sec >= 0) "+" else ""
                        TimingLog.log(
                            "dvr: horodatage TS corrigé · saut ${sign}${sec}s" +
                                " · pid=$pid · session=$sessionId"
                        )
                    }
                }
            }
            lastRefRaw = pts
        }
        writeStamp(b, pay + 9, norm(pts + shift))
        if (stampFlags == 0xC0 && hdrLen >= 10) {
            val dts = readStamp(b, pay + 14)
            writeStamp(b, pay + 14, norm(dts + shift))
        }
    }

    /** PTS/DTS 33 bits : 90 kHz, 5 octets avec bits marqueurs. */
    private fun readStamp(b: ByteArray, at: Int): Long {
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

    private fun writeStamp(b: ByteArray, at: Int, value: Long) {
        val v = value and MASK
        b[at] = ((b[at].toInt() and 0xF1) or (((v shr 30) and 0x07).toInt() shl 1)).toByte()
        b[at + 1] = ((v shr 22) and 0xFF).toByte()
        b[at + 2] = ((((v shr 15) and 0x7F).toInt() shl 1) or 0x01).toByte()
        b[at + 3] = ((v shr 7) and 0xFF).toByte()
        b[at + 4] = (((v and 0x7F).toInt() shl 1) or 0x01).toByte()
    }

    /** Écart entre deux horodatages 33 bits, dans [-2^32, 2^32[. */
    private fun wrapDelta(a: Long, prev: Long): Long {
        val d = norm(a - prev)
        return if (d >= HALF) d - MOD else d
    }

    private fun norm(v: Long): Long {
        val r = v % MOD
        return if (r < 0) r + MOD else r
    }
}
