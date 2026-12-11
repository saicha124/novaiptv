package com.novatv.player.playback

data class RecoveryConfig(
    val ewmaAlpha: Double = 0.25,
    val safetyMargin: Double = 0.65,
    val liveMinBufferSec: Int = 30,
    val liveMaxBufferSec: Int = 60,
    val liveStartupBufferSec: Int = 5,
    val liveRebufferStartupSec: Int = 8,
    val vodMinBufferSec: Int = 30,
    val vodMaxBufferSec: Int = 120,
    val vodStartupBufferSec: Int = 3,
    val vodRebufferStartupSec: Int = 8,
    val evalIntervalMs: Long = 3000L,
    val stableWaitMs: Long = 45000L,
    val retryDelaysMs: List<Long> = listOf(1000L, 2000L, 4000L, 8000L),
    val retryJitterMs: Long = 500L,
    val maxRetries: Int = 6,
    val cacheMaxBytes: Long = 512L * 1024 * 1024,
    val eveningStartHour: Int = 18,
    val eveningEndHour: Int = 24
)