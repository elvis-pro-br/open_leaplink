package com.leaplink.app.transport.usb.carplay

/**
 * Enquadramento Ethernet II (sem tag) em volta de payload IPv6 — a forma que os
 * datagramas do NCM carregam.
 *
 * O caminho de dados do NCM move **quadros Ethernet crus**. Este codec é a
 * costura por onde a camada de rede do Android troca pacotes IPv6 com o
 * celular; ele não cria nem possui interface de rede.
 *
 * Diferente do [Ntb16Codec], tudo aqui é **big-endian** (ordem de rede).
 *
 * ## Por que [addNeighborAdvertisementTargetMac] existe
 *
 * Esta é a correção menos óbvia do arquivo, e sem ela o link IP sobe e não
 * passa tráfego. Uma interface TUN do Android **não tem endereço de camada 2**
 * — ela é ponto a ponto, sem Ethernet. Então, quando o Android responde a uma
 * descoberta de vizinho (Neighbor Solicitation) do iPhone, ele emite um
 * Neighbor Advertisement **sem** a opção *Target Link-Layer Address*.
 *
 * Do outro lado há uma Ethernet de verdade, e o iPhone precisa daquela opção
 * para saber em qual MAC falar. Sem ela, ele nunca resolve o vizinho, e o
 * sintoma é um link que aparenta estar de pé com zero pacote útil atravessando.
 *
 * A função insere a opção (ou corrige a existente) e **refaz** o comprimento do
 * payload IPv6 e o checksum ICMPv6 — mexer num sem o outro faz o pacote ser
 * descartado silenciosamente.
 *
 * Portado byte a byte do xcertplay (`transport/EthernetIpv6Codec.kt`, GPL-3.0).
 */
object EthernetIpv6Codec {

    const val ETHERTYPE_IPV6 = 0x86DD
    const val MAC_BYTES = 6

    private const val HEADER_BYTES = 14

    data class Ipv6Frame(
        val sourceMac: ByteArray,
        val destinationMac: ByteArray,
        val ipv6: ByteArray,
    )

    data class Ipv6FrameView(
        val sourceMac: ByteArray,
        val payloadOffset: Int,
        val payloadLength: Int,
    )

    /** `null` para quadro com tag, não-IPv6 ou truncado. */
    fun parseIpv6(frame: ByteArray): Ipv6Frame? {
        if (frame.size < HEADER_BYTES || readU16(frame, 12) != ETHERTYPE_IPV6) return null
        return Ipv6Frame(
            sourceMac = frame.copyOfRange(6, 12),
            destinationMac = frame.copyOfRange(0, 6),
            ipv6 = frame.copyOfRange(HEADER_BYTES, frame.size),
        )
    }

    /** Visão sem cópia do payload, para quem consegue consumi-lo no lugar. */
    fun parseIpv6View(frame: ByteArray): Ipv6FrameView? {
        if (frame.size <= HEADER_BYTES || readU16(frame, 12) != ETHERTYPE_IPV6) return null
        return Ipv6FrameView(
            sourceMac = frame.copyOfRange(6, 12),
            payloadOffset = HEADER_BYTES,
            payloadLength = frame.size - HEADER_BYTES,
        )
    }

    fun build(sourceMac: ByteArray, destinationMac: ByteArray, ipv6: ByteArray): ByteArray {
        require(sourceMac.size == MAC_BYTES) { "sourceMac tem de ter $MAC_BYTES bytes" }
        require(destinationMac.size == MAC_BYTES) { "destinationMac tem de ter $MAC_BYTES bytes" }
        require(ipv6.isNotEmpty()) { "o payload IPv6 não pode ser vazio" }

        val frame = ByteArray(HEADER_BYTES + ipv6.size)
        destinationMac.copyInto(frame, 0)
        sourceMac.copyInto(frame, 6)
        putU16(frame, 12, ETHERTYPE_IPV6)
        ipv6.copyInto(frame, HEADER_BYTES)
        return frame
    }

    /** Mapeia um destino multicast IPv6 para o MAC `33:33:xx:xx:xx:xx`. */
    fun multicastDestinationMac(ipv6: ByteArray): ByteArray? {
        if (ipv6.size < IPV6_HEADER_BYTES || (ipv6[0].toInt() ushr 4 and 0x0F) != 6) return null
        if ((ipv6[IPV6_DESTINATION_OFFSET].toInt() and 0xFF) != 0xFF) return null
        return byteArrayOf(
            0x33,
            0x33,
            ipv6[IPV6_DESTINATION_OFFSET + 12],
            ipv6[IPV6_DESTINATION_OFFSET + 13],
            ipv6[IPV6_DESTINATION_OFFSET + 14],
            ipv6[IPV6_DESTINATION_OFFSET + 15],
        )
    }

