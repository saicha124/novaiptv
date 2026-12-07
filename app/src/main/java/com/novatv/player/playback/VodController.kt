package com.novatv.player.playback

/**
 * Politique VOD (spec §9). Profils de tampon et comportement.
 */
class VodController(private val config: RecoveryConfig) {
    val minBufferSec: Int get() = config.vodMinBufferSec
    val maxBufferSec: Int get() = config.vodMaxBufferSec
    val startupBufferSec: Int get() = config.vodStartupBufferSec
    val rebufferStartupSec: Int get() = config.vodRebufferStartupSec
}