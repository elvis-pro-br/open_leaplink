package com.leaplink.app.audio

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class CallPcmRecordingTest {
    private class Target : CallPcmRecording.WavTarget {
        val data = ByteArrayOutputStream()
        var finalHeader = ByteArray(0)
        var closed = false
        override fun write(data: ByteArray) { this.data.write(data) }
        override fun header(data: ByteArray) { finalHeader = data }
        override fun close() { closed = true }
    }
    @Test fun `directions stay separate and wav header describes actual pcm`() {
        val files = mutableMapOf<String, Target>()
        val session = CallPcmRecording({ name -> Target().also { files[name] = it } }, {})
        val received = byteArrayOf(1, 0, 2, 0)
        val sent = byteArrayOf(3, 0, 4, 0)
        session.offer(CallPcmRecording.Direction.RECEIVED, 32000, 1, received)
        session.offer(CallPcmRecording.Direction.SENT, 32000, 1, sent)
        received[0] = 99 // producer reuses its buffer after offer
        session.close()
        assertTrue(session.awaitStopped(2000))
        assertEquals(2, files.size)
        val incoming = files.getValue("telefone_para_carro_1.wav")
        assertArrayEquals(byteArrayOf(1, 0, 2, 0), incoming.data.toByteArray().copyOfRange(44, 48))
        assertArrayEquals(sent, files.getValue("carro_para_telefone_1.wav").data.toByteArray().copyOfRange(44, 48))
        val header = ByteBuffer.wrap(incoming.finalHeader).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(32000, header.getInt(24))
        assertEquals(64000, header.getInt(28))
        assertEquals(4, header.getInt(40))
        assertTrue(files.values.all { it.closed })
    }
    @Test fun `format changes rotate instead of corrupting a wav`() {
        val files = mutableMapOf<String, Target>()
        val session = CallPcmRecording({ name -> Target().also { files[name] = it } }, {})
        session.offer(CallPcmRecording.Direction.RECEIVED, 16000, 1, ByteArray(320))
        session.offer(CallPcmRecording.Direction.RECEIVED, 32000, 1, ByteArray(640))
        session.close(); assertTrue(session.awaitStopped(2000))
        assertEquals(2, files.size)
        assertEquals(16000, ByteBuffer.wrap(files.getValue("telefone_para_carro_1.wav").finalHeader).order(ByteOrder.LITTLE_ENDIAN).getInt(24))
        assertEquals(32000, ByteBuffer.wrap(files.getValue("telefone_para_carro_2.wav").finalHeader).order(ByteOrder.LITTLE_ENDIAN).getInt(24))
    }
    @Test fun `slow usb cannot block audio producers or grow queue indefinitely`() {
        val entered = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        var outcome = ""
        val session = CallPcmRecording({ entered.countDown(); unblock.await(3, TimeUnit.SECONDS); Target() }, { outcome = it }, capacity = 1)
        session.offer(CallPcmRecording.Direction.SENT, 32000, 1, ByteArray(1280))
        assertTrue(entered.await(1, TimeUnit.SECONDS))
        session.offer(CallPcmRecording.Direction.SENT, 32000, 1, ByteArray(1280))
        val start = System.nanoTime()
        repeat(1000) { session.offer(CallPcmRecording.Direction.SENT, 32000, 1, ByteArray(1280)) }
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 500)
        unblock.countDown(); assertTrue(session.awaitStopped(2000))
        assertTrue(outcome.contains("fila cheia"))
    }
    @Test fun `removed usb closes every opened descriptor and reports failure`() {
        val target = object : CallPcmRecording.WavTarget {
            var closed = false
            override fun write(data: ByteArray) { throw java.io.IOException("removed") }
            override fun header(data: ByteArray) {}
            override fun close() { closed = true }
        }
        var outcome = ""
        val session = CallPcmRecording({ target }, { outcome = it })
        session.offer(CallPcmRecording.Direction.RECEIVED, 32000, 1, ByteArray(1280))
        assertTrue(session.awaitStopped(2000))
        assertTrue(target.closed)
        assertTrue(outcome.contains("IOException"))
    }
    @Test fun `no audio does not create fake empty recordings`() {
        var opens = 0
        val session = CallPcmRecording({ opens++; Target() }, {})
        session.close(); assertTrue(session.awaitStopped(2000)); assertEquals(0, opens)
    }
}
