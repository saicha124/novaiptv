package com.novatv.player.ui

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import com.novatv.player.App
import com.novatv.player.R
import com.novatv.player.data.Repo
import com.novatv.player.data.Store
import com.novatv.player.databinding.ActivityMultiBinding
import com.novatv.player.databinding.TilePlayerBinding
import com.novatv.player.model.Channel
import com.novatv.player.model.GroupItem
import com.novatv.player.util.MediaHttp
import com.novatv.player.util.Parental
import com.novatv.player.util.normalizeName
import kotlinx.coroutines.launch

/** Multi-écrans : jusqu'à 4 flux simultanés (limite des décodeurs de la Mi Box S). */
class MultiScreenActivity : AppCompatActivity() {

    private companion object {
        const val MAX_TILES = 4

        /** Sans nouvelle image pendant ce délai, le flux est considéré figé. */
        const val STALL_MS = 15_000L
        const val WATCH_MS = 5_000L

        /** Premier délai avant relance, doublé à chaque essai (2, 4, 8, 16 s). */
        const val RETRY_BASE_MS = 2_000L
        const val RETRY_MAX_MS = 30_000L

        /** Une lecture saine pendant ce délai remet le compteur d'essais à zéro. */
        const val HEALTHY_MS = 60_000L
    }

    private lateinit var binding: ActivityMultiBinding
    private val repo: Repo by lazy { (application as App).repo }

    private val players = arrayOfNulls<ExoPlayer>(MAX_TILES)
    private val trackSelectors = arrayOfNulls<DefaultTrackSelector>(MAX_TILES)
    private val channels = arrayOfNulls<Channel>(MAX_TILES)
    private val tiles: List<TilePlayerBinding> by lazy {
        listOf(binding.tile1, binding.tile2, binding.tile3, binding.tile4)
    }

    private var active = 0
    private var pool: List<Channel> = emptyList()

    private val handler = Handler(Looper.getMainLooper())
    private val lastPositions = LongArray(MAX_TILES) { -1L }
    private val lastMoves = LongArray(MAX_TILES)
    private val recoveries = IntArray(MAX_TILES)
    private val lastRecoveryAt = LongArray(MAX_TILES)

    /** Surveillance suspendue : relance déjà programmée, ou tuile abandonnée. */
    private val holdWatchdog = BooleanArray(MAX_TILES)

