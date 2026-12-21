package com.leaplink.app.video

import android.content.Context
import android.media.MediaCodecList
import com.leaplink.app.diagnostics.OalLog

object VideoAutoConfigurator {
    fun detect(context: Context): C10VideoProfile {
        // Tela principal (display 0), nunca a janela ativa: com o painel do
        // motorista aberto, a medida seguia o display 2 (1920x720) e o perfil
        // caía para 720p.
        val (panelW, panelH) = MainDisplay.size(context) ?: (2560 to 1440)
        val codecs = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { !it.isEncoder }
        val supported = mutableListOf<C10VideoProfile>()
        // Use software only when no usable hardware tier exists.
        for (hardware in listOf(true, false)) {
            for (info in codecs.filter { it.isHardwareAccelerated == hardware }) {
                for ((codec, mime) in listOf("h264" to CodecSelector.MIME_H264,
                    "h265" to CodecSelector.MIME_H265)) {
                    if (info.supportedTypes.none { it.equals(mime, ignoreCase = true) }) continue
                    val capabilities = runCatching { info.getCapabilitiesForType(mime).videoCapabilities }
                        .getOrNull() ?: continue
                    for ((resolution, width, height) in listOf(
                        Triple("1440p", 2560, 1440), Triple("1080p", 1920, 1080),
                        Triple("720p", 1280, 720), Triple("480p", 800, 480),
                    )) {
                        if (codec == "h264" && width > 1920) continue
                        // A escolha do usuário primeiro; sem suporte nela, cai para 30.
                        val fps = listOf(ProjectionFrameRate.androidAutoFps, 30).distinct().firstOrNull {
                            runCatching { capabilities.areSizeAndRateSupported(width, height, it.toDouble()) }
                                .getOrDefault(false)
                        } ?: continue
                        supported.add(C10VideoProfile(codec, resolution, width, height, fps))
                    }
                }
            }
            val longSide = maxOf(panelW, panelH).coerceAtLeast(800)
            val shortSide = minOf(panelW, panelH).coerceAtLeast(480)
            if (supported.any { it.width <= longSide && it.height <= shortSide }) break
            supported.clear()
        }
        return C10VideoPolicy.select(panelW, panelH, supported).also {
            OalLog.i("C10Video", "Automatic profile: ${it.width}x${it.height} ${it.codec} ${it.fps}fps " +
                "panel=${panelW}x${panelH} limit=2560x1440")
        }
    }
}
