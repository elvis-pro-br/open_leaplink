package com.leaplink.app.transport.usb.carplay

/**
 * Codec NTB32 mínimo, para o iPhone que manda blocos de 32 bits.
 *
 * No C10 em 15/10 (iPhone16,2, iOS 27.0.1) o bulk IN do NCM trouxe
 * `6e636d78 1000 0000 30010000 10000000`: assinatura "ncmx", cabeçalho de 16
 * bytes, bloco de 304, NDP no byte 16 — o layout NTH32 do CDC NCM, mas com "ncmx"
 * no lugar do "ncmh" da especificação. O link nunca negociou o formato, e o
 * [Ntb16Codec] descartava tudo, inclusive a conexão do iPhone ao AirPlay.
 *
 * Layout (little-endian, como o NTB16):
 * - NTH32 (16): assinatura u32, wHeaderLength u16 (=16), wSequence u16,
 *   dwBlockLength u32, dwNdpIndex u32.
 * - NDP32 (16 + 8·n): assinatura u32, wLength u16, reservado u16,
 *   dwNextNdpIndex u32, reservado u32, e pares (dwDatagramIndex, dwDatagramLength)
 *   terminados por um par zerado.
 *
 * Como as assinaturas do iPhone fogem da especificação, quem envia repete as que
 * recebeu ([Format]); a validação na entrada olha só o prefixo "ncm".
 */
object Ntb32Codec {
    /** "ncmh", da especificação. */
    const val NTH32_SIG = 0x686D636E
    /** "ncmx", o que o iOS 27 mandou. */
    const val NTH32_SIG_APPLE = 0x786D636E
    /** "ncm0", NDP32 sem CRC da especificação. */
    const val NDP32_SIG = 0x306D636E

    const val NTH_LENGTH = 16
    private const val NDP_LENGTH = 32
    /** Onde o quadro começa no bloco: quem monta no lugar ([encodeHeader]) escreve aqui. */
    const val DATAGRAM_INDEX = NTH_LENGTH + NDP_LENGTH
    private const val USB_PACKET_SIZE = 512

    /** As assinaturas que o iPhone usou, para responder no mesmo dialeto. */
    data class Format(val nthSignature: Int, val ndpSignature: Int)

    fun isNth32Signature(value: Int): Boolean = value == NTH32_SIG || value == NTH32_SIG_APPLE

    /** As assinaturas de um bloco NTB32 válido em [offset], ou `null`. */
    fun formatOf(block: ByteArray, offset: Int, length: Int): Format? {
        if (length < DATAGRAM_INDEX) return null
        val nth = readU32(block, offset)
        if (!isNth32Signature(nth)) return null
        val ndpIndex = readU32(block, offset + 12)
        if (ndpIndex < NTH_LENGTH || ndpIndex + 16 > length) return null
        return Format(nth, readU32(block, offset + ndpIndex))
    }

    fun build(frame: ByteArray, sequence: Int, format: Format): ByteArray {
        require(frame.isNotEmpty()) { "o quadro não pode ser vazio" }
        require(sequence in 0..0xFFFF) { "a sequência tem de caber em u16" }
        val block = ByteArray(DATAGRAM_INDEX + frame.size)
        encodeHeader(block, frame.size, sequence, format)
        frame.copyInto(block, DATAGRAM_INDEX)
        return if (block.size % USB_PACKET_SIZE == 0) block + byteArrayOf(0) else block
    }

    /** Como [Ntb16Codec.encodeHeader], no formato NTB32 do iPhone. Sem o pad final. */
    fun encodeHeader(block: ByteArray, frameLength: Int, sequence: Int, format: Format): Int {
        require(frameLength > 0) { "o quadro não pode ser vazio" }
        require(sequence in 0..0xFFFF) { "a sequência tem de caber em u16" }
        val blockLength = DATAGRAM_INDEX + frameLength
        require(block.size >= blockLength) { "o bloco não cabe no buffer" }
        putU32(block, 0, format.nthSignature)
        putU16(block, 4, NTH_LENGTH)
        putU16(block, 6, sequence)
        putU32(block, 8, blockLength)
        putU32(block, 12, NTH_LENGTH)

        putU32(block, 16, format.ndpSignature)
        putU16(block, 20, NDP_LENGTH)
        putU16(block, 22, 0)
        putU32(block, 24, 0)
        putU32(block, 28, 0)
        putU32(block, 32, DATAGRAM_INDEX)
        putU32(block, 36, frameLength)
        // 40..47: par zerado que termina a tabela (o buffer pode ser reaproveitado: zera).
        java.util.Arrays.fill(block, 40, 48, 0)
        return blockLength
    }

    /** Os quadros Ethernet de um bloco NTB32 em [offset]. Tolerante, como o NTB16. */
    fun parse(block: ByteArray, offset: Int, length: Int): List<ByteArray> {
        val datagrams = ArrayList<ByteArray>(1)
        forEachDatagram(block, offset, length) { source, start, size ->
            datagrams.add(source.copyOfRange(start, start + size))
        }
        return datagrams
    }

    /** Visita os quadros sem copiá-los, como [Ntb16Codec.forEachDatagram]. */
    fun forEachDatagram(block: ByteArray, offset: Int, length: Int, visit: (ByteArray, Int, Int) -> Unit): Int {
        require(offset >= 0 && length >= 0 && offset <= block.size - length) {
            "a faixa NTB32 está fora do buffer de origem"
        }
        val end = offset + length
        if (length < NTH_LENGTH || !isNth32Signature(readU32(block, offset))) return 0
        var visited = 0
        var ndpOffset = offset + readU32(block, offset + 12)
        var hops = 0
        val maxHops = maxOf(1, length / 16)
        while (ndpOffset != offset && hops < maxHops) {
            if (ndpOffset < offset + NTH_LENGTH || ndpOffset + 16 > end) break
            // Só o prefixo "ncm": o dialeto do iPhone não segue a especificação.
            if (readU32(block, ndpOffset) and 0x00FFFFFF != NDP32_SIG and 0x00FFFFFF) break
            val ndpLength = readU16(block, ndpOffset + 4)
            val nextNdp = readU32(block, ndpOffset + 8)
            var entry = ndpOffset + 16
            val ndpEnd = minOf(ndpOffset + ndpLength, end)
            while (entry + 8 <= ndpEnd) {
                val datagramIndex = readU32(block, entry)
                val datagramLength = readU32(block, entry + 4)
                if (datagramIndex == 0 || datagramLength == 0) break
                val datagramStart = offset + datagramIndex
                val datagramEnd = datagramStart + datagramLength
                if (datagramIndex > 0 && datagramLength > 0 && datagramStart <= end && datagramEnd in datagramStart..end) {
                    visit(block, datagramStart, datagramLength)
                    visited++
                }
                entry += 8
            }
            ndpOffset = offset + nextNdp
            hops++
        }
        return visited
    }

    private fun putU16(target: ByteArray, offset: Int, value: Int) {
        target[offset] = value.toByte()
        target[offset + 1] = (value ushr 8).toByte()
    }

    private fun putU32(target: ByteArray, offset: Int, value: Int) {
        putU16(target, offset, value)
        putU16(target, offset + 2, value ushr 16)
    }

    internal fun readU16(source: ByteArray, offset: Int): Int =
        (source[offset].toInt() and 0xFF) or ((source[offset + 1].toInt() and 0xFF) shl 8)

    internal fun readU32(source: ByteArray, offset: Int): Int =
        readU16(source, offset) or (readU16(source, offset + 2) shl 16)
}