    /**
     * Une lecture live peut se figer sans erreur (lien du portail arrivé à
     * expiration) : on surveille l'avancée de chaque tuile et on relance le flux
     * avec un délai qui s'allonge, en affichant l'état sur la tuile.
     */
    private val watchdog = object : Runnable {
        override fun run() {
            val now = System.currentTimeMillis()
            players.forEachIndexed { index, exo ->
                if (exo == null || channels[index] == null ||
                    tiles[index].root.visibility != View.VISIBLE || !exo.playWhenReady
                ) {
                    lastMoves[index] = now
                    return@forEachIndexed
                }
                val position = exo.currentPosition
                if (position != lastPositions[index]) {
                    lastPositions[index] = position
                    lastMoves[index] = now
                    markHealthy(index, now)
                    return@forEachIndexed
                }
                if (now - lastMoves[index] >= STALL_MS && !holdWatchdog[index]) {
                    scheduleRetry(index, now)
                }
            }
            handler.postDelayed(this, WATCH_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMultiBinding.inflate(layoutInflater)
        setContentView(binding.root)

        pool = repo.visibleChannels()
        if (pool.isEmpty()) {
            Toast.makeText(this, R.string.no_channels, Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        tiles.forEachIndexed { index, tile ->
            val exo = buildPlayer(index)
            players[index] = exo
            tile.player.player = exo
            tile.root.setOnClickListener {
                setActive(index)
                showTileMenu(index)
            }
            tile.root.setOnLongClickListener {
                setActive(index)
                showTileMenu(index)
                true
            }
            tile.root.setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) setActive(index)
            }
            val channel = pool[index % pool.size]
            channels[index] = channel
            labelTile(index)
            playTile(index, channel)
        }

        applyQualityLimits()
        binding.btnPick.setOnClickListener { showTileMenu(active) }
        binding.btnLayout.setOnClickListener { toggleLayout() }
        setActive(0)
        tiles[0].root.requestFocus()
        handler.postDelayed(watchdog, WATCH_MS)
    }

    /** L'image avance de nouveau : le message disparaît tout de suite, le
     *  compteur d'essais ne repart à zéro qu'après une minute de lecture saine. */
    private fun markHealthy(index: Int, now: Long) {
        if (tiles[index].tileStatus.visibility == View.VISIBLE) setTileStatus(index, null)
        if (recoveries[index] == 0) return
        if (now - lastRecoveryAt[index] >= HEALTHY_MS) recoveries[index] = 0
    }

    /**
     * Tuile figée : prévient à l'écran puis relance après un délai croissant
     * (2, 4, 8, 16 s puis 30 s). Le nombre d'essais et l'activation viennent des
     * réglages ; à la limite, la tuile reste marquée au lieu d'échouer sans rien dire.
     */
    private fun scheduleRetry(index: Int, now: Long) {
        val store = repo.store
        val channelId = channels[index]?.id ?: return
        lastMoves[index] = now

        if (!store.multiReconnect) {
            holdWatchdog[index] = true
            setTileStatus(index, "Flux figé · reconnexion auto désactivée")
            return
        }

        val limit = store.multiReconnectAttempts
        val attempt = recoveries[index] + 1
        if (limit > 0 && attempt > limit) {
            holdWatchdog[index] = true
            setTileStatus(index, "Flux interrompu · appui long pour changer de chaîne")
            Toast.makeText(
                this,
                "Écran ${index + 1} : flux interrompu après $limit tentative(s)",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        recoveries[index] = attempt
        lastRecoveryAt[index] = now
        holdWatchdog[index] = true
        val delayMs = minOf(RETRY_MAX_MS, RETRY_BASE_MS shl (attempt - 1).coerceAtMost(4))
        val total = if (limit > 0) "$attempt / $limit" else "$attempt"
        setTileStatus(index, "Image figée · tentative $total dans ${delayMs / 1000} s")
        handler.postDelayed({ relaunch(index, channelId, attempt) }, delayMs)
    }

    /** Relance le flux d'une tuile figée, avec une session de portail renouvelée. */
    private fun relaunch(index: Int, channelId: String, attempt: Int) {
        holdWatchdog[index] = false
        lastMoves[index] = System.currentTimeMillis()
        if (channels[index]?.id != channelId || tiles[index].root.visibility != View.VISIBLE) return
        setTileStatus(index, "Reconnexion…")
        lifecycleScope.launch {
            // Un lien de portail expire : la session est rouverte avant l'essai suivant.
            if (attempt >= 2) repo.renewStalkerSession()
            val url = repo.streamUrl(channels[index] ?: return@launch)
            if (channels[index]?.id != channelId || url.isBlank()) return@launch
            players[index]?.let { exo ->
                exo.setMediaItem(MediaItem.fromUri(url))
                exo.prepare()
                exo.playWhenReady = true
            }
        }
    }

    /** Message au centre de la tuile (null = le retire). */
    private fun setTileStatus(index: Int, text: String?) {
        val status = tiles[index].tileStatus
        if (text == null) {
            status.visibility = View.GONE
        } else {
            status.text = text
            status.visibility = View.VISIBLE
        }
    }

    private fun buildPlayer(index: Int): ExoPlayer {
        // Plusieurs flux en parallèle : on garde une avance confortable pour
        // absorber un segment lent sans que l'image se fige, et on laisse un
        // décodeur vidéo disponible par tuile (pas de bascule de cadence).
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(20_000, 60_000, 2_500, 4_000)
            .build()
        val tracks = DefaultTrackSelector(this)
        trackSelectors[index] = tracks
        val exo = ExoPlayer.Builder(this)
            .setMediaSourceFactory(MediaHttp.fanoutMediaSourceFactory(this))
            .setLoadControl(loadControl)
            .setTrackSelector(tracks)
            .build()
        exo.setVideoChangeFrameRateStrategy(C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF)
        // Pas de focus audio partagé : sinon le décodeur qui prend le focus met
        // les autres en pause. Les quatre flux jouent, seul le volume varie.
        exo.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build(),
            false
        )
        exo.volume = 0f
        exo.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                // Même chemin que l'image figée : délai croissant et message affiché.
                if (!holdWatchdog[index]) scheduleRetry(index, System.currentTimeMillis())
            }
        })
        return exo
    }

    private fun setActive(index: Int) {
        active = index
        players.forEachIndexed { position, player ->
            player?.volume = if (position == index) 1f else 0f
        }
        tiles.indices.forEach {
            // Les tuiles muettes n'ouvrent pas de décodeur audio : sur la box,
            // c'est une piste de plus par flux qui manque aux autres écrans.
            applyAudio(it)
            labelTile(it)
        }
    }

