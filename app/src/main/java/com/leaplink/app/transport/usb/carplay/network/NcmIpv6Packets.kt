package com.leaplink.app.transport.usb.carplay.network

import com.leaplink.app.transport.usb.carplay.EthernetIpv6Codec

/** Lógica Ethernet/TUN do Ipv6NcmBridge do DiPlay (GPL-3.0), isolada para teste JVM. */
class NcmIpv6Packets(hostMac: ByteArray) {
    private val hostMac = hostMac.copyOf().also { require(it.size == 6) }
    @Volatile private var peerMac: ByteArray? = null

    fun fromEthernet(frame: ByteArray): ByteArray? {
        val packet = EthernetIpv6Codec.parseIpv6View(frame) ?: return null
        val length = ipv6Length(frame, packet.payloadOffset, packet.payloadLength) ?: return null
        peerMac = packet.sourceMac.copyOf()
        return frame.copyOfRange(packet.payloadOffset, packet.payloadOffset + length)
    }

    /**
     * Sem cópia (28/10/2026): o comprimento do pacote IPv6 que começa em [offset]+14 do quadro
     * Ethernet em [frame], ou `-1` se não for IPv6 válido. Atualiza o MAC do iPhone só quando ele
     * muda — sem array novo por pacote.
     */
    fun ipv6InFrame(frame: ByteArray, offset: Int, length: Int): Int {
        if (length <= ETHERNET_HEADER || u16(frame, offset + 12) != 0x86DD) return -1
        val ipv6Length = ipv6Length(frame, offset + ETHERNET_HEADER, length - ETHERNET_HEADER) ?: return -1
        val known = peerMac
        if (known == null || !sameMac(known, frame, offset + 6)) {
            peerMac = frame.copyOfRange(offset + 6, offset + 12)
        }
        return ipv6Length
    }

    /** O pacote do túnel precisa ser reescrito antes de sair (Neighbor Advertisement, ver [fromTun]). */
    fun needsRewrite(packet: ByteArray, length: Int): Boolean =
        length >= 41 && (packet[6].toInt() and 0xFF) == 58 && (packet[40].toInt() and 0xFF) == 136

    /** O pacote IPv6 cabe exatamente em [length] bytes ([fromTun] descarta os outros). */
    fun validTunPacket(packet: ByteArray, length: Int): Boolean = ipv6Length(packet, 0, length) == length

    /**
     * O MAC de destino do pacote do túnel, sem alocar: multicast vira `33:33:xx` em
     * [multicastScratch] (de quem chama, uma thread só), unicast vai para o iPhone.
     * `null` sem MAC do iPhone ainda.
     */
    fun destinationMac(packet: ByteArray, multicastScratch: ByteArray): ByteArray? {
        if ((packet[24].toInt() and 0xFF) == 0xFF) {
            multicastScratch[0] = 0x33
            multicastScratch[1] = 0x33
            packet.copyInto(multicastScratch, 2, 36, 40)
            return multicastScratch
        }
        return peerMac
    }

    /** O MAC deste lado (sem copiar; não modificar). */
    val localMac: ByteArray get() = hostMac

    fun fromTun(packet: ByteArray): ByteArray? {
        if (ipv6Length(packet, 0, packet.size) != packet.size) return null
        val ipv6 = EthernetIpv6Codec.addNeighborAdvertisementTargetMac(packet, hostMac)
        val destination = EthernetIpv6Codec.multicastDestinationMac(ipv6) ?: peerMac ?: return null
        return EthernetIpv6Codec.build(hostMac, destination, ipv6)
    }

    private fun sameMac(mac: ByteArray, frame: ByteArray, offset: Int): Boolean {
        for (i in 0 until 6) if (mac[i] != frame[offset + i]) return false
        return true
    }

    private fun u16(bytes: ByteArray, offset: Int) =
        ((bytes[offset].toInt() and 0xff) shl 8) or (bytes[offset + 1].toInt() and 0xff)

    private companion object {
        const val ETHERNET_HEADER = 14
    }

    private fun ipv6Length(bytes: ByteArray, offset: Int, available: Int): Int? {
        if (available < 40 || (bytes[offset].toInt() and 0xf0) != 0x60) return null
        val length = 40 + ((bytes[offset + 4].toInt() and 0xff) shl 8) +
            (bytes[offset + 5].toInt() and 0xff)
        return length.takeIf { it <= available }
    }
}
