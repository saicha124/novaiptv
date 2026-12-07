package com.novatv.player.playback

/**
 * Politique Live (spec §8). Profils de tampon et comportement. Les valeurs
 * initiales sont configurables via RecoveryConfig.
 */
class LiveController(private val config: RecoveryConfig) {
    val minBufferSec: Int get() = config.liveMinBufferSec
    val maxBufferSec: Int get() = config.liveMaxBufferSec
    val startupBufferSec: Int get() = config.liveStartupBufferSec
    val rebufferStartupSec: Int get() = config.liveRebufferStartupSec
    val evalIntervalMs: Long get() = config.evalIntervalMs

    val disablePreloading: Boolean = true
    val cacheLiveStream: Boolean = false
}