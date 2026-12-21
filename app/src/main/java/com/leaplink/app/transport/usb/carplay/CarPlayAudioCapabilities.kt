package com.leaplink.app.transport.usb.carplay

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaCodecList
import android.media.MediaFormat

internal data class CarPlayAudioCapabilities(val microphone: Boolean, val opusOutput: Boolean, val opusInput: Boolean) {
    companion object {
        val OUTPUT_ONLY = CarPlayAudioCapabilities(false, true, false)
        fun read(context: Context): CarPlayAudioCapabilities {
            val codecs = runCatching { MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.toList() }.getOrDefault(emptyList())
            fun opus(encoder: Boolean) = codecs.any { codec -> runCatching {
                if (codec.isEncoder != encoder) return@runCatching false
                val mime = codec.supportedTypes.firstOrNull { it.equals(MediaFormat.MIMETYPE_AUDIO_OPUS, true) }
                    ?: return@runCatching false
                val capabilities = codec.getCapabilitiesForType(mime)
                val rates = if (encoder) listOf(48_000, 64_000, 96_000) else listOf(0)
                rates.all { bitrate ->
                    val format = MediaFormat.createAudioFormat(mime, 48_000, 1)
                    if (encoder) format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                    capabilities.isFormatSupported(format)
                }
            }.getOrDefault(false) }
            val microphone = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED &&
                context.packageManager.hasSystemFeature(PackageManager.FEATURE_MICROPHONE)
            return CarPlayAudioCapabilities(microphone, opus(false), opus(true))
        }
    }
}
