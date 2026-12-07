package com.novatv.player.playback

enum class AdaptiveDecision {
    KEEP, REDUCE_QUALITY, INCREASE_BUFFER, PREPARE_RECOVERY, SWITCH_RENDITION, WAIT_STABILITY
}