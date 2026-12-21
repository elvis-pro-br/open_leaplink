package com.leaplink.app.transport.usb.carplay

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Ntb32CodecTest {

    private val apple = Ntb32Codec.Format(Ntb32Codec.NTH32_SIG_APPLE, Ntb32Codec.NDP32_SIG)
    private val frame = ByteArray(256) { (it * 13).toByte() }

    @Test fun `build and parse round trip in the iPhone dialect`() {
        val block = Ntb32Codec.build(frame, 7, apple)
        assertEquals(0x6e, block[0].toInt() and 0xff)
        assertEquals('x'.code, block[3].toInt())
        assertEquals(apple, Ntb32Codec.formatOf(block, 0, block.size))
        assertArrayEquals(frame, Ntb32Codec.parse(block, 0, block.size).single())
    }

    @Test fun `the header seen in the car reads as a 304-byte block with the NDP at 16`() {
        // Bytes do log de 15/10: 6e636d78 1000 0000 30010000 10000000
        val block = Ntb32Codec.build(ByteArray(304 - 48) { 1 }, 0, apple)
        val header = block.copyOf(16).joinToString("") { "%02x".format(it) }
        assertEquals("6e636d78100000003001000010000000", header)
    }

    @Test fun `NTB16 and garbage are not NTB32`() {
        val ntb16 = Ntb16Codec.build(frame, 1)
        assertNull(Ntb32Codec.formatOf(ntb16, 0, ntb16.size))
        assertTrue(Ntb32Codec.parse(ntb16, 0, ntb16.size).isEmpty())
    }

    @Test fun `an aligned block gets the short-packet pad`() {
        val aligned = Ntb32Codec.build(ByteArray(512 - 48) { 2 }, 0, apple)
        assertEquals(513, aligned.size)
        assertEquals(0, aligned.last().toInt())
    }
}