    /** Seul l'écran actif décode le son. */
    private fun applyAudio(index: Int) {
        val player = players[index] ?: return
        runCatching {
            player.trackSelectionParameters = player.trackSelectionParameters
                .buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, index != active)
                .build()
        }
    }

    /**
     * Définition maximale des tuiles, réglable dans « Lecture » : par défaut
     * 720p dès trois flux (quatre décodeurs et la bande passante de la box),
     * 1080p forcé ou qualité d'origine au choix de l'utilisateur.
     */
    private fun applyQualityLimits() {
        val crowded = tiles.count { it.root.visibility == View.VISIBLE } >= 3
        // largeur, hauteur, débit : Int.MAX_VALUE = aucune limite.
        val limits = when (repo.store.multiQuality) {
            Store.MULTI_QUALITY_ORIGINAL -> intArrayOf(Int.MAX_VALUE, Int.MAX_VALUE, Int.MAX_VALUE)
            Store.MULTI_QUALITY_1080P -> intArrayOf(1920, 1080, 8_000_000)
            else -> if (crowded) intArrayOf(1280, 720, 2_500_000)
            else intArrayOf(1920, 1080, 6_000_000)
        }
        trackSelectors.forEach { selector ->
            if (selector == null) return@forEach
            runCatching {
                selector.setParameters(
                    selector.buildUponParameters()
                        .setMaxVideoSize(limits[0], limits[1])
                        .setMaxVideoBitrate(limits[2])
                )
            }
        }
    }

    /** La seconde rangée de tuiles est visible (disposition 2 × 2). */
    private fun row2Visible(): Boolean = binding.row2.visibility == View.VISIBLE

    private fun setRow2Visible(visible: Boolean) {
        binding.row2.visibility = if (visible) View.VISIBLE else View.GONE
        binding.btnLayout.text = if (visible) "2 × 2" else "1 × 2"
    }

    /** Le haut-parleur signale l'écran qui émet le son. */
    private fun labelTile(index: Int) {
        val channel = channels[index] ?: return
        tiles[index].tileName.text = if (index == active) "🔊 ${channel.name}" else channel.name
    }

    private fun showTileMenu(index: Int) {
        val channel = channels[index]
        val labels = arrayOf(
            "Ajouter un écran",
            "Rechercher et ajouter",
            "Changer de chaîne",
            if (players[index]?.isPlaying == true) "Pause" else "Reprendre",
            "Agrandir l'écran",
            "Plein écran",
            "Retirer l'écran"
        )
        AlertDialog.Builder(this)
            .setTitle(channel?.name ?: "Écran ${index + 1}")
            .setItems(labels) { _, which ->
                when (which) {
                    0 -> addScreen()
                    1 -> searchAndAdd()
                    2 -> pick(index)
                    3 -> togglePause(index)
                    4 -> enlarge(index)
                    5 -> fullScreen(index)
                    6 -> removeScreen(index)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun addScreen() {
        val free = channels.indices.firstOrNull { channels[it] == null || tiles[it].root.visibility != View.VISIBLE }
        if (free == null) {
            Toast.makeText(
                this,
                "4 écrans maximum sur cet appareil (décodeurs simultanés limités).",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        tiles[free].root.visibility = View.VISIBLE
        if (free >= 2) setRow2Visible(true)
        applyQualityLimits()
        pick(free)
    }

    private fun searchAndAdd() {
        val field = EditText(this).apply {
            hint = "Nom de la chaîne"
            inputType = InputType.TYPE_CLASS_TEXT
            setPadding(40, 24, 40, 24)
        }
        AlertDialog.Builder(this)
            .setTitle("Rechercher et ajouter")
            .setView(field)
            .setPositiveButton("Chercher") { _, _ ->
                val needle = normalizeName(field.text.toString())
                if (needle.isBlank()) return@setPositiveButton
                val matches = pool.filter { normalizeName(it.name).contains(needle) }.take(40)
                if (matches.isEmpty()) {
                    Toast.makeText(this, "Aucune chaîne trouvée", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val free = channels.indices.firstOrNull {
                    channels[it] == null || tiles[it].root.visibility != View.VISIBLE
                } ?: active
                if (tiles[free].root.visibility != View.VISIBLE) {
                    tiles[free].root.visibility = View.VISIBLE
                    if (free >= 2) setRow2Visible(true)
                }
                AlertDialog.Builder(this)
                    .setTitle("Ajouter sur l'écran ${free + 1}")
                    .setItems(matches.map { it.name }.toTypedArray()) { _, which ->
                        val channel = matches[which]
                        Parental.gate(this, repo, channel) { tune(free, channel) }
                    }
                    .show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Choix en deux temps : catégorie (françaises d'abord), puis chaîne. */
    private fun pick(index: Int) {
        setActive(index)
        val groups = repo.groups()
        if (groups.isEmpty()) {
            pickChannel(index, GroupItem("all", "Toutes les chaînes", GroupItem.Kind.ALL))
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Écran ${index + 1} · catégorie")
            .setItems(groups.map { it.title }.toTypedArray()) { _, which ->
                pickChannel(index, groups[which])
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun pickChannel(index: Int, group: GroupItem) {
        val list = repo.channelsFor(group.key).ifEmpty { pool }
        if (list.isEmpty()) {
            Toast.makeText(this, R.string.no_channels, Toast.LENGTH_SHORT).show()
            return
        }
        val names = list.map { channel ->
            if (repo.isLocked(channel)) "🔒 ${channel.name}" else channel.name
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("${group.title} · écran ${index + 1}")
            .setItems(names) { _, which ->
                val channel = list[which]
                Parental.gate(this, repo, channel) { tune(index, channel) }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun tune(index: Int, channel: Channel) {
        channels[index] = channel
        labelTile(index)
        playTile(index, channel)
    }

    /** Résout l'URL (portails Stalker) puis lance le flux dans la tuile. */
    private fun playTile(index: Int, channel: Channel) {
        lastPositions[index] = -1L
        lastMoves[index] = System.currentTimeMillis()
        recoveries[index] = 0
        lastRecoveryAt[index] = 0L
        holdWatchdog[index] = false
        setTileStatus(index, null)
        lifecycleScope.launch {
            val url = repo.streamUrl(channel)
            if (channels[index]?.id != channel.id) return@launch
            players[index]?.let { exo ->
                exo.setMediaItem(MediaItem.fromUri(url))
                exo.prepare()
                exo.playWhenReady = true
            }
        }
    }

    private fun togglePause(index: Int) {
        val player = players[index] ?: return
        player.playWhenReady = !player.playWhenReady
    }

    private fun enlarge(index: Int) {
        tiles.forEachIndexed { position, tile ->
            tile.root.visibility = if (position == index) View.VISIBLE else View.GONE
            if (position != index) players[position]?.pause()
        }
        setRow2Visible(index >= 2)
        applyQualityLimits()
        setActive(index)
        Toast.makeText(this, "Écran agrandi · appui long pour ajouter un écran", Toast.LENGTH_SHORT).show()
    }

    private fun fullScreen(index: Int) {
        val channel = channels[index] ?: return
        startActivity(
            Intent(this, PlayerActivity::class.java)
                .putExtra(PlayerActivity.EXTRA_CHANNEL_ID, channel.id)
                .putExtra(PlayerActivity.EXTRA_LIST_KEY, "all")
        )
    }

    private fun removeScreen(index: Int) {
        if (channels.count { it != null } <= 1) {
            Toast.makeText(this, "Au moins un écran doit rester actif", Toast.LENGTH_SHORT).show()
            return
        }
        players[index]?.stop()
        players[index]?.clearMediaItems()
        channels[index] = null
        holdWatchdog[index] = false
        setTileStatus(index, null)
        tiles[index].tileName.text = "Écran libre"
        tiles[index].root.visibility = View.GONE
        if (channels[2] == null && channels[3] == null) setRow2Visible(false)
        applyQualityLimits()
        setActive(channels.indexOfFirst { it != null }.coerceAtLeast(0))
    }

    private fun toggleLayout() {
        val showSecondRow = !row2Visible()
        setRow2Visible(showSecondRow)
        if (!showSecondRow) {
            for (index in 2..3) {
                players[index]?.pause()
                tiles[index].root.visibility = View.GONE
            }
            if (active > 1) setActive(0)
        } else {
            for (index in 2..3) {
                if (channels[index] == null) continue
                tiles[index].root.visibility = View.VISIBLE
                players[index]?.play()
            }
        }
        applyQualityLimits()
        applyAudio(active)
    }

    override fun onPause() {
        super.onPause()
        players.forEach { it?.pause() }
    }

    override fun onResume() {
        super.onResume()
        // Tous les écrans reprennent ensemble ; seul l'actif garde le son.
        players.forEachIndexed { position, player ->
            player?.volume = if (position == active) 1f else 0f
            applyAudio(position)
            player?.play()
        }
        applyQualityLimits()
    }

    override fun onDestroy() {
        // Retire aussi les relances programmées d'une tuile.
        handler.removeCallbacksAndMessages(null)
        players.forEach { it?.release() }
        players.fill(null)
        super.onDestroy()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            finish()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }
}
