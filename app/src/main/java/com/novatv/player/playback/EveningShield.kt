package com.novatv.player.playback

/**
 * Bouclier 18 h - 00 h (guide §6).
 *
 * Quand les serveurs et les fournisseurs d'accès brident les flux, le lecteur
 * ralentit très légèrement la vidéo pour laisser le tampon se remplir. Le son
 * reste normal : le processeur Sonic d'ExoPlayer garde la tonalité des voix.
 *
 * Le mode démarre à 0,94× (6 % de réseau en moins dès la première image), puis
 * descend par paliers 0,90 → 0,80 → 0,70 → 0,60 seulement si le tampon baisse.
 * Il remonte dès que la réserve revient, avec une marge pour éviter les
 * oscillations. Un changement de palier demande 12 s, sauf chute critique.
 */
class EveningShield {

    companion object {
        /** Palier de démarrage en heures chargées (Live). */
        const val START_SPEED = 0.94f
        /** Palier invisible de démarrage en VOD (Films/Séries : -5 % imperceptible). */
        const val VOD_START_SPEED = 0.95f
        /** Délai entre deux changements de palier. */
        private const val COOLDOWN_MS = 12_000L
        /** Vitesse normale. */
        const val NORMAL_SPEED = 1.0f
        /** Rattrapage maximal très doux (tonalité audio préservée par Sonic). */
        const val CATCHUP_MAX_SPEED = 1.03f
        /** Cible de coussin (s) pour le régulateur continu PID. */
        const val PID_TARGET_SEC = 55.0
    }

    private var pidIntegral = 0.0

    /**
     * Régulateur continu PID ultra-doux (0,85×/0,90× ↔ 1,03×) :
     * évite les sauts de paliers brusques et rattrape doucement le retard dès
     * que la réserve dépasse largement la cible hors déficit.
     */
    fun smoothSpeed(
        bufferedSec: Double,
        deficit: Boolean,
        zeroSpeed: Boolean,
        targetSec: Double = PID_TARGET_SEC
    ): Float {
        if (!active) return NORMAL_SPEED
        if (zeroSpeed && bufferedSec < 12.0) return if (vodMode) 0.65f else 0.60f
        if (bufferedSec < 10.0) return if (vodMode) 0.65f else 0.60f
        val error = bufferedSec - targetSec
        // Intégrale bornée pour éviter tout dépassement (anti-windup).
        pidIntegral = (pidIntegral + error * 0.002).coerceIn(-0.08, 0.03)
        val kp = if (vodMode) 0.0018 else 0.0025
        val base = if (deficit) (if (vodMode) 0.91 else 0.88) else 0.98
        val raw = base + kp * error + pidIntegral
        val minAllowed = when {
            deficit && vodMode -> 0.90
            deficit -> 0.90
            vodMode -> 0.90
            else -> 0.90
        }
        val maxAllowed = if (!deficit && !zeroSpeed && bufferedSec >= targetSec + 25.0) {
            CATCHUP_MAX_SPEED.toDouble()
        } else {
            NORMAL_SPEED.toDouble()
        }
        val clamped = raw.coerceIn(minAllowed, maxAllowed)
        // Arrondi au centième pour éviter les micro-reconfigurations Sonic inutiles.
        return ((clamped * 100.0).toInt() / 100f).coerceAtLeast(0.90f)
    }

    /** Vrai quand le mode soirée est actif (réglage + plage 18 h - 00 h). */
    @Volatile
    var active: Boolean = false
        private set

    /** Vrai pour Films & Séries : amortisseur Sonic doux (0,95 -> 0,90 -> 0,85) + matelas disque. */
    @Volatile
    var vodMode: Boolean = false
        private set

    /** Vitesse appliquée par le bouclier. */
    @Volatile
    var speed: Float = NORMAL_SPEED
        private set

    private var lastChangeAt = 0L
    private var lastRebuffers = 0

    /**
     * Active ou coupe le bouclier ; renvoie la vitesse à appliquer.
     * [predictedRatio] = débit prévu / débit requis pour cet hôte et cette heure :
     * sous 1,2×, la vitesse de départ descend directement au palier adapté.
     */
    fun configure(
        active: Boolean,
        rebufferCount: Int = 0,
        vodMode: Boolean = false,
        predictedRatio: Double? = null
    ): Float {
        this.active = active
        this.vodMode = vodMode
        lastRebuffers = rebufferCount
        pidIntegral = 0.0
        speed = when {
            !active -> NORMAL_SPEED
            vodMode -> adaptiveStartSpeed(predictedRatio, VOD_START_SPEED, 0.90f)
            else -> adaptiveStartSpeed(predictedRatio, START_SPEED, 0.90f)
        }
        lastChangeAt = System.currentTimeMillis()
        return speed.coerceAtLeast(0.90f)
    }

    /** Vitesse de départ adaptée dès la première seconde selon le débit prévu. */
    private fun adaptiveStartSpeed(predictedRatio: Double?, base: Float, min: Float): Float {
        if (predictedRatio == null || predictedRatio <= 0.0) return base
        val wanted = when {
            predictedRatio < 0.90 -> min
            predictedRatio < 1.20 -> 0.90f
            else -> base
        }
        return wanted.coerceIn(min, base)
    }

