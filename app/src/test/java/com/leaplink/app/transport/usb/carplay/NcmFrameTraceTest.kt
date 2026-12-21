package com.leaplink.app.transport.usb.carplay

import org.junit.Assert.assertEquals
import org.junit.Test

class NcmFrameTraceTest {

    private fun ethernetIpv6(multicast: Boolean, nextHeader: Int, payload: ByteArray): ByteArray {
        val frame = ByteArray(14 + 40 + payload.size)
        frame[0] = if (multicast) 0x33 else 0x02
        frame[12] = 0x86.toByte()
        frame[13] = 0xDD.toByte()
        frame[14] = 0x60
        frame[14 + 4] = (payload.size shr 8).toByte()
        frame[14 + 5] = payload.size.toByte()
        frame[14 + 6] = nextHeader.toByte()
        payload.copyInto(frame, 54)
        return frame
    }

    @Test
    fun `neighbor solicitation do iPhone`() {
        val frame = ethernetIpv6(multicast = true, nextHeader = 58, payload = ByteArray(24).also { it[0] = 135.toByte() })
        assertEquals("icmp6_ns dst=mcast len=${frame.size}", NcmFrameTrace.describe(frame))
    }

    @Test
    fun `SYN para a porta do AirPlay`() {
        val tcp = ByteArray(20)
        tcp[0] = (50_000 shr 8).toByte(); tcp[1] = 50_000.toByte()
        tcp[2] = (7000 shr 8).toByte(); tcp[3] = 7000.toByte()
        tcp[13] = 0x02
        val frame = ethernetIpv6(multicast = false, nextHeader = 6, payload = tcp)
        assertEquals("tcp 50000>7000 S dst=ucast len=${frame.size}", NcmFrameTrace.describe(frame))
    }

    @Test
    fun `quadro curto e outros tipos`() {
        assertEquals("runt len=10", NcmFrameTrace.describe(ByteArray(10)))
        val arp = ByteArray(42).also { it[12] = 0x08; it[13] = 0x06 }
        assertEquals("arp dst=ucast len=42", NcmFrameTrace.describe(arp))
    }
}
