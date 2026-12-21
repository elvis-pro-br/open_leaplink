package com.leaplink.app.transport.usb.carplay

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Cobre o enquadramento Ethernet/IPv6 e — o que mais importa — a correção do
 * Neighbor Advertisement, que é o que faz o link IP realmente passar tráfego.
 */
class EthernetIpv6CodecTest {

    private val hostMac = byteArrayOf(0x02, 0x11, 0x22, 0x33, 0x44, 0x55)
    private val peerMac = byteArrayOf(0x0A, 0x0B, 0x0C, 0x0D, 0x0E, 0x0F)

    /** Um IPv6 mínimo com next-header e payload configuráveis. */
    private fun ipv6(nextHeader: Int, payload: ByteArray): ByteArray {
        val packet = ByteArray(40 + payload.size)
        packet[0] = 0x60 // versão 6
        packet[4] = (payload.size ushr 8).toByte()
        packet[5] = payload.size.toByte()
        packet[6] = nextHeader.toByte()
        payload.copyInto(packet, 40)
        return packet
    }

    /** Neighbor Advertisement ICMPv6 (tipo 136) sem opções, 24 bytes. */
    private fun neighborAdvertisement(): ByteArray {
        val icmp = ByteArray(24)
        icmp[0] = 136.toByte()
        return ipv6(nextHeader = 58, payload = icmp)
    }

