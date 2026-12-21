package com.leaplink.app.transport.usb.carplay

/**
 * Codec NTB16 mínimo do link de dados NCM do iPhone.
 *
 * O NCM não manda quadro Ethernet solto no endpoint bulk: ele empacota os
 * quadros em **blocos de transferência** (NTB). Este codec implementa só o
 * formato de 16 bits que o iPhone usa — um cabeçalho NTH16, uma tabela NDP16
 * com um datagrama, e o byte de pad. Não há NTB32, alinhamento, CRC nem plano
 * de controle do NCM aqui.
 *
 * ## Dois detalhes que não parecem importar e importam
 *
 * 1. **Tudo aqui é little-endian**, ao contrário do resto do CarPlay (USBMUX,
 *    lockdown e Ethernet são big-endian). Trocar a ordem num campo só faz o
 *    iPhone descartar o bloco em silêncio.
 * 2. **O byte de pad.** Uma transferência USB que termina exatamente num
 *    múltiplo de 512 é lida como "pacote curto" pelo outro lado, e o bloco se
 *    perde. [build] acrescenta um byte quando cai nesse limite. É uma linha, e
 *    sem ela a falha aparece como quadro que desaparece de vez em quando.
 *
 * [parse] é **tolerante de propósito**: lixo no cabo devolve lista vazia em vez
 * de lançar, e entrada malformada é pulada. O NCM carrega tráfego de rede, onde
 * um pacote estragado é normal e não pode derrubar o link. Há uma guarda de
 * saltos para um ponteiro NDP malformado não ciclar para sempre.
 *
 * Portado byte a byte do xcertplay (`transport/Ntb16Codec.kt`, GPL-3.0).
 */
object Ntb16Codec {

    const val NTH16_SIG = 0x484D434E
    const val NDP16_SIG = 0x304D434E

    private const val NTH_LENGTH = 12
    private const val NDP_LENGTH = 16
    /** Onde o quadro começa no bloco: quem monta no lugar ([encodeHeader]) escreve aqui. */
    const val DATAGRAM_INDEX = 28
    private const val USB_PACKET_SIZE = 512

    /** Empacota um quadro Ethernet num bloco NTB16, com o pad quando preciso. */
    fun build(frame: ByteArray, sequence: Int): ByteArray {
        require(frame.isNotEmpty()) { "o quadro não pode ser vazio" }
        require(frame.size <= MAX_DATAGRAM_BYTES) { "o quadro passa do campo de comprimento" }
        require(sequence in 0..0xFFFF) { "a sequência tem de caber em u16" }

        val block = ByteArray(DATAGRAM_INDEX + frame.size)
        encodeHeader(block, frame.size, sequence)
        frame.copyInto(block, DATAGRAM_INDEX)
        // Ver o detalhe 2 no KDoc: múltiplo exato de 512 viraria pacote curto.
        return if (block.size % USB_PACKET_SIZE == 0) block + byteArrayOf(0) else block
    }

    /**
     * Escreve o cabeçalho NTH16 + NDP16 de um bloco com um quadro de [frameLength] bytes no
     * começo de [block]; o quadro vai em [DATAGRAM_INDEX]. Devolve o comprimento do bloco, **sem**
     * o pad do detalhe 2 (quem envia acrescenta). Sem alocar: é o caminho de cada pacote enviado.
     */
    fun encodeHeader(block: ByteArray, frameLength: Int, sequence: Int): Int {
        require(frameLength > 0) { "o quadro não pode ser vazio" }
        require(frameLength <= MAX_DATAGRAM_BYTES) { "o quadro passa do campo de comprimento" }
        require(sequence in 0..0xFFFF) { "a sequência tem de caber em u16" }
        val blockLength = DATAGRAM_INDEX + frameLength
        require(block.size >= blockLength) { "o bloco não cabe no buffer" }
        putU32(block, 0, NTH16_SIG)
        putU16(block, 4, NTH_LENGTH)
        putU16(block, 6, sequence)
        putU16(block, 8, blockLength)
        putU16(block, 10, NTH_LENGTH)

        putU32(block, 12, NDP16_SIG)
        putU16(block, 16, NDP_LENGTH)
        putU16(block, 18, 0)
        putU16(block, 20, DATAGRAM_INDEX)
        putU16(block, 22, frameLength)
        putU16(block, 24, 0)
        putU16(block, 26, 0)
        return blockLength
    }

