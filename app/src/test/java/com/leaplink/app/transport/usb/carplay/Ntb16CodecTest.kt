package com.leaplink.app.transport.usb.carplay

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * O NTB16 é função pura, então dá para provar tudo o que importa sem iPhone: o
 * little-endian, o byte de pad do limite de 512, e a tolerância a lixo.
 */
class Ntb16CodecTest {

    private fun frameOf(size: Int) = ByteArray(size) { (it % 251).toByte() }

    @Test fun `a built block round trips through parse`() {
        val frame = frameOf(100)
        val parsed = Ntb16Codec.parse(Ntb16Codec.build(frame, sequence = 7))
        assertArrayEquals(frame, parsed.single())
    }

    @Test fun `the header is little endian`() {
        val block = Ntb16Codec.build(frameOf(4), sequence = 0x0102)
        // NTH16_SIG = 0x484D434E escrito LSB primeiro: 4E 43 4D 48 ("NCMH").
        assertEquals(0x4E, block[0].toInt() and 0xFF)
        assertEquals(0x43, block[1].toInt() and 0xFF)
        assertEquals(0x4D, block[2].toInt() and 0xFF)
        assertEquals(0x48, block[3].toInt() and 0xFF)
        // Sequência em offset 6, também LSB primeiro.
        assertEquals(0x02, block[6].toInt() and 0xFF)
        assertEquals(0x01, block[7].toInt() and 0xFF)
    }

    @Test fun `a block landing exactly on the usb packet boundary gets the pad byte`() {
        // 28 de cabeçalho + 484 de quadro = 512 exatos.
        val block = Ntb16Codec.build(frameOf(484), sequence = 0)
        assertEquals("pad acrescentado", 513, block.size)
        assertEquals("o pad é zero", 0, block[512].toInt())
        // E o conteúdo continua legível.
        assertEquals(484, Ntb16Codec.parse(block, 0, 512).single().size)
    }

    @Test fun `a block not on the boundary gets no pad`() {
        val block = Ntb16Codec.build(frameOf(100), sequence = 0)
        assertEquals(128, block.size)
        assertNotEquals(0, block.size % 512)
    }

    @Test fun `garbage returns an empty list instead of throwing`() {
        assertTrue(Ntb16Codec.parse(ByteArray(64) { 0x5A }).isEmpty())
        assertTrue(Ntb16Codec.parse(ByteArray(4)).isEmpty())
        assertTrue(Ntb16Codec.parse(ByteArray(0)).isEmpty())
    }

    @Test fun `a self referencing ndp pointer does not loop forever`() {
        // Aponta o NDP para o próprio offset: a guarda de saltos tem de parar.
        val block = Ntb16Codec.build(frameOf(32), sequence = 0).copyOf()
        // offset 10 = ndpIndex; apontar para 12 (o próprio NDP) e fazer o
        // nextNdp (offset 18 do bloco) apontar de volta para 12.
        block[18] = 12
        block[19] = 0
        val parsed = Ntb16Codec.parse(block)
        // O importante é terminar; o conteúdo pode sair repetido.
        assertTrue("terminou sem travar", parsed.size < 1_000)
    }

    @Test fun `a datagram pointing outside the block is skipped`() {
        val block = Ntb16Codec.build(frameOf(32), sequence = 0).copyOf()
        // datagramIndex (offset 20) absurdo: fora do bloco.
        block[20] = 0xF0.toByte()
        block[21] = 0xFF.toByte()
        assertTrue(Ntb16Codec.parse(block).isEmpty())
    }

    @Test fun `parsing honours an offset and length inside a bigger buffer`() {
        val frame = frameOf(40)
        val block = Ntb16Codec.build(frame, sequence = 3)
        val padded = ByteArray(16) + block + ByteArray(16)

        assertArrayEquals(frame, Ntb16Codec.parse(padded, 16, block.size).single())
    }

    @Test fun `parsing rejects a range outside the buffer`() {
        assertThrows(IllegalArgumentException::class.java) {
            Ntb16Codec.parse(ByteArray(10), 4, 20)
        }
    }

    @Test fun `building rejects an empty frame and an out of range sequence`() {
        assertThrows(IllegalArgumentException::class.java) {
            Ntb16Codec.build(ByteArray(0), 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            Ntb16Codec.build(frameOf(4), 0x10000)
        }
        assertThrows(IllegalArgumentException::class.java) {
            Ntb16Codec.build(frameOf(4), -1)
        }
    }
}
