package com.novatv.player.playback

import java.util.UUID

/**
 * État d'une session de lecture (spec §3.A). Indépendant de l'UI.
 */
data class PlaybackSession(
    val id: String = UUID.randomUUID().toString(),
    val mediaType: MediaType,
    var sourceId: String = "",
    var positionMs: Long = 0L,
    var playerState: Int = 0,
    val startTimeMs: Long = System.currentTimeMillis(),
    var rebufferCount: Int = 0,
    var rebufferTotalMs: Long = 0L,
    var recoveryAttempts: Int = 0
) {
    fun updatePosition(posMs: Long) { positionMs = posMs }
    fun updateState(state: Int) { playerState = state }
}