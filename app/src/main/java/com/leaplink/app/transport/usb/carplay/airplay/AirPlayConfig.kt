// Portado do núcleo shared do DiPlay/xcertplay (GPL-3.0).
// Origem: airplay/AirPlayConfig.kt; ver docs/PORTING-CARPLAY.md.
package com.leaplink.app.transport.usb.carplay.airplay

/** Display insets in pixels, used for CarPlay viewArea and safeArea declarations. */
data class AirPlayInsets(
    val top: Int = 0,
    val bottom: Int = 0,
    val left: Int = 0,
    val right: Int = 0,
)

/** One display advertised to the phone in /info. */
data class AirPlayDisplayConfig(
    val widthPixels: Int,
    val heightPixels: Int,
    val widthPhysicalMm: Int? = null,
    val heightPhysicalMm: Int? = null,
    val fps: Int = 60,
    val primaryInputDevice: Int = 1,
    val viewArea: AirPlayInsets? = null,
    val safeArea: AirPlayInsets? = null,
    val safeAreaDrawOutside: Boolean? = null,
    val initialUrl: String? = null,
    /** Display feature bits; null keeps the main-screen default (high-fidelity touch and knobs). */
    val features: Int? = null,
    /**
     * The view areas CarPlay may use on this display, or null for the whole display as one area. With
     * several, the car moves CarPlay between them with updateViewArea, without reconnecting.
     */
    val viewAreas: List<AirPlayViewArea>? = null,
    /** The area CarPlay starts in, an index into [viewAreas]. */
    val initialViewArea: Int = 0,
)

/**
 * A rectangle of the display's stream that CarPlay can draw in, and optionally the edge for its dock
 * ([AirPlayInfoPlist.DOCK_EDGE_DRIVER_SIDE] or [AirPlayInfoPlist.DOCK_EDGE_BOTTOM]; null leaves it to
 * the iPhone).
 */
data class AirPlayViewArea(
    val width: Int,
    val height: Int,
    val originX: Int = 0,
    val originY: Int = 0,
    val dockEdge: Int? = null,
)

/** One OEM homescreen icon. */
data class AirPlayIcon(
    val widthPixels: Int,
    val heightPixels: Int,
    val data: ByteArray,
)

/**
 * O que o receptor anuncia em `audioFormats` — e, portanto, o que aceita no SETUP.
 *
 * A regra é uma só: **anunciar só o que a central toca**. O iPhone escolhe dentro do
 * anúncio; se escolhe algo que a reprodução descarta, o resultado é silêncio com
 * sessão "saudável".
 */
enum class AirPlayAudioProfile(val opus: Boolean, val losslessMainHigh: Boolean) {
    /**
     * O padrão, no cabo e no sem fio: **exatamente** o anúncio do DiPlay
     * (`AirPlayInfoPlist.audioFormats` do upstream). LPCM nas rotas de mídia e voz,
     * Opus também nas de voz e alerta, e a música do fluxo 102 em AAC-LC. No cabo o
     * iPhone escolhe LPCM 48 kHz estéreo para a música no fluxo 100 (bancada, 11/10),
     * então não se perde qualidade. A ponte decodifica o Opus ([CarPlayOpusDecoder]).
     */
    DIPLAY(opus = true, losslessMainHigh = false),

    /**
     * Opcional, fora do padrão desde 11/10: sem Opus e com LPCM 48 kHz estéreo também
     * no fluxo 102. Era o padrão do cabo até o C10 mostrar sessões sem nenhum fluxo de
     * áudio; voltou a ser o anúncio do DiPlay para não divergir dele.
     */
    WIRED_LOSSLESS(opus = false, losslessMainHigh = true),
}

/** Immutable accessory configuration consumed by the AirPlay session server. */
data class AirPlayConfig(
    val deviceName: String,
    val deviceId: String,
    val btMac: String,
    val sourceVersion: String,
    val main: AirPlayDisplayConfig,
    val cluster: AirPlayDisplayConfig? = null,
    /** O vídeo da segunda tela vai para o painel do motorista ([com.leaplink.app.cluster.panel.PanelMapController]). */
    val clusterRender: Boolean = false,
    val rightHandDrive: Boolean = false,
    val port: Int = 7000,
    val entertainmentSampleRate: Int = 48000,
    val hevc: Boolean = false,
    val disableAudioOutput: Boolean = false,
    val microphone: Boolean = false,
    val microphoneOpus: Boolean = true,
    val opusOutputSupported: Boolean = true,
    val manufacturer: String = "LeapLink",
    val model: String = "LeapLink",
    val oemLabel: String = "LeapLink",
    val icons: List<AirPlayIcon> = emptyList(),
    /** iOS 27 video in car (see video in car); video plays only while [VideoInCar.allowed]. */
    val videoInCar: Boolean = false,
    /**
     * CarPlay's main buffered audio (see buffered audio): apps that support it send music
     * ahead of time over TCP, so short Wi-Fi gaps do not interrupt it.
     */
    val mainBufferedAudio: Boolean = false,
    /** Ver [AirPlayAudioProfile]; o padrão é o anúncio do DiPlay. */
    val audioProfile: AirPlayAudioProfile = AirPlayAudioProfile.DIPLAY,
    /**
     * Rotas de mídia (música) do cabo: LPCM 44,1 kHz estéreo, a taxa nativa das
     * músicas do iPhone, sem reamostragem. Pedido do dono em 16/10/2026: cabo
     * sem perda, sem fio em AAC-LC. Falso no sem fio, que fica com o AAC-LC do 102.
     */
    val wiredMediaLpcm44k: Boolean = false,
    /**
     * Experimental, só com [wiredMediaLpcm44k]: anuncia também ALAC 44,1 kHz/16 bits
     * estéreo nas rotas de mídia. Decodificado pelo `libleaplink_alac` embutido; quem
     * monta o config só liga se a biblioteca carregou.
     */
    val alacMedia: Boolean = false,
    /**
     * Experimental: o fluxo da navegação (101/default) anuncia só Opus 24 e 48 kHz
     * (`0x60000000`), sem o 16 kHz (`0x10000000`), além do LPCM. O iPhone já mandou
     * Opus 24 kHz para a Siri; 48 kHz na navegação não foi visto ainda.
     */
    val navigationOpusHigh: Boolean = false,
)

/** The offer, SETUP and controls must all honor the user's audio-output setting. */
internal val AirPlayConfig.bufferedAudioOutputEnabled: Boolean
    get() = mainBufferedAudio && !disableAudioOutput