    /** Os quadros Ethernet carregados por um bloco NTB16. */
    fun parse(block: ByteArray): List<ByteArray> = parse(block, 0, block.size)

    /** Interpreta um bloco a partir de [offset], sem copiar o buffer que o contém. */
    fun parse(block: ByteArray, offset: Int, length: Int): List<ByteArray> {
        val datagrams = ArrayList<ByteArray>(1)
        forEachDatagram(block, offset, length) { source, start, size ->
            datagrams.add(source.copyOfRange(start, start + size))
        }
        return datagrams
    }

    /**
     * Visita os quadros do bloco **sem copiá-los**: ([block], início, tamanho), válidos só durante
     * a chamada. Mesmas regras de tolerância de [parse]. Devolve quantos visitou.
     */
    fun forEachDatagram(block: ByteArray, offset: Int, length: Int, visit: (ByteArray, Int, Int) -> Unit): Int {
        require(offset >= 0 && length >= 0 && offset <= block.size - length) {
            "a faixa NTB16 está fora do buffer de origem"
        }
        val end = offset + length
        if (length < NTH_LENGTH || readU32(block, offset) != NTH16_SIG) return 0
        var visited = 0
        var ndpOffset = offset + readU16(block, offset + 10)
        var hops = 0
        val maxHops = maxOf(1, length / 4)
        while (ndpOffset != 0 && hops < maxHops) {
            if (ndpOffset < offset || ndpOffset + 12 > end) break
            if (readU32(block, ndpOffset) and 0x00FFFFFF != NDP16_SIG and 0x00FFFFFF) break
            val ndpLength = readU16(block, ndpOffset + 4)
            val nextNdp = readU16(block, ndpOffset + 6)
            var entry = ndpOffset + 8
            val ndpEnd = minOf(ndpOffset + ndpLength, end)
            while (entry + 4 <= ndpEnd) {
                val datagramIndex = readU16(block, entry)
                val datagramLength = readU16(block, entry + 2)
                if (datagramIndex == 0 || datagramLength == 0) break
                val datagramStart = offset + datagramIndex
                val datagramEnd = datagramStart + datagramLength
                if (datagramStart >= offset && datagramStart <= end && datagramEnd <= end) {
                    visit(block, datagramStart, datagramLength)
                    visited++
                }
                entry += 4
            }
            ndpOffset = if (nextNdp == 0) 0 else offset + nextNdp
            hops++
        }
        return visited
    }

    // Little-endian — ver o detalhe 1 no KDoc.
    private fun putU16(target: ByteArray, offset: Int, value: Int) {
        target[offset] = value.toByte()
        target[offset + 1] = (value ushr 8).toByte()
    }

    private fun putU32(target: ByteArray, offset: Int, value: Int) {
        target[offset] = value.toByte()
        target[offset + 1] = (value ushr 8).toByte()
        target[offset + 2] = (value ushr 16).toByte()
        target[offset + 3] = (value ushr 24).toByte()
    }

    private fun readU16(source: ByteArray, offset: Int): Int =
        (source[offset].toInt() and 0xFF) or ((source[offset + 1].toInt() and 0xFF) shl 8)

    private fun readU32(source: ByteArray, offset: Int): Int =
        (source[offset].toInt() and 0xFF) or
            ((source[offset + 1].toInt() and 0xFF) shl 8) or
            ((source[offset + 2].toInt() and 0xFF) shl 16) or
            ((source[offset + 3].toInt() and 0xFF) shl 24)

    private const val MAX_DATAGRAM_BYTES = 0xFFFF - DATAGRAM_INDEX
}
