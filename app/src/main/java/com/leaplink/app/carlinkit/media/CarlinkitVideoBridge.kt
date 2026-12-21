package com.leaplink.app.carlinkit.media

import android.view.Surface
import com.leaplink.app.diagnostics.OalLog
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * O cabeçalho de 20 bytes que o dongle põe antes de cada quadro de vídeo.
 *
 * Layout little-endian (lido do carlink_native, conferido contra o AutoKit):
 * largura, altura, estado do codificador, PTS em ms, reservado. No estado,
 * o bit 0 diz "fora da tela" e os bits 2–3 o codificador (0 = H.265,
 * 1 = H.264, 2 = MJPEG) — valores que o toque do Android Auto devolve ao
 * firmware.
 */
data class CarlinkitVideoHeader(
    val width: Int,
    val height: Int,
    val offScreen: Int,
    /** Codificador no código que o toque do AA usa: 1 = H.264, 2 = H.265, 4 = MJPEG. */
    val encoderType: Int,
    val ptsMs: Int,
) {
    companion object {
        const val SIZE = 20

        fun parse(payload: ByteArray, length: Int): CarlinkitVideoHeader? {
            if (length < SIZE || payload.size < SIZE) return null
            val b = ByteBuffer.wrap(payload, 0, SIZE).order(ByteOrder.LITTLE_ENDIAN)
            val width = b.int
            val height = b.int
            val state = b.int
            val pts = b.int
            val encoder = when ((state shr 2) and 3) {
                1 -> 1
                2 -> 4
                else -> 2
            }
            return CarlinkitVideoHeader(width, height, state and 1, encoder, pts)
        }
    }
}

/**
 * Leva o vídeo do dongle ao decoder próprio do pacote ([CarlinkitH264Renderer],
 * porta do decoder do carlink_native). O que fica aqui é só tirar o cabeçalho
 * de 20 bytes; o resto é do decoder.
 *
 * O pedido de quadro-chave volta ao dongle por [requestKeyframe] (comando
 * `FRAME`), quando o decoder perde um quadro ou recria o codec.
 */
class CarlinkitVideoBridge(
    private val requestKeyframe: () -> Unit = {},
) {
    private val renderer = CarlinkitH264Renderer(
        onKeyframeNeeded = { requestKeyframe() },
        log = { OalLog.i(TAG, it) },
    )

    @Volatile var lastHeader: CarlinkitVideoHeader? = null
        private set

    private var frames = 0L

    /** Android Auto: o decoder não desenha a tela de abertura do celular. */
    var androidAuto: Boolean
        get() = renderer.androidAutoMode
        set(value) {
            renderer.androidAutoMode = value
        }

    @Suppress("UNUSED_PARAMETER")
    fun attach(surface: Surface, width: Int, height: Int) = renderer.attachSurface(surface)

    fun detach() = renderer.detachSurface()

    /** Um quadro de vídeo do dongle (cabeçalho de 20 bytes + H.264 Annex B). Na thread do USB. */
    fun onVideo(payload: ByteArray, length: Int) {
        val header = CarlinkitVideoHeader.parse(payload, length) ?: return
        lastHeader = header
        if (length <= CarlinkitVideoHeader.SIZE) return
        if (++frames == 1L) {
            OalLog.i(TAG, "primeiro quadro: ${header.width}x${header.height} encoder=${header.encoderType} " +
                "nal=${CarlinkitH264Renderer.nalType(payload, CarlinkitVideoHeader.SIZE, length - CarlinkitVideoHeader.SIZE)} " +
                "bytes=${length - CarlinkitVideoHeader.SIZE}")
        }
        renderer.feed(payload, CarlinkitVideoHeader.SIZE, length - CarlinkitVideoHeader.SIZE, header.width, header.height)
    }

    /** O celular trocou ou saiu: o próximo quadro monta um codec novo. */
    fun reset() {
        frames = 0
        lastHeader = null
        renderer.stopStream()
    }

    fun release() {
        frames = 0
        lastHeader = null
        renderer.release()
    }

    companion object {
        private const val TAG = "CarlinkitVideo"
    }
}
