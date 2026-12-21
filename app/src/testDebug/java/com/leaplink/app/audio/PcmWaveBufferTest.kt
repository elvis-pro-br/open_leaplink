package com.leaplink.app.audio

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch

class PcmWaveBufferTest {
    @Test fun `wave is decodable stereo PCM with exact accepted slice and sizes`() {
        val capture = PcmWaveBuffer(32)
        capture.offer(byteArrayOf(99, 1, 2, 3, 4, 5, 6, 7, 8, 99), 1, 8, 100L)
        val output = ByteArrayOutputStream()
        assertEquals(8, capture.finish().writeWave(output, 48000, 2))
        val data = output.toByteArray()
        val header = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", String(data, 0, 4, Charsets.US_ASCII))
        assertEquals(44, header.getInt(4))
        assertEquals("WAVEfmt ", String(data, 8, 8, Charsets.US_ASCII))
        assertEquals(1, header.getShort(20).toInt())
        assertEquals(2, header.getShort(22).toInt())
        assertEquals(48000, header.getInt(24))
        assertEquals(192000, header.getInt(28))
        assertEquals(4, header.getShort(32).toInt())
        assertEquals(16, header.getShort(34).toInt())
        assertEquals(8, header.getInt(40))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8), data.copyOfRange(44, data.size))
    }

    @Test fun `capacity truncation is counted and partial frames are omitted`() {
        val capture = PcmWaveBuffer(7)
        capture.offer(ByteArray(12) { it.toByte() }, 0, 12, 10L)
        capture.offer(ByteArray(4), 0, 4, 20L)
        val snapshot = capture.finish()
        assertEquals(16L, snapshot.seenBytes)
        assertEquals(7, snapshot.bytes)
        assertEquals(10L, snapshot.maxGapNs)
        val output = ByteArrayOutputStream()
        assertEquals(4, snapshot.writeWave(output, 48000, 2))
        assertEquals(48, output.size())
        capture.offer(ByteArray(8), 0, 8, 30L)
        assertEquals(7, capture.finish().bytes)
    }

    @Test fun `concurrent freeze produces an immutable bounded recording`() {
        val capture = PcmWaveBuffer(4096)
        val started = CountDownLatch(1)
        val producer = Thread {
            started.countDown()
            repeat(10000) { capture.offer(ByteArray(64) { 42 }, 0, 64, it.toLong()) }
        }
        producer.start(); started.await()
        val snapshot = capture.finish()
        val first = ByteArrayOutputStream().also { snapshot.writeWave(it, 16000, 1) }.toByteArray()
        producer.join()
        val later = ByteArrayOutputStream().also { snapshot.writeWave(it, 16000, 1) }.toByteArray()
        assertArrayEquals(first, later)
        assertTrue(snapshot.bytes <= 4096)
    }
}
