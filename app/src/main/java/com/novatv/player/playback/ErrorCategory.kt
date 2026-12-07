package com.novatv.player.playback

enum class ErrorCategory {
    NETWORK_TIMEOUT, HTTP_5XX, HTTP_401_403, HTTP_404, HTTP_429,
    INVALID_MEDIA, DECODER_ERROR, UNKNOWN
}