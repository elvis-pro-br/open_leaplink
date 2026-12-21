// Portado do núcleo shared do DiPlay/xcertplay (GPL-3.0).
// Origem: media/MediaCodecSupport.kt (só os conversores de byte); ver docs/PORTING-CARPLAY.md.
package com.leaplink.app.transport.usb.carplay.airplay

import java.io.ByteArrayOutputStream

/**
 * Os conversores de byte entre o que o CarPlay manda e o que o Android espera.
 *
 * Três traduções que **não** são opcionais, e cada uma falharia de um jeito difícil
 * de diagnosticar no carro:
 *
 * 1. **avcC/hvcC → Annex B.** O CarPlay manda a configuração de codec como registro
 *    ISO-BMFF; o `MediaCodec` quer os NAL com start code em `csd-0`. Passar o avcC
 *    cru não dá erro: dá tela preta com o decoder "configurado".
 * 2. **AAC por RTP → quadro AAC.** O caminho de áudio que **roda** no DiPlay
 *    (`AndroidMediaSink.handle`) entrega o payload RTP inteiro como quadro AAC cru;
 *    o `aacAccessUnit` RFC 3640 do upstream é código morto. Então o payload é
 *    tratado como quadro cru, e só perde um cabeçalho de AU quando a forma RFC 3640
 *    fecha **exatamente** — ver [aacAccessUnit].
 * 3. **NAL com prefixo de tamanho → Annex B** nos quadros de vídeo (isso o
 *    [ScreenStream] já faz no lugar, em `ScreenCodec`).
 *
 * 4. **Acesso aleatório por codec** ([isRandomAccess]): um CRA do H.265 é ponto de
 *    entrada tanto quanto o IDR, e a detecção genérica de IDR o ignorava.
 *
 * Mantido sem tipos do Android, para ser testável na JVM. ADTS e Opus ficaram fora:
 * o `AacDecoder` recebe `csd-0`, e o Opus não é anunciado no cabo.
 */
internal object CarPlayCodecRecords {
    private val START_CODE = byteArrayOf(0x00, 0x00, 0x00, 0x01)

    /** Separa um AVCDecoderConfigurationRecord no primeiro SPS e no primeiro PPS. */
    fun avcParameterSets(codecData: ByteArray): Pair<ByteArray, ByteArray> {
        if (codecData.size < 7) return empty()
        var cursor = 6
        val sps = readParameterSets(codecData, cursor, codecData[5].toInt() and 0x1f)
        cursor += sps.sumOf { it.size + 2 }
        if (cursor >= codecData.size) return empty()
        val pps = readParameterSets(codecData, cursor + 1, codecData[cursor].toInt() and 0xff)
        return (sps.firstOrNull() ?: ByteArray(0)) to (pps.firstOrNull() ?: ByteArray(0))
    }

    /** SPS e PPS do avcC já com start code, prontos para `csd-0`. Vazio se inválido. */
    fun avcCodecSpecificData(codecData: ByteArray): ByteArray {
        val (sps, pps) = avcParameterSets(codecData)
        if (sps.isEmpty()) return ByteArray(0)
        val output = ByteArrayOutputStream()
        output.write(START_CODE)
        output.write(sps)
        if (pps.isNotEmpty()) {
            output.write(START_CODE)
            output.write(pps)
        }
        return output.toByteArray()
    }

    /** Converte um HEVCDecoderConfigurationRecord (hvcC) em VPS/SPS/PPS Annex B. */
    fun hevcCodecSpecificData(codecData: ByteArray): ByteArray {
        if (codecData.size < HEVC_FIXED_RECORD_SIZE || codecData[0].toInt() != 1) return ByteArray(0)
        var cursor = HEVC_ARRAY_COUNT_OFFSET
        val arrayCount = codecData[cursor++].toInt() and 0xff
        val output = ByteArrayOutputStream()
        repeat(arrayCount) {
            if (cursor >= codecData.size) return ByteArray(0)
            cursor += 1 // array_completeness, reservado e nal_unit_type
            if (cursor + 2 > codecData.size) return ByteArray(0)
            val nalUnitCount = readU16Be(codecData, cursor)
            cursor += 2
            repeat(nalUnitCount) {
                if (cursor + 2 > codecData.size) return ByteArray(0)
                val nalUnitLength = readU16Be(codecData, cursor)
                cursor += 2
                if (cursor + nalUnitLength > codecData.size) return ByteArray(0)
                output.write(START_CODE)
                output.write(codecData, cursor, nalUnitLength)
                cursor += nalUnitLength
            }
        }
        return output.toByteArray()
    }

    /** A configuração pronta para `csd-0`, qualquer que seja o codec. */
    fun codecSpecificData(codec: VideoCodec, codecData: ByteArray): ByteArray =
        if (codec == VideoCodec.H265) hevcCodecSpecificData(codecData)
        else avcCodecSpecificData(codecData)

