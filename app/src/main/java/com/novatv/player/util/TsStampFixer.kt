package com.novatv.player.util

/**
 * Répare les sauts et la dérive d'horodatage (PTS/DTS) d'un flux MPEG-TS live.
 *
 * Le fournisseur livre un flux dont l'horloge PTS saute (souvent +6 s) et,
 * sur certains flux, avance plus vite que le temps réel. ExoPlayer suit ces
 * sauts : l'image se fige, saute, et l'avance du tampon devient fausse.
 *
 * Ce filtre reconstruit une horloge de sortie continue : chaque image vidéo
 * avance d'un pas plein (la durée d'image apprise), les sauts sont absorbés
 * et aucune image n'est abandonnée. Le pas vient de la cadence PTS réelle
 * (25 i/s = 3600 ticks, 50 i/s = 1800 ticks...) ; si l'horloge source est
 * décalée par rapport au temps réel, le pas est calé sur la durée réelle
 * mesurée sur une fenêtre assez longue pour ignorer les rafales réseau.
 */
class TsStampFixer(private val sessionId: String) {

    private val carry = ByteArray(188)
    private var carryLen = 0
    private var work = ByteArray(64 * 1024 + 188)

    var outStart = 0
        private set
    var outLen = 0
        private set

    /** Dernier PTS de sortie émis (pour tests et diagnostics). */
    val lastOutputPts: Long get() = lastOutPtsEmitted
    /** Nombre d'images abandonnées (toujours 0 : aucune image n'est perdue). */
    val droppedCount: Long get() = droppedFrames

    val buffer: ByteArray
        get() = work

    private var aligned = false
    private var refPid = -1
    private var fallbackPid = -1
    private var lastRefRaw = -1L
    private var outPts = -1L
    private var lastOutPtsEmitted = -1L
    private var nearDupLogAt = 0L
    private var droppedFrames = 0L
    private var nullCc = 0
    private var shift = 0L
    private var packets = 0L
    private var lastLogAt = 0L

    // Cadence cible (durée d'image en ticks de 90 kHz) apprise sur la session.
    private var nominalStep = STEP
    private var normalDeltaSum = 0L
    private var normalDeltaCount = 0
    private var normalDeltaMin = Long.MAX_VALUE
    private var normalDeltaMax = 0L
    private var windowStartWallMs = 0L
    private var lastRefWallMs = 0L

    private companion object {
        const val MOD = 1L shl 33
        const val HALF = 1L shl 32
        const val MASK = MOD - 1
        const val TICK = 90_000L
        const val FWD_LIMIT = 2 * TICK
        const val BACK_LIMIT = -(TICK / 2)
        const val STEP = 3_600L
        const val MIN_FRAME_TICKS = 1_000L
        const val MAX_FRAME_TICKS = 200_000L
        /** Durée d'image maximale acceptée comme cadence (10 i/s). */
        const val MAX_LEARNED_STEP = 9_000L
        /** Cadences usuelles : 60, 50, 30, 25 et 24 i/s (±10 %). */
        val STANDARD_STEPS = longArrayOf(1_500L, 1_800L, 3_000L, 3_600L, 3_750L)
        /** Apprentissage immédiat d'une cadence usuelle (≈ 0,2 s à 50 i/s). */
        const val FAST_LEARN_AFTER = 10
        /** Fenêtre longue pour comparer l'horloge PTS au temps réel. */
        const val LEARN_AFTER = 60
    }

    fun reset() {
        // On garde l'horloge de sortie (outPts/shift) pour que le flux reste
        // continu à travers une reconnexion amont.
        carryLen = 0
        aligned = false
        outStart = 0
        outLen = 0
        packets = 0L
        lastLogAt = 0L
        normalDeltaSum = 0
        normalDeltaCount = 0
        normalDeltaMin = Long.MAX_VALUE
        normalDeltaMax = 0L
        windowStartWallMs = 0L
        lastRefWallMs = 0L
        nearDupLogAt = 0L
        droppedFrames = 0L
        nullCc = 0
    }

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
            val now = System.currentTimeMillis()