    private fun readU16(b: ByteArray, o: Int) =
        ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)

    @Test fun `builds and parses an ipv6 frame`() {
        val payload = ipv6(nextHeader = 59, payload = byteArrayOf(1, 2, 3))
        val frame = EthernetIpv6Codec.build(hostMac, peerMac, payload)

        assertEquals(0x86DD, readU16(frame, 12))
        val parsed = EthernetIpv6Codec.parseIpv6(frame)!!
        assertArrayEquals(hostMac, parsed.sourceMac)
        assertArrayEquals(peerMac, parsed.destinationMac)
        assertArrayEquals(payload, parsed.ipv6)
    }

    @Test fun `the view reports the payload without copying it`() {
        val payload = ipv6(nextHeader = 59, payload = byteArrayOf(9))
        val frame = EthernetIpv6Codec.build(hostMac, peerMac, payload)

        val view = EthernetIpv6Codec.parseIpv6View(frame)!!
        assertEquals(14, view.payloadOffset)
        assertEquals(payload.size, view.payloadLength)
        assertArrayEquals(hostMac, view.sourceMac)
    }

    @Test fun `a non ipv6 ethertype is not parsed`() {
        val frame = EthernetIpv6Codec.build(hostMac, peerMac, byteArrayOf(1, 2, 3))
        frame[12] = 0x08; frame[13] = 0x00 // IPv4
        assertNull(EthernetIpv6Codec.parseIpv6(frame))
        assertNull(EthernetIpv6Codec.parseIpv6View(frame))
    }

    @Test fun `a truncated frame is not parsed`() {
        assertNull(EthernetIpv6Codec.parseIpv6(ByteArray(10)))
    }

    @Test fun `builds rejects a wrong sized mac and an empty payload`() {
        assertThrows(IllegalArgumentException::class.java) {
            EthernetIpv6Codec.build(ByteArray(5), peerMac, byteArrayOf(1))
        }
        assertThrows(IllegalArgumentException::class.java) {
            EthernetIpv6Codec.build(hostMac, ByteArray(7), byteArrayOf(1))
        }
        assertThrows(IllegalArgumentException::class.java) {
            EthernetIpv6Codec.build(hostMac, peerMac, ByteArray(0))
        }
    }

    @Test fun `maps a multicast destination to its 33 33 mac`() {
        val packet = ipv6(nextHeader = 58, payload = ByteArray(24))
        packet[24] = 0xFF.toByte() // destino multicast
        packet[24 + 12] = 0x01; packet[24 + 13] = 0x02
        packet[24 + 14] = 0x03; packet[24 + 15] = 0x04

        assertArrayEquals(
            byteArrayOf(0x33, 0x33, 0x01, 0x02, 0x03, 0x04),
            EthernetIpv6Codec.multicastDestinationMac(packet),
        )
    }

    @Test fun `a unicast destination has no multicast mac`() {
        assertNull(EthernetIpv6Codec.multicastDestinationMac(ipv6(58, ByteArray(24))))
    }

    @Test fun `adds the target link layer option a tun interface omits`() {
        val before = neighborAdvertisement()
        val after = EthernetIpv6Codec.addNeighborAdvertisementTargetMac(before, hostMac)

        assertEquals("cresceu 8 bytes", before.size + 8, after.size)
        assertEquals("payload length corrigido", 24 + 8, readU16(after, 4))
        assertEquals("tipo 2 = Target Link-Layer", 2, after[40 + 24].toInt())
        assertEquals("comprimento 1 (8 bytes)", 1, after[40 + 25].toInt())
        assertArrayEquals(hostMac, after.copyOfRange(40 + 26, 40 + 32))
    }

    @Test fun `the repaired packet carries a valid icmpv6 checksum`() {
        val after = EthernetIpv6Codec.addNeighborAdvertisementTargetMac(
            neighborAdvertisement(),
            hostMac,
        )
        // Recalcular sobre o pacote pronto tem de dar o mesmo valor, e somar
        // tudo (checksum incluído) tem de fechar em 0xFFFF.
        val payloadBytes = readU16(after, 4)
        var sum = 0L
        for (offset in 8 until 40 step 2) sum += readU16(after, offset).toLong()
        sum += payloadBytes.toLong()
        sum += 58L
        for (offset in 40 until 40 + payloadBytes step 2) sum += readU16(after, offset).toLong()
        while (sum ushr 16 != 0L) sum = (sum and 0xFFFF) + (sum ushr 16)
        assertEquals("a soma com o checksum fecha", 0xFFFFL, sum)
    }

    @Test fun `an existing target option is corrected in place`() {
        val withOption = EthernetIpv6Codec.addNeighborAdvertisementTargetMac(
            neighborAdvertisement(),
            peerMac,
        )
        val corrected = EthernetIpv6Codec.addNeighborAdvertisementTargetMac(withOption, hostMac)

        assertEquals("não cresceu de novo", withOption.size, corrected.size)
        assertArrayEquals(hostMac, corrected.copyOfRange(40 + 26, 40 + 32))
    }

    @Test fun `a packet that is not a neighbor advertisement is returned untouched`() {
        val notIcmp = ipv6(nextHeader = 17, payload = ByteArray(24))
        assertSame(notIcmp, EthernetIpv6Codec.addNeighborAdvertisementTargetMac(notIcmp, hostMac))

        val wrongIcmpType =
            ipv6(nextHeader = 58, payload = ByteArray(24).also { it[0] = 128.toByte() })
        assertSame(
            wrongIcmpType,
            EthernetIpv6Codec.addNeighborAdvertisementTargetMac(wrongIcmpType, hostMac),
        )
    }

    @Test fun `a truncated packet is returned untouched`() {
        val short = ByteArray(10)
        assertSame(short, EthernetIpv6Codec.addNeighborAdvertisementTargetMac(short, hostMac))
    }

    @Test fun `a wrong sized host mac is rejected`() {
        assertThrows(IllegalArgumentException::class.java) {
            EthernetIpv6Codec.addNeighborAdvertisementTargetMac(
                neighborAdvertisement(),
                ByteArray(4),
            )
        }
    }

    @Test fun `the original packet is never mutated`() {
        val before = neighborAdvertisement()
        val snapshot = before.copyOf()
        EthernetIpv6Codec.addNeighborAdvertisementTargetMac(before, hostMac)
        assertTrue("a entrada ficou intacta", before.contentEquals(snapshot))
    }
}
