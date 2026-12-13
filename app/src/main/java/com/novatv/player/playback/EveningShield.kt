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
        /** Palier de démarrage en heures chargées. */
        const val START_SPEED = 0.94f
        /** Délai entre deux changements de palier. */
        private const val COOLDOWN_MS = 12_000L
        /** Vitesse normale. */
        const val NORMAL_SPEED = 1.0f
    }

    /** Vrai quand le mode soirée est actif (réglage + plage 18 h - 00 h). */
    @Volatile
    var active: Boolean = false
        private set

    /** Vitesse appliquée par le bouclier. */
    @Volatile
    var speed: Float = NORMAL_SPEED
        private set

    private var lastChangeAt = 0L
    private var lastRebuffers = 0

    /** Active ou coupe le bouclier ; renvoie la vitesse à appliquer. */
    fun configure(active: Boolean, rebufferCount: Int = 0): Float {
        this.active = active
        lastRebuffers = rebufferCount
        speed = if (active) START_SPEED else NORMAL_SPEED
        lastChangeAt = System.currentTimeMillis()
        return speed
    }

    /**
     * Palier visé selon la réserve et le débit. [bufferedSec] est la réserve
     * effective (mémoire et disque), [deficit] dit si le réseau ne couvre pas
     * le flux, [zeroSpeed] si plus rien n'arrive.
     */
    fun target(bufferedSec: Double, deficit: Boolean, zeroSpeed: Boolean): Float {
        if (!active) return NORMAL_SPEED
        // Hystérésis : on remonte 10 s au-dessus du seuil de descente.
        return when {
            bufferedSec < 12.0 || (zeroSpeed && bufferedSec < 20.0) ||
                (deficit && bufferedSec < 30.0) -> 0.60f
            bufferedSec < 25.0 || (deficit && bufferedSec < 45.0) ||
                (zeroSpeed && bufferedSec < 35.0) -> 0.70f
            bufferedSec < 42.0 || (deficit && bufferedSec < 60.0) ||
                (zeroSpeed && bufferedSec < 55.0) -> 0.80f
            bufferedSec < 60.0 || deficit -> 0.90f
            bufferedSec >= 65.0 -> NORMAL_SPEED
            else -> speed
        }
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
        nowMs: Long = System.currentTimeMillis()
    ): Float? {
        if (!active) return null
        if (rebufferCount > lastRebuffers) {
            // Coupure malgré le bouclier : on repart plus bas tout de suite.
            lastRebuffers = rebufferCount
            val restart = when {
                deficit && bufferedSec < 30.0 -> 0.60f
                deficit -> 0.70f
                bufferedSec < 25.0 -> 0.70f
                else -> 0.80f
            }
            if (restart < speed) {
                speed = restart
                lastChangeAt = nowMs
                return restart
            }
        }
        val wanted = target(bufferedSec, deficit, zeroSpeed)
        if (wanted == speed) return null
        val criticalDrop = wanted < speed - 0.15f && bufferedSec < 8.0
        if (!criticalDrop && nowMs - lastChangeAt < COOLDOWN_MS) return null
        // Montée seulement quand la réserve dépasse le seuil avec 5 s de marge.
        if (wanted > speed && bufferedSec < 65.0) return null
        speed = wanted
        lastChangeAt = nowMs
        return wanted
    }

    /** Retour à la vitesse normale (fin de lecture, sortie du mode soirée). */
    fun restore(): Float {
        active = false
        speed = NORMAL_SPEED
        return NORMAL_SPEED
    }

    /** Libellé court pour l'interface (« Éco 0.90x »). */
    fun label(): String = if (active && speed < 0.999f) "Éco %.2fx".format(speed) else ""
}
