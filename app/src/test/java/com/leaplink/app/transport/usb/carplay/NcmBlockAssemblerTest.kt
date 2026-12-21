package com.leaplink.app.transport.usb.carplay

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Os cenários do `NcmUsbBridgeFramingTest` do DiPlay 0.2.20, sobre o assembler puro:
 * cada elemento de `chunks` é uma leitura USB concluída.
 */
class NcmBlockAssemblerTest {

    private class Failure(message: String) : Exception(message)

    private class Run(packetSize: Int = 512, now: () -> Long = { 0L }) {
        val diagnostics = mutableListOf<String>()
        val frames = mutableListOf<ByteArray>()
        val formats = mutableListOf<Ntb32Codec.Format>()
        val assembler = NcmBlockAssembler(packetSize, diagnostics::add, { Failure(it) }, now, formats::add)
        fun read(vararg chunks: ByteArray) = chunks.forEach {
            assembler.append(it, it.size)
            assembler.drain(frames::add)
        }
    }

    @Test fun `complete aligned block does not wait for an extra byte`() {
        val run = Run().apply { read(unpadded(alignedFrame, 1)) }
        assertEquals(1, run.frames.size)
        assertArrayEquals(alignedFrame, run.frames.single())
    }

    @Test fun `the bug from the car - aligned block without pad, then the next header`() {
        // Antes: o código esperava o pad e comia o 'N' de "NCMH" do bloco seguinte.
        val run = Run().apply { read(unpadded(alignedFrame, 1) + Ntb16Codec.build(smallFrame, 2)) }
        assertEquals(2, run.frames.size)
        assertArrayEquals(smallFrame, run.frames[1])
        assertTrue(run.diagnostics.isEmpty())
    }

    @Test fun `adjacent aligned blocks keep both headers and all frames`() {
        val second = ByteArray(996) { (it * 17).toByte() }
        val run = Run().apply {
            read(unpadded(alignedFrame, 1) + unpadded(second, 2) + Ntb16Codec.build(smallFrame, 3))
        }
        assertEquals(3, run.frames.size)
        assertArrayEquals(second, run.frames[1])
        assertArrayEquals(smallFrame, run.frames[2])
    }

    @Test fun `optional zero pad and the following block can share a read`() {
        val run = Run().apply { read(Ntb16Codec.build(alignedFrame, 1) + Ntb16Codec.build(smallFrame, 2)) }
        assertEquals(2, run.frames.size)
        assertTrue(run.diagnostics.isEmpty())
    }

    @Test fun `pad and next header split across partial reads`() {
        for (padded in listOf(true, false)) {
            val following = Ntb16Codec.build(smallFrame, 2)
            val run = Run()
            run.read(unpadded(alignedFrame, 1))
            assertEquals(1, run.frames.size)
            if (padded) run.read(byteArrayOf(0))
            run.read(following.copyOfRange(0, 1), following.copyOfRange(1, 3),
                following.copyOfRange(3, 12), following.copyOfRange(12, following.size))
            assertEquals(2, run.frames.size)
            assertArrayEquals(smallFrame, run.frames[1])
        }
    }

    @Test fun `nonzero garbage after an aligned block is skipped and the next block recovered`() {
        val run = Run().apply {
            read(unpadded(alignedFrame, 1) + byteArrayOf(0x55))
            read(Ntb16Codec.build(smallFrame, 2))
        }
        assertEquals(2, run.frames.size)
        assertEquals(2, run.diagnostics.size)
        assertTrue(run.diagnostics[0].startsWith("ncm bloco inválido: pad de pacote curto"))
        assertTrue(run.diagnostics[1].contains("descartados=1"))
    }

    @Test fun `a header with only its first signature byte right is dropped`() {
        val malformed = Ntb16Codec.build(smallFrame, 2).also { it[1] = 0x55 }
        val run = Run().apply {
            read(unpadded(alignedFrame, 1) + malformed)
            read(Ntb16Codec.build(alignedFrame, 3))
        }
        assertEquals(2, run.frames.size)
        assertArrayEquals(alignedFrame, run.frames[1])
    }

    @Test fun `extra pad bytes and pad after an unaligned block are skipped`() {
        val a = Run().apply { read(Ntb16Codec.build(alignedFrame, 1) + byteArrayOf(0) + Ntb16Codec.build(smallFrame, 2)) }
        assertEquals(2, a.frames.size)
        val b = Run().apply { read(Ntb16Codec.build(smallFrame, 1) + byteArrayOf(0) + Ntb16Codec.build(smallFrame, 2)) }
        assertEquals(2, b.frames.size)
    }