    /**
     * O quadro AAC de um payload RTP do CarPlay, ou vazio se não houver quadro
     * utilizável.
     *
     * O payload real é o quadro cru (ver o KDoc do objeto). A forma RFC 3640 com um
     * único cabeçalho de AU de 16 bits é aceita **só** quando o tamanho declarado
     * fecha exatamente com o que chegou — aí o cabeçalho sai. Se o tamanho
     * declarado passa do que chegou, é um AU truncado e vira vazio: entregá-lo ao
     * decoder seria ruído. Qualquer outra forma é quadro cru e passa inteira.
     *
     * A ambiguidade é desprezível: um quadro AAC-LC cru que comece com `00 10` e
     * cujos 13 bits seguintes sejam exatamente o tamanho restante não ocorre na
     * prática — e mesmo esse caso perderia só 4 bytes de um quadro.
     */
    fun aacAccessUnit(rtpPayload: ByteArray): ByteArray {
        if (rtpPayload.isEmpty()) return ByteArray(0)
        if (rtpPayload.size >= RFC3640_SINGLE_HEADER_BYTES &&
            readU16Be(rtpPayload, 0) == RFC3640_SINGLE_HEADER_BITS
        ) {
            val declared = (readU16Be(rtpPayload, 2) shr 3) and 0x1fff
            val available = rtpPayload.size - RFC3640_SINGLE_HEADER_BYTES
            if (declared == available && declared > 0) {
                return rtpPayload.copyOfRange(RFC3640_SINGLE_HEADER_BYTES, rtpPayload.size)
            }
            if (declared > available) return ByteArray(0)
        }
        return rtpPayload
    }

    /**
     * O quadro é ponto de entrada (o decoder pode começar nele)?
     *
     * Por codec, e não "qualquer IDR de qualquer codec": o byte de NAL do H.264 e o
     * do H.265 têm layouts diferentes, e ler os dois ao mesmo tempo confunde tipos.
     * - H.264: IDR (5).
     * - H.265: BLA (16..18), IDR (19, 20) e CRA (21) — os IRAP. O CRA é o ponto de
     *   entrada comum de encoders de baixa latência; sem ele a recuperação esperaria
     *   um IDR que pode demorar.
     */
    /**
     * Os tipos de NAL de um quadro Annex B, na ordem (no máximo [limit]). Só para o
     * log: no carro em 15/10 o cabo depois do sem fio nunca teve ponto de entrada, e
     * não dava para saber se o iPhone mandava IDR, só quadros P ou recuperação
     * gradual (SEI de recovery point sem IDR).
     */
    fun nalTypes(codec: VideoCodec, annexB: ByteArray, limit: Int = 16, size: Int = annexB.size): List<Int> {
        val types = ArrayList<Int>(4)
        var index = 0
        while (index + 3 < size && types.size < limit) {
            if (annexB[index] == 0.toByte() && annexB[index + 1] == 0.toByte()) {
                val header = when {
                    annexB[index + 2] == 1.toByte() -> index + 3
                    annexB[index + 2] == 0.toByte() && index + 4 < size && annexB[index + 3] == 1.toByte() -> index + 4
                    else -> -1
                }
                if (header in 0 until size) {
                    val byte = annexB[header].toInt() and 0xff
                    types += when (codec) {
                        VideoCodec.H264 -> byte and 0x1f
                        VideoCodec.H265 -> (byte ushr 1) and 0x3f
                    }
                    index = header + 1
                    continue
                }
            }
            index++
        }
        return types
    }

    fun isRandomAccess(codec: VideoCodec, annexB: ByteArray, size: Int = annexB.size): Boolean {
        var index = 0
        while (index + 3 < size) {
            if (annexB[index] == 0.toByte() && annexB[index + 1] == 0.toByte()) {
                val header = when {
                    annexB[index + 2] == 1.toByte() -> index + 3
                    annexB[index + 2] == 0.toByte() && index + 4 < size && annexB[index + 3] == 1.toByte() -> index + 4
                    else -> -1
                }
                if (header in 0 until size) {
                    val byte = annexB[header].toInt() and 0xff
                    val randomAccess = when (codec) {
                        VideoCodec.H264 -> (byte and 0x1f) == H264_IDR
                        VideoCodec.H265 -> ((byte ushr 1) and 0x3f) in H265_IRAP
                    }
                    if (randomAccess) return true
                    index = header + 1
                    continue
                }
            }
            index++
        }
        return false
    }

    private const val RFC3640_SINGLE_HEADER_BITS = 16
    private const val RFC3640_SINGLE_HEADER_BYTES = 4
    private const val H264_IDR = 5
    private val H265_IRAP = 16..21

    private fun empty(): Pair<ByteArray, ByteArray> = ByteArray(0) to ByteArray(0)

    private fun readParameterSets(source: ByteArray, offset: Int, count: Int): List<ByteArray> {
        val sets = ArrayList<ByteArray>(count)
        var cursor = offset
        var index = 0
        while (index < count && cursor + 2 <= source.size) {
            index++
            val length = readU16Be(source, cursor)
            cursor += 2
            if (cursor + length > source.size) break
            sets.add(source.copyOfRange(cursor, cursor + length))
            cursor += length
        }
        return sets
    }

    private fun readU16Be(source: ByteArray, offset: Int): Int =
        ((source[offset].toInt() and 0xff) shl 8) or (source[offset + 1].toInt() and 0xff)

    private const val HEVC_FIXED_RECORD_SIZE = 23
    private const val HEVC_ARRAY_COUNT_OFFSET = 22
}