            if (lastRefRaw >= 0L) {
                val rawDelta = wrapDelta(pts, lastRefRaw)
                val isJump = rawDelta > FWD_LIMIT || rawDelta < BACK_LIMIT
                if (isJump) {
                    val sec = rawDelta / TICK
                    val sign = if (sec >= 0) "+" else ""
                    val t = now
                    if (t - lastLogAt >= 2_000L) {
                        lastLogAt = t
                        TimingLog.log(
                            "dvr: horodatage TS corrigé · saut ${sign}${sec}s" +
                                " · pid=$pid · session=$sessionId"
                        )
                    }
                } else {
                    val wallDelta =
                        if (lastRefWallMs > 0L) (now - lastRefWallMs).coerceIn(1L, 2_000L) else 0L
                    if (rawDelta >= MIN_FRAME_TICKS && rawDelta <= MAX_FRAME_TICKS && wallDelta > 0L) {
                        if (normalDeltaCount == 0) windowStartWallMs = now - wallDelta
                        normalDeltaSum += rawDelta
                        normalDeltaCount++
                        if (rawDelta < normalDeltaMin) normalDeltaMin = rawDelta
                        if (rawDelta > normalDeltaMax) normalDeltaMax = rawDelta
                    }
                    if (normalDeltaCount >= FAST_LEARN_AFTER) {
                        val avgDelta = normalDeltaSum / normalDeltaCount
                        val steady = normalDeltaMax - normalDeltaMin <=
                            maxOf(200L, avgDelta / 8)
                        if (steady && isStandardStep(avgDelta)) {
                            applyStep(avgDelta, "cadence PTS", pid, now)
                            resetLearning()
                        } else if (normalDeltaCount >= LEARN_AFTER) {
                            val spanMs = (now - windowStartWallMs).coerceAtLeast(1L)
                            val avgWallTicks = spanMs * TICK / (1000L * normalDeltaCount)
                            val ratio = avgDelta.toDouble() / avgWallTicks.toDouble()
                            val newStep = when {
                                // Cadence usuelle : le PTS donne directement la durée d'image.
                                avgDelta in MIN_FRAME_TICKS..MAX_LEARNED_STEP &&
                                    isStandardStep(avgDelta) -> avgDelta
                                // Horloge PTS décalée par rapport au temps réel :
                                // on cale l'image sur la durée réelle mesurée.
                                avgDelta in MIN_FRAME_TICKS..MAX_LEARNED_STEP &&
                                    avgWallTicks in MIN_FRAME_TICKS..MAX_LEARNED_STEP &&
                                    ratio !in 0.80..1.25 -> avgWallTicks
                                avgDelta in MIN_FRAME_TICKS..MAX_LEARNED_STEP -> avgDelta
                                else -> nominalStep
                            }
                            applyStep(newStep, if (newStep == avgWallTicks) "horloge réelle" else "cadence PTS", pid, now)
                            resetLearning()
                        }
                    }
                }
            }
            lastRefWallMs = now

            val minSpacing = nominalStep.coerceIn(MIN_FRAME_TICKS, MAX_FRAME_TICKS)

            if (outPts < 0L) outPts = pts

            // Chaque image avance d'un pas plein : aucun pas nul, aucun PTS
            // dupliqué et aucune image abandonnée.
            val candidate = norm(outPts + minSpacing)
            if (lastOutPtsEmitted >= 0L && wrapDelta(candidate, lastOutPtsEmitted) < minSpacing) {
                if (nearDupLogAt == 0L || now - nearDupLogAt >= 2_000L) {
                    TimingLog.log(
                        "ts: quasi-doublon PTS · delta=${wrapDelta(candidate, lastOutPtsEmitted)}ticks" +
                            " · pid=$pid · session=$sessionId"
                    )
                    nearDupLogAt = now
                }
                outPts = norm(lastOutPtsEmitted + minSpacing)
            } else {
                outPts = candidate
            }
            lastOutPtsEmitted = outPts
            shift = norm(outPts - pts)
            lastRefRaw = pts
        }

        writeStamp(b, pay + 9, norm(pts + shift))
        if (stampFlags == 0xC0 && hdrLen >= 10) {
            val dts = readStamp(b, pay + 14)
            writeStamp(b, pay + 14, norm(dts + shift))
        }
    }

    private fun applyStep(step: Long, source: String, pid: Int, now: Long) {
        val v = step.coerceIn(MIN_FRAME_TICKS, MAX_FRAME_TICKS)
        if (v == nominalStep) return
        nominalStep = v
        if (now - lastLogAt >= 2_000L) {
            lastLogAt = now
            TimingLog.log(
                "ts: cadence apprise · pas=${v}ticks · source=$source" +
                    " · pid=$pid · session=$sessionId"
            )
        }
    }

    private fun resetLearning() {
        normalDeltaSum = 0
        normalDeltaCount = 0
        normalDeltaMin = Long.MAX_VALUE
        normalDeltaMax = 0L
        windowStartWallMs = 0L
    }

    private fun isStandardStep(v: Long): Boolean {
        for (s in STANDARD_STEPS) {
            if (v >= s * 9 / 10 && v <= s * 11 / 10) return true
        }
        return false
    }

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

    private fun wrapDelta(a: Long, prev: Long): Long {
        val d = norm(a - prev)
        return if (d >= HALF) d - MOD else d
    }

    private fun norm(v: Long): Long {
        val r = v % MOD
        return if (r < 0) r + MOD else r
    }

}