    /**
     * Acrescenta ao Neighbor Advertisement a opção *Target Link-Layer Address*
     * que o par Ethernet exige, e refaz comprimento e checksum.
     *
     * Ver "por que isto existe" no KDoc do objeto. Entrada que não é um NA
     * IPv6/ICMPv6 válido volta **inalterada** — a função não é um validador.
     */
    fun addNeighborAdvertisementTargetMac(ipv6: ByteArray, hostMac: ByteArray): ByteArray {
        require(hostMac.size == MAC_BYTES) { "hostMac tem de ter $MAC_BYTES bytes" }
        if (ipv6.size < ICMPV6_NA_MIN_BYTES || (ipv6[0].toInt() ushr 4 and 0x0F) != 6) return ipv6
        if ((ipv6[IPV6_NEXT_HEADER_OFFSET].toInt() and 0xFF) != ICMPV6_NEXT_HEADER ||
            (ipv6[IPV6_HEADER_BYTES].toInt() and 0xFF) != ICMPV6_NEIGHBOR_ADVERTISEMENT
        ) {
            return ipv6
        }

        val payloadBytes = readU16(ipv6, IPV6_PAYLOAD_LENGTH_OFFSET)
        if (payloadBytes < ICMPV6_NA_BYTES ||
            IPV6_HEADER_BYTES + payloadBytes > ipv6.size
        ) {
            return ipv6
        }
        var optionOffset = IPV6_HEADER_BYTES + ICMPV6_NA_BYTES
        val payloadEnd = IPV6_HEADER_BYTES + payloadBytes
        while (optionOffset + 2 <= payloadEnd) {
            val optionBytes = (ipv6[optionOffset + 1].toInt() and 0xFF) * 8
            if (optionBytes == 0 || optionOffset + optionBytes > payloadEnd) break
            if ((ipv6[optionOffset].toInt() and 0xFF) == ICMPV6_TARGET_LINK_LAYER_OPTION &&
                optionBytes >= 8
            ) {
                // Já existe a opção: só corrige o MAC e o checksum.
                return ipv6.copyOf().also { result ->
                    hostMac.copyInto(result, optionOffset + 2)
                    writeIcmpv6Checksum(result)
                }
            }
            optionOffset += optionBytes
        }

        val result = ipv6.copyOf(payloadEnd + 8)
        result[IPV6_PAYLOAD_LENGTH_OFFSET] = ((payloadBytes + 8) ushr 8).toByte()
        result[IPV6_PAYLOAD_LENGTH_OFFSET + 1] = (payloadBytes + 8).toByte()
        result[payloadEnd] = ICMPV6_TARGET_LINK_LAYER_OPTION.toByte()
        result[payloadEnd + 1] = 1
        hostMac.copyInto(result, payloadEnd + 2)
        writeIcmpv6Checksum(result)
        return result
    }

    /**
     * Recalcula o checksum ICMPv6 sobre o pseudo-cabeçalho IPv6.
     *
     * Zera o campo antes de somar — o checksum entra na própria soma, então
     * esquecer isso dá um valor errado que o par descarta sem avisar.
     */
    private fun writeIcmpv6Checksum(ipv6: ByteArray) {
        val payloadBytes = readU16(ipv6, IPV6_PAYLOAD_LENGTH_OFFSET)
        ipv6[IPV6_HEADER_BYTES + 2] = 0
        ipv6[IPV6_HEADER_BYTES + 3] = 0
        var sum = 0L
        fun addWords(start: Int, bytes: Int) {
            var offset = start
            val end = start + bytes
            while (offset + 1 < end) {
                sum += readU16(ipv6, offset).toLong()
                offset += 2
            }
            if (offset < end) sum += (ipv6[offset].toInt() and 0xFF).toLong() shl 8
        }
        addWords(IPV6_SOURCE_OFFSET, 32)
        sum += (payloadBytes ushr 16).toLong()
        sum += (payloadBytes and 0xFFFF).toLong()
        sum += ICMPV6_NEXT_HEADER.toLong()
        addWords(IPV6_HEADER_BYTES, payloadBytes)
        while (sum ushr 16 != 0L) sum = (sum and 0xFFFF) + (sum ushr 16)
        val checksum = sum.inv().toInt() and 0xFFFF
        ipv6[IPV6_HEADER_BYTES + 2] = (checksum ushr 8).toByte()
        ipv6[IPV6_HEADER_BYTES + 3] = checksum.toByte()
    }

    // Big-endian — ordem de rede.
    private fun putU16(target: ByteArray, offset: Int, value: Int) {
        target[offset] = (value ushr 8).toByte()
        target[offset + 1] = value.toByte()
    }

    private fun readU16(source: ByteArray, offset: Int): Int =
        ((source[offset].toInt() and 0xFF) shl 8) or (source[offset + 1].toInt() and 0xFF)

    private const val IPV6_HEADER_BYTES = 40
    private const val IPV6_PAYLOAD_LENGTH_OFFSET = 4
    private const val IPV6_NEXT_HEADER_OFFSET = 6
    private const val IPV6_SOURCE_OFFSET = 8
    private const val IPV6_DESTINATION_OFFSET = 24
    private const val ICMPV6_NEXT_HEADER = 58
    private const val ICMPV6_NEIGHBOR_ADVERTISEMENT = 136
    private const val ICMPV6_NA_BYTES = 24
    private const val ICMPV6_NA_MIN_BYTES = IPV6_HEADER_BYTES + ICMPV6_NA_BYTES
    private const val ICMPV6_TARGET_LINK_LAYER_OPTION = 2
}