    @Test fun `a full-speed link expects the pad after a 64-byte block`() {
        val frame64 = ByteArray(36) { (it * 7).toByte() }
        val block = Ntb16Codec.build(frame64, 1)
        assertEquals(64, block.size)
        val run = Run(packetSize = 64).apply { read(block + byteArrayOf(0) + Ntb16Codec.build(smallFrame, 2)) }
        assertEquals(2, run.frames.size)
        assertTrue(run.diagnostics.isEmpty())
    }

    @Test fun `a block cut short in the middle of the stream loses only that part`() {
        val second = ByteArray(996) { (it * 17).toByte() }
        val damaged = Ntb16Codec.build(second, 2)
        val following = (3 until 43).map { Ntb16Codec.build(smallFrame, it) }.reduce(ByteArray::plus)
        val run = Run().apply {
            read(Ntb16Codec.build(smallFrame, 1) + damaged.copyOf(300))
            read(damaged.copyOfRange(700, damaged.size) + following)
        }
        assertTrue(run.frames.size >= 21)
        assertTrue(run.frames.takeLast(20).all { it.contentEquals(smallFrame) })
    }

    @Test fun `damage that keeps recurring still fails`() {
        val run = Run()
        try {
            repeat(20) { run.read(Ntb16Codec.build(smallFrame, it) + byteArrayOf(0x55)) }
            fail("dano repetido deveria falhar")
        } catch (error: Failure) {
            assertTrue(error.message!!.contains("(repetido)"))
        }
    }

    @Test fun `isolated damage spread over time never fails`() {
        var now = 0L
        val run = Run(now = { now })
        repeat(40) {
            now += NcmBlockAssembler.RESYNC_WINDOW_NANOS
            run.read(Ntb16Codec.build(smallFrame, it) + byteArrayOf(0x55))
        }
        assertEquals(40, run.frames.size)
    }

    @Test fun `an NTB32 stream is named in the log`() {
        val ntb32 = byteArrayOf(0x6e, 0x63, 0x6d, 0x68) + ByteArray(28)
        val run = Run().apply { read(ntb32) }
        assertTrue(run.frames.isEmpty())
        assertTrue(run.diagnostics.single().endsWith("(assinatura NTB32)"))
        assertTrue(run.diagnostics.single().contains("início=6e636d68"))
    }

    private val apple = Ntb32Codec.Format(Ntb32Codec.NTH32_SIG_APPLE, Ntb32Codec.NDP32_SIG)

    @Test fun `iPhone NTB32 blocks are read and the format reported once`() {
        val run = Run().apply {
            read(Ntb32Codec.build(smallFrame, 0, apple) + Ntb32Codec.build(alignedFrame, 1, apple))
            read(Ntb32Codec.build(smallFrame, 2, apple))
        }
        assertEquals(3, run.frames.size)
        assertArrayEquals(alignedFrame, run.frames[1])
        assertEquals(listOf(apple), run.formats)
        assertTrue(run.diagnostics.single().contains("nth=ncmx"))
    }

    @Test fun `an NTB32 block split across reads waits for the rest`() {
        val block = Ntb32Codec.build(alignedFrame, 0, apple)
        val run = Run().apply { read(block.copyOfRange(0, 10), block.copyOfRange(10, 200)) }
        assertTrue(run.frames.isEmpty())
        run.read(block.copyOfRange(200, block.size))
        assertArrayEquals(alignedFrame, run.frames.single())
    }

    @Test fun `garbage before an NTB32 block is skipped`() {
        val run = Run().apply { read(byteArrayOf(1, 2, 3) + Ntb32Codec.build(smallFrame, 0, apple)) }
        assertArrayEquals(smallFrame, run.frames.single())
    }

    private fun unpadded(frame: ByteArray, sequence: Int): ByteArray {
        val block = Ntb16Codec.build(frame, sequence)
        assertEquals(1, block.size % 512)
        return block.copyOf(block.size - 1)
    }

    companion object {
        private val alignedFrame = ByteArray(484) { (it * 31).toByte() }
        private val smallFrame = byteArrayOf(0x33, 0x33, 0, 0, 0, 1, 0x86.toByte(), 0xdd.toByte())
    }
}
