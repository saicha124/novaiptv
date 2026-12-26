package com.novatv.player.util

/**
 * Répare les sauts et la dérive d'horodatage (PTS/DTS) d'un flux MPEG-TS live.
 *
 * Le fournisseur livre un flux dont l'horloge PTS avance plus vite que le temps
 * réel (environ 1,7×) et saute de 6 s toutes les quelques secondes. ExoPlayer
 * suit ces sauts : l'image se fige ~1 s, saute de quelques secondes, et
 * l'avance du tampon devient fausse. Ce filtre reconstruit une horloge
 * continue : les images normales gardent leur espacement naturel, les sauts
 * sont absorbés, et si l'horloge source dérive (cadence moyenne hors de la
 * plage 25 i/s), la sortie est cadencée sur le temps réel pour ne plus
 * vider le tampon.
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
    /** Nombre d'images abandonnées pour respecter le budget de dérive. */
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
    private var dropLogAt = 0L
    private var droppedFrames = 0L
    private var dropCurrent = false
    private var nullCc = 0
    private var dupCount = 0
    private var dupLogAt = 0L
    private var shift = 0L
    private var packets = 0L
    private var lastLogAt = 0L

    // Cadence cible (temps réel) apprise sur la durée de la session.
    private var streamStartMs = 0L
    private var totalFrames = 0L
    private var nominalStep = STEP
    private var lastWallMs = 0L
    private var drifty = true
    private var normalDeltaSum = 0L
    private var normalDeltaCount = 0
    // Budget cumulé en mode dérive : la sortie ne peut pas avancer plus
    // vite que le temps réel écoulé depuis l'ancre, même si une rafale
    // d'images arrive dans la même milliseconde.
    private var anchorWallMs = 0L
    private var anchorOutPts = 0L
    private var hasAnchor = false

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
        const val TARGET_FRAME_TICKS = 3_600L
        const val LEARN_AFTER = 30
    }

    fun reset() {
        // On garde l'horloge de sortie (outPts/shift) et l'état de dérive
        // pour que le flux reste continu à travers une reconnexion amont.
        carryLen = 0
        aligned = false
        outStart = 0
        outLen = 0
        packets = 0L
        lastLogAt = 0L
        lastWallMs = 0L
        anchorWallMs = 0L
        dupCount = 0
        dupLogAt = 0L
        anchorOutPts = 0L
        hasAnchor = false
        nearDupLogAt = 0L
        dropLogAt = 0L
        droppedFrames = 0L
        dropCurrent = false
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
        val pidEarly = ((b[p + 1].toInt() and 0x1F) shl 8) or (b[p + 2].toInt() and 0xFF)
        if (!pusi && pidEarly == refPid && dropCurrent) {
            nullPacket(b, p)
            return
        }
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
            dropCurrent = false
            val now = System.currentTimeMillis()
            if (streamStartMs == 0L) streamStartMs = now
            totalFrames++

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
                    normalDeltaSum += rawDelta.coerceIn(MIN_FRAME_TICKS, MAX_FRAME_TICKS)
                    normalDeltaCount++
                    if (normalDeltaCount >= LEARN_AFTER) {
                        val avgDelta = normalDeltaSum / normalDeltaCount
                        if (avgDelta in 3_000L..5_000L) {
                            nominalStep = avgDelta.coerceIn(MIN_FRAME_TICKS, MAX_FRAME_TICKS)
                            drifty = false
                            hasAnchor = false
                        } else {
                            drifty = true
                            hasAnchor = false
                        }
                        normalDeltaSum = 0
                        normalDeltaCount = 0
                    }
                }
            }

            val minSpacing = nominalStep.coerceIn(MIN_FRAME_TICKS, MAX_FRAME_TICKS)

            if (outPts < 0L) outPts = pts

            var budgetTicks = 0L
            var usedTicks = 0L
            var anchoredThisFrame = false
            val step = if (drifty) {
                if (!hasAnchor) {
                    anchorWallMs = now
                    anchorOutPts = outPts
                    hasAnchor = true
                    anchoredThisFrame = true
                    0L
                } else {
                    val elapsedMs = (now - anchorWallMs).coerceAtLeast(0L)
                    budgetTicks = elapsedMs * TICK / 1000L
                    usedTicks = norm(outPts - anchorOutPts)
                    val remaining = budgetTicks - usedTicks + 2 * TICK
                    if (remaining >= minSpacing) minSpacing else 0L
                }
            } else {
                hasAnchor = false
                minSpacing
            }
            lastWallMs = now

            // Pas d'avance possible sans dépasser le budget de dérive : on
            // abandonne l'image (paquets nuls) plutôt que de créer un doublon
            // ou de forcer un pas qui passerait outre le budget.
            if (step <= 0L && drifty && hasAnchor && !anchoredThisFrame) {
                dropCurrent = true
                droppedFrames++
                val t = now
                if (dropLogAt == 0L || t - dropLogAt >= 2_000L) {
                    TimingLog.log(
                        "ts: image abandonnée (budget dérive) · count=$droppedFrames" +
                            " · pid=$pid · session=$sessionId"
                    )
                    dropLogAt = t
                }
                nullPacket(b, p)
                lastRefRaw = pts
                return
            }

            var newOutPts = if (step > 0L) norm(outPts + step) else outPts
            if (lastOutPtsEmitted >= 0L) {
                val delta = wrapDelta(newOutPts, lastOutPtsEmitted)
                if (delta < minSpacing) {
                    val t = now
                    if (delta <= 0L) {
                        dupCount++
                        if (dupLogAt == 0L || t - dupLogAt >= 2_000L) {
                            TimingLog.log(
                                "ts: PTS de sortie dupliqué · count=$dupCount" +
                                    " · pid=$pid · session=$sessionId"
                            )
                            dupLogAt = t
                            dupCount = 0
                        }
                    } else {
                        if (nearDupLogAt == 0L || t - nearDupLogAt >= 2_000L) {
                            TimingLog.log(
                                "ts: quasi-doublon PTS · delta=${delta}ticks" +
                                    " · pid=$pid · session=$sessionId"
                            )
                            nearDupLogAt = t
                        }
                    }
                    val candidate = norm(lastOutPtsEmitted + minSpacing)
                                            val candidateLead = if (drifty && hasAnchor && !anchoredThisFrame) wrapDelta(candidate, anchorOutPts) else 0L
                    val budgetOk = !drifty || !hasAnchor || anchoredThisFrame || candidateLead <= budgetTicks + 2 * TICK
                    if (budgetOk) {
                        newOutPts = candidate
                    } else {
                        dropCurrent = true
                        droppedFrames++
                        val t2 = now
                        if (dropLogAt == 0L || t2 - dropLogAt >= 2_000L) {
                            TimingLog.log(
                                "ts: image abandonnée (budget dérive) · count=$droppedFrames" +
                                    " · pid=$pid · session=$sessionId"
                            )
                            dropLogAt = t2
                        }
                        nullPacket(b, p)
                        lastRefRaw = pts
                        return
                    }
                }
            }
            outPts = newOutPts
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

    /** Remplace un paquet par un paquet nul (PID 0x1FFF) pour abandonner une image. */
    private fun nullPacket(b: ByteArray, p: Int) {
        b[p] = 0x47.toByte()
        b[p + 1] = 0x1F.toByte()
        b[p + 2] = 0xFF.toByte()
        b[p + 3] = (0x10 or (nullCc and 0x0F)).toByte()
        nullCc = (nullCc + 1) and 0x0F
        for (i in p + 4 until p + 188) b[i] = 0xFF.toByte()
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