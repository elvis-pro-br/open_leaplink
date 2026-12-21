package com.leaplink.app.transport.usb.carplay

import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build

/**
 * H.265 no CarPlay só vale com decodificador por hardware.
 *
 * Portado do `HevcSupport` do DiPlay 0.2.20 (#727): sem decodificador H.265 por
 * hardware o Android escolhe um por software, que uma central fraca não acompanha
 * com música tocando. O C10 tem um (`c2.qti.hevc.decoder`, o do Android Auto). A
 * opção de forçar o decodificador por software do DiPlay ficou de fora.
 */
object HevcSupport {
    data class Decoder(val name: String, val hardware: Boolean)

    fun usable(requested: Boolean, decoders: List<Decoder>): Boolean =
        requested && decoders.any { it.hardware }

    fun decoders(): List<Decoder> = runCatching {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { info ->
            !info.isEncoder && info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true) }
        }.map { info -> Decoder(info.name, isHardware(info.name, info)) }
    }.getOrDefault(emptyList())

    private fun isHardware(name: String, info: android.media.MediaCodecInfo): Boolean =
        if (Build.VERSION.SDK_INT >= 29) info.isHardwareAccelerated else isHardwareName(name)

    /** Antes do Android 10 não há a flag: os decodificadores do Google são por software. */
    internal fun isHardwareName(name: String): Boolean =
        !name.startsWith("OMX.google.") && !name.startsWith("c2.android.")
}
