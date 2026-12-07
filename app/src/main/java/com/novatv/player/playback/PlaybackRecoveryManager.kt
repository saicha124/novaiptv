package com.novatv.player.playback

import kotlin.random.Random

class PlaybackRecoveryManager(private val config: RecoveryConfig) {

    fun classifyError(httpStatus: Int, cause: Throwable?): ErrorCategory {
        return when {
            httpStatus == 408 || httpStatus == 504 || cause is java.net.SocketTimeoutException ||
                cause is java.io.InterruptedIOException -> ErrorCategory.NETWORK_TIMEOUT
            httpStatus in 500..599 -> ErrorCategory.HTTP_5XX
            httpStatus == 401 || httpStatus == 403 -> ErrorCategory.HTTP_401_403
            httpStatus == 404 -> ErrorCategory.HTTP_404
            httpStatus == 429 -> ErrorCategory.HTTP_429
            cause is androidx.media3.common.PlaybackException &&
                cause.errorCode in setOf(
                    androidx.media3.common.PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
                    androidx.media3.common.PlaybackException.ERROR_CODE_DECODING_FAILED,
                    androidx.media3.common.PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED
                ) -> ErrorCategory.DECODER_ERROR
            else -> if (cause != null) ErrorCategory.INVALID_MEDIA else ErrorCategory.UNKNOWN
        }
    }

    fun shouldRetry(category: ErrorCategory, attempt: Int): Boolean {
        // attempt est le numéro de tentative (1-based) ; on autorise jusqu'à maxRetries.
        if (attempt > config.maxRetries) return false
        return when (category) {
            ErrorCategory.HTTP_404 -> false
            ErrorCategory.HTTP_401_403 -> false
            else -> true
        }
    }

    fun nextRetryDelayMs(attempt: Int, evening: Boolean, retryAfterMs: Long = 0L): Long {
        val idx = (attempt - 1).coerceIn(0, config.retryDelaysMs.lastIndex)
        val base = config.retryDelaysMs.getOrElse(idx) { config.retryDelaysMs.last() }
        val maxDelay = if (evening) 60000L else 30000L
        val jitter = Random.nextLong(0, config.retryJitterMs + 1)
        val candidate = if (retryAfterMs > 0L) retryAfterMs else base + jitter
        val cap = if (retryAfterMs > 0L) 300_000L else maxDelay + config.retryJitterMs
        return candidate.coerceAtMost(cap)
    }

}
