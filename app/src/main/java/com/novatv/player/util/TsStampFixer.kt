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
 * (25 i/s = 3600 ticks, 50 i/s = 1800 ticks...). L'apprentissage n'accepte
 * qu'une cadence usuelle, estimée sur la plage des PTS d'une fenêtre : les
 * images B réordonnent les PTS et les rafales réseau faussent le temps réel,
 * donc ni le delta image par image ni l'horloge murale ne sont utilisés.
 */
class TsStampFixer(
    private val sessionId: String,
    /** Vrai tant que le tampon DVR peut encore supporter de jeter le contenu rejoué. */
    private val canSkipReplay: () -> Boolean = { true }
) {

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
    private var baseShift = 0L
    // Grille de sortie : PTS corrigé = anchorOut + k * pas, où k est la
    // position de l'image dans l'ordre d'affichage (PTS source relatif à
    // anchorRaw). L'ordre de décodage (images B) est ainsi respecté.
    private var anchorRaw = -1L
    private var anchorOut = -1L
    private var lastCorrected = -1L
    private var maxOutPts = -1L
    private var packets = 0L
    private var lastLogAt = 0L
    // Après un saut, la première image reçue n'est pas toujours la première
    // dans l'ordre d'affichage : des images B qui la précèdent arrivent
    // ensuite, avec un PTS source plus petit. La nouvelle grille réserve donc
    // quelques créneaux sous l'ancre (profondeur de réordonnancement apprise)
    // pour que ces images restent au-dessus de maxOutPts, sans doublon.
    private var reorderDepth = DEFAULT_REORDER
    private var maxCellSeen = 0L
    private var maxRawSeen = -1L
    /** Dernier PTS sorti avant la nouvelle ancre (-1 si aucun plancher). */
    private var jumpFloor = -1L
    private val anchorCells = LongArray(MAX_ANCHOR_CELLS)
    private var anchorCellCount = 0
    // Saut négatif (reconnexion qui renvoie du contenu déjà vu) : on ignore
    // les paquets jusqu'à ce que le PTS source rattrape la position déjà
    // affichée (maxRawSeen).
    private var skipReplay = false
    private var replayTargetRaw = -1L
    // PIDs qui portent des PES (vidéo, audio, sous-titres...). Pendant un
    // rejeu ignoré, tous leurs paquets sont jetés : en-têtes ET paquets de
    // suite, pour ne pas laisser de morceaux orphelins collés à la dernière
    // PES conservée (qui formerait une PES géante corrompue).
    private val pesPids = IntArray(MAX_PES_PIDS)
    private var pesPidCount = 0

    // Cadence cible (durée d'image en ticks de 90 kHz) apprise sur la session.
    private var nominalStep = STEP
    private var window = LongArray(LEARN_WINDOW)
    private var windowCount = 0
    private var pendingStep = 0L
    private var hasLearned = false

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
        /** Cadences usuelles : 60, 50, 30, 25 et 24 i/s (±10 %). */
        val STANDARD_STEPS = longArrayOf(1_500L, 1_800L, 3_000L, 3_600L, 3_750L)
        /** Nombre d'images d'une fenêtre d'apprentissage (≈ 2 à 4 s). */
        const val LEARN_WINDOW = 96
        /** Écart maximal retenu comme durée d'image (les sauts plus grands sont ignorés). */
        const val MAX_LEARN_DIFF = 6_000L
        /** Profondeur de réordonnancement (images B) réservée par défaut après un saut. */
        const val DEFAULT_REORDER = 0
        const val MAX_REORDER = 16
        /** Cellules mémorisées sous une ancre (le réordonnancement n'arrive qu'au début). */
        const val MAX_ANCHOR_CELLS = 128
        /** Nombre de flux PES mémorisés (vidéo, audio, sous-titres...). */
        const val MAX_PES_PIDS = 16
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
        windowCount = 0
        pendingStep = 0L
        nearDupLogAt = 0L
        droppedFrames = 0L
        nullCc = 0
        baseShift = if (anchorRaw >= 0L) norm(anchorOut - anchorRaw) else 0L
    }

    /**
     * Relance l'amont sur un film ou un seek : l'état d'ignorance du contenu
     * rejoué est remis à zéro pour qu'un ancien saut ne reste pas actif sur
     * la nouvelle lecture.
     */
    fun resetReplayGuard() {
        skipReplay = false
        replayTargetRaw = -1L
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
        var q = start
        while (p + 188 <= total) {
            if (processPacket(work, p)) {
                if (q != p) System.arraycopy(work, p, work, q, 188)
                q += 188
            }
            p += 188
            packets++
        }
        outStart = start
        outLen = q - start
        val rem = total - p
        if (rem > 0) {
            System.arraycopy(work, p, carry, 0, rem)
            carryLen = rem
        }
    }

    private fun isPesPid(pid: Int): Boolean {
        for (i in 0 until pesPidCount) {
            if (pesPids[i] == pid) return true
        }
        return false
    }

    private fun recordPesPid(pid: Int) {
        if (isPesPid(pid) || pesPidCount >= MAX_PES_PIDS) return
        pesPids[pesPidCount++] = pid
    }

    private fun processPacket(b: ByteArray, p: Int): Boolean {
        val pusi = (b[p + 1].toInt() and 0x40) != 0
        val afc = (b[p + 3].toInt() shr 4) and 0x03
        val pid = ((b[p + 1].toInt() and 0x1F) shl 8) or (b[p + 2].toInt() and 0xFF)
        if (skipReplay) {
            // Contenu rejoué : on jette tous les paquets des flux PES, en-tête
            // comme paquets de suite. Seul un en-tête PES vidéo peut mettre fin
            // au rejeu. Les paquets PSI (PAT/PMT) restent, ils sont utiles.
            if (isPesPid(pid) && !(pid == refPid && pusi)) return false
        }
        if (!pusi || (afc and 1) == 0) return !skipReplay || !isPesPid(pid)
        var pay = p + 4
        if ((afc and 2) != 0) {
            val afl = b[p + 4].toInt() and 0xFF
            pay = p + 5 + afl
        }
        if (pay + 19 > p + 188) return !skipReplay
        if (b[pay].toInt() != 0 || b[pay + 1].toInt() != 0 || b[pay + 2].toInt() != 1) return !skipReplay
        val streamId = b[pay + 3].toInt() and 0xFF
        if (streamId == 0xBC || streamId == 0xBE || streamId == 0xBF ||
            streamId == 0xF0 || streamId == 0xF1 || streamId == 0xFF ||
            streamId == 0xF2 || streamId == 0xF8
        ) return !skipReplay
        val stampFlags = b[pay + 7].toInt() and 0xC0
        if (stampFlags != 0x80 && stampFlags != 0xC0) return !skipReplay
        val hdrLen = b[pay + 8].toInt() and 0xFF
        if (hdrLen < 5) return !skipReplay
        val pts = readStamp(b, pay + 9)
        recordPesPid(pid)
        if (fallbackPid < 0) fallbackPid = pid
        if (refPid < 0 && streamId in 0xE0..0xEF) refPid = pid
        if (refPid < 0 && packets > 4_000L && fallbackPid >= 0) refPid = fallbackPid

        if (skipReplay) {
            // Ici, en-tête PES vidéo (les autres flux PES sont déjà jetés) :
            // on jette jusqu'à rattraper la position déjà affichée (PTS source
            // strictement au-dessus de la cible). Si le tampon DVR devient
            // trop bas, on arrête de jeter pour ne pas affamer la lecture.
            if (wrapDelta(pts, replayTargetRaw) > 0L) {
                skipReplay = false
            } else if (canSkipReplay()) {
                return false
            } else {
                skipReplay = false
                val now = System.currentTimeMillis()
                if (now - lastLogAt >= 2_000L) {
                    lastLogAt = now
                    TimingLog.log(
                        "dvr: contenu rejoué · reprise forcée (tampon bas)" +
                            " · pid=$pid · session=$sessionId"
                    )
                }
                // On continue : le saut négatif est traité plus bas comme
                // un saut normal (nouvelle ancre au-dessus du maximum sorti).
            }
        }

        if (pid == refPid) {
            val now = System.currentTimeMillis()

            if (lastRefRaw < 0L) {
                anchorRaw = pts
                anchorOut = pts
                maxOutPts = pts
                lastCorrected = pts
                outPts = pts
                startAnchorCells(-1L, 0L)
            } else {
                val rawDelta = wrapDelta(pts, lastRefRaw)
                val isJump = rawDelta > FWD_LIMIT || rawDelta < BACK_LIMIT
                if (isJump && rawDelta < 0L && maxRawSeen >= 0L && canSkipReplay()) {
                    // Saut négatif : la source renvoie du contenu déjà vu.
                    // On l'ignore jusqu'à rattraper la position affichée.
                    resetLearning()
                    skipReplay = true
                    replayTargetRaw = maxRawSeen
                    val sec = rawDelta / TICK
                    val t = now
                    if (t - lastLogAt >= 2_000L) {
                        lastLogAt = t
                        TimingLog.log(
                            "dvr: contenu rejoué ignoré · saut ${sec}s" +
                                " · pid=$pid · session=$sessionId"
                        )
                    }
                    return false
                }
                if (isJump) {
                    resetLearning()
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
                    // Nouvelle ancre : la grille réserve la profondeur de
                    // réordonnancement apprise sous l'ancre. Ainsi les
                    // images B reçues après cette première image, plus
                    // petites en PTS source, restent au-dessus de maxOutPts.
                    anchorRaw = pts
                    anchorOut = norm(maxOutPts + (reorderDepth + 1) * nominalStep)
                    outPts = anchorOut
                    startAnchorCells(maxOutPts, 0L)
                } else {
                    // Fenêtre de PTS : on trie les valeurs, on ignore les
                    // doublons (même PTS répété dans plusieurs paquets PES) et
                    // les grands trous, puis on prend l'écart médian. Les
                    // images B, les doublons et les sauts ne faussent plus la
                    // cadence.
                    window[windowCount++] = pts
                    if (windowCount >= LEARN_WINDOW) {
                        val standard = standardFromWindow()
                        if (standard > 0L) {
                            if (!hasLearned) {
                                hasLearned = true
                                pendingStep = 0L
                                if (standard != nominalStep) {
                                    applyStep(standard, pts, "cadence PTS", pid, now)
                                }
                            } else if (standard == nominalStep) {
                                pendingStep = 0L
                            } else if (standard == pendingStep) {
                                // Deux fenêtres de suite donnent la même
                                // valeur : on change de pas.
                                pendingStep = 0L
                                applyStep(standard, pts, "cadence PTS", pid, now)
                            } else {
                                pendingStep = standard
                            }
                        } else {
                            pendingStep = 0L
                        }
                        windowCount = 0
                    }
                    if (rawDelta == 0L) {
                        // Même PTS que le paquet précédent (PES répété) : il
                        // occupe quand même un créneau distinct. La grille
                        // monte d'un pas, donc les cases déjà prises
                        // descendent d'une case.
                        anchorOut = norm(anchorOut + nominalStep)
                        for (i in 0 until anchorCellCount) anchorCells[i] = anchorCells[i] - 1L
                        if (maxCellSeen > 0L) maxCellSeen--
                    }
                    if (!hasLearned) {
                        // Avant l'apprentissage, on garde les PTS source en
                        // ordre d'affichage (décalés des seuls sauts).
                        baseShift = norm(anchorOut - anchorRaw)
                        outPts = norm(pts + baseShift)
                        if (maxRawSeen >= 0L && wrapDelta(pts, maxRawSeen) < 0L) {
                            // PTS plus petit que le précédent : images B.
                            reorderDepth = maxOf(reorderDepth, 2)
                        }
                    } else {
                        // Position dans l'ordre d'affichage (PTS source), pas
                        // dans l'ordre de décodage : les images B gardent leur
                        // place et le lecteur ne les jette plus.
                        val want = Math.round(wrapDelta(pts, anchorRaw).toDouble() / nominalStep)
                        val cells = placeCell(want)
                        outPts = norm(anchorOut + cells * nominalStep)
                        if (cells > maxCellSeen) {
                            maxCellSeen = cells
                        } else {
                            val depth = maxCellSeen - cells
                            if (depth > reorderDepth) {
                                reorderDepth = minOf(depth.toInt(), MAX_REORDER)
                            }
                        }
                    }
                }
            }
            if (maxRawSeen < 0L || wrapDelta(pts, maxRawSeen) > 0L) maxRawSeen = pts
            lastRefRaw = pts
            lastCorrected = outPts
            if (wrapDelta(outPts, maxOutPts) > 0) maxOutPts = outPts
            lastOutPtsEmitted = outPts
            baseShift = norm(anchorOut - anchorRaw)
        }

        if (pid == refPid) {
            writeStamp(b, pay + 9, outPts)
            if (stampFlags == 0xC0 && hdrLen >= 10) {
                val dts = readStamp(b, pay + 14)
                val dCells = Math.round(wrapDelta(dts, anchorRaw).toDouble() / nominalStep)
                writeStamp(b, pay + 14, norm(anchorOut + dCells * nominalStep))
            }
        } else {
            writeStamp(b, pay + 9, norm(pts + baseShift))
            if (stampFlags == 0xC0 && hdrLen >= 10) {
                val dts = readStamp(b, pay + 14)
                writeStamp(b, pay + 14, norm(dts + baseShift))
            }
        }
        return true
    }

    private fun applyStep(step: Long, pts: Long, source: String, pid: Int, now: Long) {
        val v = step.coerceIn(MIN_FRAME_TICKS, MAX_FRAME_TICKS)
        if (v == nominalStep) return
        nominalStep = v
        // Nouvelle grille à partir de l'image précédente : la cadre courant
        // avance d'un pas du nouveau pas, sans trou.
        if (lastRefRaw >= 0L) {
            val d = wrapDelta(pts, lastRefRaw)
            val cellsFromPrev = Math.round(d.toDouble() / v)
            anchorRaw = lastRefRaw
            anchorOut = norm(lastCorrected + v - cellsFromPrev * v)
            baseShift = norm(anchorOut - anchorRaw)
            resetAnchorCells()
        }
        if (now - lastLogAt >= 2_000L) {
            lastLogAt = now
            TimingLog.log(
                "ts: cadence apprise · pas=${v}ticks · source=$source" +
                    " · pid=$pid · session=$sessionId"
            )
        }
    }

    private fun resetLearning() {
        windowCount = 0
        pendingStep = 0L
    }

    /** Ouvre une nouvelle grille : mémorise les cases déjà prises sous l'ancre. */
    private fun startAnchorCells(floor: Long, anchorCell: Long) {
        jumpFloor = floor
        maxCellSeen = if (anchorCell > 0L) anchorCell else 0L
        maxRawSeen = -1L
        anchorCellCount = 0
        recordCell(0L)
    }

    /** Nouvelle grille sans plancher : aucune case n'est réservée d'avance. */
    private fun resetAnchorCells() {
        jumpFloor = -1L
        maxCellSeen = 0L
        maxRawSeen = -1L
        anchorCellCount = 0
    }

    private fun recordCell(c: Long) {
        if (anchorCellCount < anchorCells.size) {
            anchorCells[anchorCellCount++] = c
        }
    }

    private fun cellTaken(c: Long): Boolean {
        for (i in 0 until anchorCellCount) {
            if (anchorCells[i] == c) return true
        }
        return false
    }

    /**
     * Place une image sur la grille. La case demandée est gardée si elle est
     * libre et strictement au-dessus du plancher (dernier PTS avant un saut).
     * Sinon, elle est décalée vers le haut jusqu'à la première case libre :
     * les PTS sortis restent uniques et jamais sous le maximum déjà sorti.
     */
    private fun placeCell(want: Long): Long {
        var c = want
        var guard = 0
        while (guard <= MAX_ANCHOR_CELLS) {
            val out = norm(anchorOut + c * nominalStep)
            val belowFloor = jumpFloor >= 0L && wrapDelta(out, jumpFloor) <= 0L
            if (!belowFloor && !cellTaken(c)) break
            c++
            guard++
        }
        recordCell(c)
        return c
    }

    /** Cadence usuelle déduite de la fenêtre : écart médian des PTS triés. */
    private fun standardFromWindow(): Long {
        val n = windowCount
        if (n < 8) return 0L
        val base = window[0]
        val rel = LongArray(n) { wrapDelta(window[it], base) }
        rel.sort()
        val diffs = LongArray(n - 1)
        var dc = 0
        for (i in 1 until n) {
            val d = rel[i] - rel[i - 1]
            if (d >= MIN_FRAME_TICKS && d <= MAX_LEARN_DIFF) diffs[dc++] = d
        }
        if (dc < n / 2) return 0L
        val kept = diffs.copyOf(dc)
        kept.sort()
        val median = kept[dc / 2]
        return standardFor(median)
    }

    /** Valeur usuelle la plus proche (±10 %), sinon 0. */
    private fun standardFor(v: Long): Long {
        for (s in STANDARD_STEPS) {
            if (v >= s * 9 / 10 && v <= s * 11 / 10) return s
        }
        return 0L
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
