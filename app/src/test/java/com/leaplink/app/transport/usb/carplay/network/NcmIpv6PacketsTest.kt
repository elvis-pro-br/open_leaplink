package com.leaplink.app.transport.usb.carplay.network

import com.leaplink.app.transport.usb.carplay.EthernetIpv6Codec
import org.junit.Assert.*
import org.junit.Test

class NcmIpv6PacketsTest {
    private val host = byteArrayOf(2, 1, 2, 3, 4, 5)
    private val phone = byteArrayOf(2, 6, 7, 8, 9, 10)

    @Test fun learnsPeerAndForwardsUnicastWithCorrectEthernetHeaders() {
        val bridge = NcmIpv6Packets(host)
        val packet = ipv6()
        assertNull(bridge.fromTun(packet))
        assertArrayEquals(packet, bridge.fromEthernet(EthernetIpv6Codec.build(phone, host, packet)))
        val frame = EthernetIpv6Codec.parseIpv6(bridge.fromTun(packet)!!)!!
        assertArrayEquals(host, frame.sourceMac)
        assertArrayEquals(phone, frame.destinationMac)
        assertArrayEquals(packet, frame.ipv6)
    }

    @Test fun multicastDoesNotWaitForPeerAndRepairsNeighborAdvertisement() {
        val bridge = NcmIpv6Packets(host)
        val packet = ipv6(24).apply {
            this[6] = 58; this[40] = 136.toByte(); this[24] = 0xff.toByte(); this[39] = 1
        }
        val frame = EthernetIpv6Codec.parseIpv6(bridge.fromTun(packet)!!)!!
        assertArrayEquals(byteArrayOf(0x33, 0x33, 0, 0, 0, 1), frame.destinationMac)
        assertEquals(72, frame.ipv6.size)
        assertArrayEquals(host, frame.ipv6.copyOfRange(66, 72))
    }

    @Test fun badInputNeverLearnsMacOrBecomesTunTraffic() {
        val bridge = NcmIpv6Packets(host)
        assertNull(bridge.fromEthernet(ByteArray(14)))
        assertNull(bridge.fromEthernet(EthernetIpv6Codec.build(phone, host, byteArrayOf(0x60))))
        val wrongVersion = ipv6().apply { this[0] = 0x40 }
        assertNull(bridge.fromTun(wrongVersion))
        assertNull(bridge.fromEthernet(EthernetIpv6Codec.build(phone, host, wrongVersion)))
        assertNull(bridge.fromTun(ipv6()))
    }

    @Test fun stripsEthernetPaddingButRejectsTruncatedIpv6() {
        val bridge = NcmIpv6Packets(host)
        val packet = ipv6(3)
        assertArrayEquals(packet, bridge.fromEthernet(EthernetIpv6Codec.build(phone, host, packet) + ByteArray(8)))
        assertNull(bridge.fromEthernet(EthernetIpv6Codec.build(phone, host, packet.copyOf(42))))
        assertNull(bridge.fromTun(packet + byteArrayOf(0)))
    }

    private fun ipv6(size: Int = 0) = ByteArray(40 + size).apply {
        this[0] = 0x60; this[4] = (size ushr 8).toByte(); this[5] = size.toByte(); this[6] = 59
    }
}
