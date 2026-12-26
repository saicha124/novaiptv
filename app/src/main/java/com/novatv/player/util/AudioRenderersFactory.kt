package com.novatv.player.util

import android.content.Context
import androidx.media3.common.C
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink

/**
 * RenderersFactory qui controle le passthrough audio.
 *
 * Par defaut Media3 propose tous les encodages supportes par la sortie audio
 * du peripherique (PCM et formats compresses AC3/EAC3/DTS/AC4). Ici :
 *  - passthrough actif  : on conserve ces encodages compresses, le flux est
 *    envoye tel quel au decodeur HDMI sans reencodage ;
 *  - passthrough inactif : seuls les formats PCM restent declares, Media3
 *    decode donc l'audio en PCM avant de l'envoyer au peripherique.
 */
class AudioRenderersFactory(
    context: Context,
    private val passthrough: Boolean
) : DefaultRenderersFactory(context) {

    override fun buildAudioSink(
        context: Context,
        enableFloatOutput: Boolean,
        enableAudioTrackPlaybackParams: Boolean
    ): AudioSink {
        val device = AudioCapabilities.getCapabilities(context)
        val encodings = ArrayList<Int>()
        for (encoding in PCM_ENCODINGS) {
            if (device.supportsEncoding(encoding)) encodings.add(encoding)
        }
        if (passthrough) {
            for (encoding in COMPRESSED_ENCODINGS) {
                if (device.supportsEncoding(encoding)) encodings.add(encoding)
            }
        }
        // Downmix stéréo quand le passthrough est désactivé ou que la sortie
        // ne supporte pas plus de canaux : évite les coupures audio sur une TV
        // stéréo recevant un flux multicanal.
        val maxChannels = if (passthrough) device.maxChannelCount
        else minOf(device.maxChannelCount, 2).coerceAtLeast(1)
        val capabilities = AudioCapabilities(encodings.toIntArray(), maxChannels)
        return DefaultAudioSink.Builder(context)
            .setAudioCapabilities(capabilities)
            .setEnableFloatOutput(enableFloatOutput)
            .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
            .build()
    }

    companion object {
        private val PCM_ENCODINGS = intArrayOf(
            C.ENCODING_PCM_16BIT,
            C.ENCODING_PCM_8BIT,
            C.ENCODING_PCM_24BIT,
            C.ENCODING_PCM_32BIT,
            C.ENCODING_PCM_FLOAT
        )

        private val COMPRESSED_ENCODINGS = intArrayOf(
            C.ENCODING_AC3,
            C.ENCODING_E_AC3,
            C.ENCODING_E_AC3_JOC,
            C.ENCODING_DTS,
            C.ENCODING_DTS_HD,
            C.ENCODING_AC4
        )
    }
}