    /**
     * Palier visé selon la réserve et le débit. [bufferedSec] est la réserve
     * effective (mémoire et disque), [deficit] dit si le réseau ne couvre pas
     * le flux, [zeroSpeed] si plus rien n'arrive.
     *
     * En mode VOD ([vodMode] = true), on privilégie le matelas disque et un
     * ralentissement quasi imperceptible (0,95 -> 0,90 -> 0,85), sans descendre
     * à 0,75/0,65 tant qu'il reste au moins 15 s d'avance.
     */
    fun target(bufferedSec: Double, deficit: Boolean, zeroSpeed: Boolean): Float {
        if (!active) return NORMAL_SPEED
        if (vodMode) {
            val downVod = when {
                bufferedSec < 10.0 || (zeroSpeed && bufferedSec < 14.0) -> 0.65f
                bufferedSec < 15.0 || (zeroSpeed && bufferedSec < 22.0) -> 0.75f
                bufferedSec < 30.0 || (deficit && bufferedSec < 45.0) -> 0.85f
                bufferedSec < 50.0 || (deficit && bufferedSec < 75.0) -> 0.90f
                bufferedSec < 75.0 || deficit -> VOD_START_SPEED
                bufferedSec >= 90.0 && !deficit && !zeroSpeed -> NORMAL_SPEED
                else -> speed
            }
            if (downVod > speed && !deficit && !zeroSpeed) {
                return when {
                    speed < 0.70f && bufferedSec >= 20.0 -> 0.75f
                    speed < 0.80f && bufferedSec >= 32.0 -> 0.85f
                    speed < 0.88f && bufferedSec >= 55.0 -> 0.90f
                    speed < 0.93f && bufferedSec >= 75.0 -> VOD_START_SPEED
                    bufferedSec >= 90.0 -> NORMAL_SPEED
                    else -> speed
                }
            }
            return (if (downVod <= speed) downVod else speed).coerceAtLeast(0.90f)
        }
        val downTarget = when {
            bufferedSec < 10.0 || (zeroSpeed && bufferedSec < 18.0) ||
                (deficit && bufferedSec < 22.0) -> 0.60f
            bufferedSec < 20.0 || (zeroSpeed && bufferedSec < 30.0) ||
                (deficit && bufferedSec < 35.0) -> 0.70f
            bufferedSec < 32.0 || (zeroSpeed && bufferedSec < 42.0) ||
                (deficit && bufferedSec < 50.0) -> 0.80f
            bufferedSec < 46.0 || (zeroSpeed && bufferedSec < 55.0) ||
                (deficit && bufferedSec < 70.0) -> 0.90f
            bufferedSec < 60.0 || deficit -> START_SPEED
            bufferedSec >= 75.0 && !deficit && !zeroSpeed -> NORMAL_SPEED
            else -> speed
        }
        // Pour remonter d'un palier, on exige une marge supplémentaire (+8 s)
        // sur le seuil correspondant afin d'éviter les oscillations.
        if (downTarget > speed && !deficit && !zeroSpeed) {
            return when {
                speed < 0.65f && bufferedSec >= 22.0 -> 0.70f
                speed < 0.75f && bufferedSec >= 34.0 -> 0.80f
                speed < 0.85f && bufferedSec >= 48.0 -> 0.90f
                speed < 0.92f && bufferedSec >= 60.0 -> START_SPEED
                bufferedSec >= 75.0 -> NORMAL_SPEED
                else -> speed
            }
        }
        return (if (downTarget <= speed) downTarget else speed).coerceAtLeast(0.90f)
    }

    /**
     * Appelé chaque seconde par le lecteur. Renvoie la nouvelle vitesse quand
     * elle doit changer, sinon null (aucun changement inutile).
     */
    fun onTick(
        bufferedSec: Double,
        deficit: Boolean,
        zeroSpeed: Boolean,
        rebufferCount: Int,
        nowMs: Long = System.currentTimeMillis(),
        smoothMode: Boolean = false
    ): Float? {
        if (!active) return null
        if (rebufferCount > lastRebuffers) {
            // Coupure malgré le bouclier : on repart plus bas tout de suite.
            lastRebuffers = rebufferCount
            val restart = when {
                deficit && bufferedSec < 25.0 -> 0.60f
                deficit -> 0.70f
                bufferedSec < 20.0 -> 0.70f
                else -> 0.80f
            }
            if (restart < speed) {
                speed = restart.coerceAtLeast(0.90f)
                lastChangeAt = nowMs
                return restart.coerceAtLeast(0.90f)
            }
        }
        val wanted = if (smoothMode) {
            smoothSpeed(bufferedSec, deficit, zeroSpeed)
        } else {
            target(bufferedSec, deficit, zeroSpeed)
        }
        if (wanted == speed) return null
        val criticalDrop = wanted < speed && bufferedSec < 10.0
        val minCooldown = if (smoothMode) 4_000L else COOLDOWN_MS
        if (!criticalDrop && nowMs - lastChangeAt < minCooldown) return null
        if (smoothMode && !criticalDrop && kotlin.math.abs(wanted - speed) < 0.02f) return null
        speed = wanted.coerceAtLeast(0.90f)
        lastChangeAt = nowMs
        return wanted.coerceAtLeast(0.90f)
    }

    /** Libellé court pour l'interface (« Éco 0.90x »). */
    fun label(): String = if (active && speed < 0.999f) "Éco %.2fx".format(speed) else ""
}
