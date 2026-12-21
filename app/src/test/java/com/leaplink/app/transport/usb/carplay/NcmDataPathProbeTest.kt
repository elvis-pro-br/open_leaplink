package com.leaplink.app.transport.usb.carplay

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class NcmDataPathProbeTest {
    @Test fun `broadcast with the experimental ethertype and our mac`() {
        val mac = byteArrayOf(0xEE.toByte(), 0x0D, 0x51, 0xBC.toByte(), 0x01, 0x3D)
        val frame = NcmDataPathProbe.frame(mac)
        assertEquals(60, frame.size)
        assertArrayEquals(ByteArray(6) { 0xFF.toByte() }, frame.copyOfRange(0, 6))
        assertArrayEquals(mac, frame.copyOfRange(6, 12))
        assertEquals(0x88, frame[12].toInt() and 0xFF)
        assertEquals(0xB5, frame[13].toInt() and 0xFF)
    }

    @Test fun `without a mac the source is zero`() {
        assertArrayEquals(ByteArray(6), NcmDataPathProbe.frame(null).copyOfRange(6, 12))
    }
}
