package com.novatv.player.ui

import android.os.Handler
import android.os.Looper
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import coil.load
import com.novatv.player.R
import com.novatv.player.data.Repo
import com.novatv.player.databinding.ActivityMainBinding
import com.novatv.player.model.Channel
import com.novatv.player.util.formatTime
import com.novatv.player.util.progressOf
import kotlinx.coroutines.launch

/**
 * Aperçu de la chaîne survolée dans l'onglet TV, comme dans TiviMate : la vidéo
 * joue en muet dans un petit lecteur et la fiche du programme suit la liste.
 *
 * Un seul lecteur est créé, et il est relâché dès que l'onglet change ou que
 * l'application passe en arrière-plan : le décodeur reste libre pour la lecture
 * plein écran, ce qui compte sur un boîtier TV.
 *
 * L'aperçu vidéo peut être coupé dans les Réglages (Réseau / TV qui rame) :
 * aucun lecteur n'est alors créé, ni au survol, ni au retour sur l'onglet, ni
 * pendant le chargement d'une URL ; seul le panneau reste, avec sa fiche.
 */
class ChannelPreview(
    private val activity: AppCompatActivity,
    private val repo: Repo,
    private val binding: ActivityMainBinding
) {

    private companion object {
        /** Laisse le focus se poser avant d'ouvrir un flux (navigation rapide). */
        const val HOVER_DELAY_MS = 450L
        const val DISABLED = "Aperçu vidéo désactivé"
    }

    private val handler = Handler(Looper.getMainLooper())
    private var player: ExoPlayer? = null
    private var channel: Channel? = null
    private var pending: Runnable? = null
    private var token = 0

    /** Son de l'aperçu, persisté dans les réglages (muet par défaut). */
    private var muted: Boolean
        get() = repo.store.tvMiniPlayerMuted
        set(value) { repo.store.tvMiniPlayerMuted = value }

    init {
        binding.previewMute.setOnClickListener { toggleMute() }
        updateMuteLabel()
    }

    /** Vrai quand le panneau d'aperçu est réellement affiché (télévision, onglet TV). */
    private val visible: Boolean
        get() = binding.previewPane.visibility == View.VISIBLE

    /** L'aperçu vidéo peut être coupé dans les Réglages (box qui rame). */
    private val enabled: Boolean
        // Le mode économie coupe l'aperçu vidéo : c'est lui qui coûte le plus
        // cher en mémoire et en bande passante sur une box lente.
        get() = repo.store.tvMiniPlayer && !repo.store.ecoMode

    /** Aperçu la chaîne survolée ; sans effet si le panneau est masqué. */
    fun hover(value: Channel?) {
        if (!visible || value == null) return
        // On mémorise si la chaîne était déjà affichée avant de l'écraser :
        // le clic sur le mini-lecteur utilise la chaîne affichée, mais on ne
        // relance le flux que si elle a changé.
        val wasSame = value.id == channel?.id
        // La chaîne affichée est connue tout de suite, même avant le chargement
        // du flux (450 ms) : le clic sur le mini-lecteur ne doit jamais lancer
        // une chaîne précédente ou « Chine ».
        channel = value
        bind(value)
        if (!enabled) {
            showDisabled(value)
            return
        }
        if (wasSame && player != null) return
        cancelPending()
        val task = Runnable { play(value) }
        pending = task
        handler.postDelayed(task, HOVER_DELAY_MS)
    }

    /** Premier aperçu d'un onglet TV encore vide. */
    fun ensure(value: Channel?) {
        if (channel != null) return
        hover(value)
    }

    /** Retour sur l'onglet TV : la dernière chaîne survolée reprend. */
    fun resume() {
        val value = channel ?: return
        if (!visible) return
        bind(value)
        if (enabled) play(value) else showDisabled(value)
    }

    /** Met à jour la fiche (programme en cours, avancement) sans toucher au flux. */
    fun refresh() {
        channel?.let { bind(it) }
    }

    /** Relâche le décodeur : obligatoire avant une lecture plein écran. */
    fun stop() {
        detach(if (enabled) "Aperçu en pause" else DISABLED)
    }

    /** Chaîne actuellement affichée dans le mini-lecteur. */
    fun currentChannel(): Channel? = channel

    /** Quitte l'onglet TV : l'aperçu est oublié et sera recréé au retour. */
    fun forget() {
        stop()
        channel = null
    }

    /** Aperçu coupé : la fiche reste affichée, aucun flux n'est ouvert. */
    private fun showDisabled(value: Channel) {
        channel = value
        detach(DISABLED)
    }

    /** Coupe le flux en cours (et tout chargement d'URL) et affiche un message. */
    private fun detach(message: String) {
        token++
        cancelPending()
        releasePlayer()
        binding.previewWaiting.visibility = View.VISIBLE
        binding.previewWaiting.text = message
    }

    private fun releasePlayer() {
        player?.release()
        player = null
        binding.previewView.player = null
    }

    private fun cancelPending() {
        pending?.let { handler.removeCallbacks(it) }
        pending = null
    }

    private fun play(value: Channel) {
        // Dernier rempart : l'option a pu être décochée depuis le survol.
        if (!enabled) {
            showDisabled(value)
            return
        }
        channel = value
        if (repo.isLocked(value)) {
            detach("Chaîne verrouillée")
            return
        }
        binding.previewWaiting.visibility = View.VISIBLE
        binding.previewWaiting.text = "Chargement de l'aperçu…"
        val mine = ++token
        activity.lifecycleScope.launch {
            val url = runCatching { repo.streamUrl(value) }.getOrDefault("")
            // Option décochée, autre chaîne survolée ou onglet quitté entre-temps :
            // aucun lecteur ne doit être créé.
            if (mine != token || !visible || !enabled) return@launch
            if (url.isBlank()) {
                binding.previewWaiting.visibility = View.VISIBLE
                binding.previewWaiting.text = "Aperçu indisponible"
                return@launch
            }
            val exo = player ?: buildPlayer().also { player = it }
            exo.setMediaItem(MediaItem.fromUri(url))
            exo.prepare()
            exo.playWhenReady = true
        }
    }

    private fun buildPlayer(): ExoPlayer {
        val exo = ExoPlayer.Builder(activity).build()
        // Aperçu silencieux par défaut : le son appartient à la lecture plein écran,
        // mais l'utilisateur peut réactiver le son via le bouton dédié.
        exo.volume = if (muted) 0f else 0.4f
        exo.playWhenReady = true
        binding.previewView.player = exo
        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                when (state) {
                    Player.STATE_READY -> binding.previewWaiting.visibility = View.GONE
                    Player.STATE_BUFFERING -> {
                        binding.previewWaiting.visibility = View.VISIBLE
                        binding.previewWaiting.text = "Chargement de l'aperçu…"
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                binding.previewWaiting.visibility = View.VISIBLE
                binding.previewWaiting.text = "Aperçu indisponible"
            }
        })
        return exo
    }

    /** Active ou coupe le son de l'aperçu. */
    private fun toggleMute() {
        muted = !muted
        player?.volume = if (muted) 0f else 0.4f
        updateMuteLabel()
    }

    private fun updateMuteLabel() {
        binding.previewMute.text = if (muted) "🔇" else "🔊"
    }

    /** Nom, logo et fiche du programme de la chaîne survolée. */
    private fun bind(value: Channel) {
        // Garde la chaîne affichée à jour, même si le flux n'est pas encore prêt.
        channel = value
        binding.previewName.text = repo.displayName(value)
        binding.previewLogo.load(value.logo.takeIf { it.isNotBlank() }) {
            placeholder(R.drawable.bg_logo)
            error(R.drawable.bg_logo)
        }
        binding.previewBadge.text = "● EN DIRECT"

        val now = repo.programAt(value)
        if (now == null) {
            binding.previewTime.text = ""
            binding.previewProgram.text = activity.getString(R.string.no_program)
            binding.previewDesc.text = ""
            binding.previewProgress.progress = 0
            return
        }
        binding.previewTime.text = "${formatTime(now.start)} - ${formatTime(now.stop)}"
        binding.previewProgram.text = now.title
        binding.previewDesc.text = now.desc
        binding.previewProgress.progress =
            (progressOf(now.start, now.stop, System.currentTimeMillis()) * 1000).toInt()
    }
}
