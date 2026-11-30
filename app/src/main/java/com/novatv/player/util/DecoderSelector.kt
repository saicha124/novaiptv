package com.novatv.player.util

import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector

/**
 * Applique le choix « automatique / matériel / logiciel » des réglages de lecture.
 * En automatique, la liste de Media3 est renvoyée telle quelle ; sinon les décodeurs
 * non désirés sont écartés, avec repli sur la liste complète s'il n'en reste aucun.
 */
class DecoderSelector(
    private val videoMode: String,
    private val audioMode: String
) : MediaCodecSelector {

    override fun getDecoderInfos(
        mimeType: String,
        requiresSecureDecoder: Boolean,
        requiresTunnelingDecoder: Boolean
    ): List<MediaCodecInfo> {
        val infos = MediaCodecSelector.DEFAULT.getDecoderInfos(
            mimeType,
            requiresSecureDecoder,
            requiresTunnelingDecoder
        )
        val mode = if (mimeType.startsWith("audio/")) audioMode else videoMode
        if (mode == MODE_AUTO || infos.size < 2) return infos
        val wanted = infos.filter { isSoftware(it.name) == (mode == MODE_SOFTWARE) }
        return wanted.ifEmpty { infos }
    }

    private fun isSoftware(name: String): Boolean {
        val lower = name.lowercase()
        return lower.contains("c2.android") ||
            lower.contains("omx.google") ||
            lower.contains("software") ||
            lower.contains("ffmpeg")
    }

    companion object {
        const val MODE_AUTO = "auto"
        const val MODE_HARDWARE = "hardware"
        const val MODE_SOFTWARE = "software"

        fun label(mode: String): String = when (mode) {
            MODE_HARDWARE -> "matériel"
            MODE_SOFTWARE -> "logiciel"
            else -> "automatique"
        }
    }
}
