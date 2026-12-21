package com.leaplink.app.carlinkit

import com.leaplink.app.carlinkit.protocol.CarlinkitConfig
import com.leaplink.app.carlinkit.protocol.CarlinkitMessage
import com.leaplink.app.carlinkit.protocol.CarlinkitSerializer
import com.leaplink.app.carlinkit.protocol.CarlinkitWire
import com.leaplink.app.carlinkit.protocol.Command
import com.leaplink.app.carlinkit.protocol.MessageType
import com.leaplink.app.carlinkit.protocol.PhoneType
import com.leaplink.app.carlinkit.transport.CarlinkitFrameReader
import com.leaplink.app.carlinkit.transport.CarlinkitLink
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class CarlinkitTransportTest {

    private fun le(vararg ints: Int): ByteArray {
        val b = ByteBuffer.allocate(ints.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        ints.forEach { b.putInt(it) }
        return b.array()
    }

    private fun plugged(phone: Int) = CarlinkitWire.frame(MessageType.PLUGGED, le(phone, 1))

    // ── Leitor de quadros ─────────────────────────────────────────────────

    @Test fun `a payload split across transfers is reassembled`() {
        val pipe = FakeCarlinkitPipe()
        val frame = CarlinkitWire.frame(MessageType.SOFTWARE_VERSION, "2025.10".toByteArray())
        pipe.deliver(frame.copyOfRange(0, 16), frame.copyOfRange(16, 19), frame.copyOfRange(19, frame.size))
        val result = CarlinkitFrameReader(pipe, readTimeoutMs = 50).next()
        val received = (result as CarlinkitFrameReader.Result.Received).frame
        assertEquals(MessageType.SOFTWARE_VERSION, received.header.type)
        assertEquals("2025.10", String(received.payload, 0, received.length))
    }

    @Test fun `no read asks for more than the current message`() {
        // Duas mensagens coladas numa transferência: pedir além do fim da primeira
        // engoliria o cabeçalho da segunda.
        val pipe = FakeCarlinkitPipe()
        val first = plugged(8)
        val second = CarlinkitWire.frame(MessageType.PHASE, le(7))
        pipe.deliver(first + second)
        val reader = CarlinkitFrameReader(pipe, readTimeoutMs = 50)
        assertEquals(MessageType.PLUGGED, (reader.next() as CarlinkitFrameReader.Result.Received).frame.header.type)
        assertEquals(MessageType.PHASE, (reader.next() as CarlinkitFrameReader.Result.Received).frame.header.type)
        assertEquals(listOf(16, 8, 16, 4), pipe.readRequests)
    }

    @Test fun `silence is idle and a run of bad headers breaks the stream`() {
        val pipe = FakeCarlinkitPipe()
        val reader = CarlinkitFrameReader(pipe, readTimeoutMs = 10)
        assertEquals(CarlinkitFrameReader.Result.Idle, reader.next())
        repeat(CarlinkitFrameReader.MAX_BAD_HEADERS - 1) {
            pipe.deliver(ByteArray(16))
            assertEquals(CarlinkitFrameReader.Result.Idle, reader.next())
        }
        pipe.deliver(ByteArray(16))
        assertTrue(reader.next() is CarlinkitFrameReader.Result.Broken)
    }

    @Test fun `a payload that never finishes breaks the stream`() {
        val pipe = FakeCarlinkitPipe()
        pipe.deliver(CarlinkitWire.encodeHeader(MessageType.PLUGGED, 8), le(5))
        assertTrue(CarlinkitFrameReader(pipe, readTimeoutMs = 10).next() is CarlinkitFrameReader.Result.Broken)
    }

    // ── Enlace ────────────────────────────────────────────────────────────

    private val config = CarlinkitConfig(width = 2560, height = 1440, dpi = 240)

    private fun link(
        pipe: FakeCarlinkitPipe,
        onMessage: (CarlinkitMessage) -> Unit = {},
        onClosed: (String) -> Unit = {},
        heartbeatMs: Long = 60_000,
        firstResponseMs: Long = 60_000,
    ) = CarlinkitLink(
        pipe = pipe,
        onMessage = onMessage,
        onClosed = onClosed,
        heartbeatIntervalMs = heartbeatMs,
        messageSpacingMs = 0,
        staleClearDelayMs = 0,
        autoConnectDelayMs = 0,
        firstResponseTimeoutMs = firstResponseMs,
        readTimeoutMs = 10,
    )

    private fun typesOf(writes: List<ByteArray>) = writes.map { CarlinkitWire.decodeHeader(it).type }

    @Test fun `start clears the old session then initializes then asks for the phone`() {
        val pipe = FakeCarlinkitPipe()
        val link = link(pipe)
        assertEquals(0, link.start(config, syncTimeSeconds = 0))
        waitUntil { pipe.writes.size >= 10 }
        link.stop()
        val writes = pipe.writes.toList()
        assertEquals(
            listOf(
                MessageType.DISCONNECT_PHONE, MessageType.CLOSE_DONGLE,
                MessageType.SEND_FILE, MessageType.OPEN, MessageType.BOX_SETTINGS,
                MessageType.SEND_FILE, MessageType.COMMAND, MessageType.COMMAND, MessageType.COMMAND,
                MessageType.COMMAND,
            ),
            typesOf(writes).take(10),
        )
        assertArrayEquals(CarlinkitSerializer.command(Command.WIFI_CONNECT), writes[9])
    }

    @Test fun `no phone search when auto connect is off`() {
        val pipe = FakeCarlinkitPipe()
        val link = link(pipe)
        link.start(config.copy(phoneAutoConnect = false), syncTimeSeconds = 0)
        Thread.sleep(50)
        link.stop()
        assertTrue(pipe.writes.none { it.contentEquals(CarlinkitSerializer.command(Command.WIFI_CONNECT)) })
    }

    @Test fun `the heartbeat keeps going`() {
        val pipe = FakeCarlinkitPipe()
        val link = link(pipe, heartbeatMs = 10)
        link.start(config.copy(phoneAutoConnect = false), syncTimeSeconds = 0)
        waitUntil { pipe.writes.count { it.contentEquals(CarlinkitSerializer.heartbeat()) } >= 3 }
        link.stop()
    }

    @Test fun `messages from the dongle reach the handler`() {
        val pipe = FakeCarlinkitPipe()
        val got = Collections.synchronizedList(mutableListOf<CarlinkitMessage>())
        val link = link(pipe, onMessage = { got += it })
        link.start(config, syncTimeSeconds = 0)
        pipe.deliver(plugged(5))
        waitUntil { got.isNotEmpty() }
        link.stop()
        assertEquals(PhoneType.ANDROID_AUTO, (got.first() as CarlinkitMessage.Plugged).phoneType)
    }

    @Test fun `a dongle that never answers closes the link once`() {
        val pipe = FakeCarlinkitPipe()
        val closed = CountDownLatch(1)
        val reasons = Collections.synchronizedList(mutableListOf<String>())
        val link = link(pipe, onClosed = { reasons += it; closed.countDown() }, firstResponseMs = 50)
        link.start(config, syncTimeSeconds = 0)
        assertTrue(closed.await(2, TimeUnit.SECONDS))
        Thread.sleep(50)
        assertEquals(1, reasons.size)
        assertTrue(pipe.closed)
        assertEquals(false, link.isRunning)
    }

    @Test fun `silence without a phone is not a dead dongle`() {
        val pipe = FakeCarlinkitPipe()
        val reasons = Collections.synchronizedList(mutableListOf<String>())
        val link = CarlinkitLink(
            pipe = pipe, onMessage = {}, onClosed = { reasons += it },
            heartbeatIntervalMs = 60_000, messageSpacingMs = 0, staleClearDelayMs = 0, autoConnectDelayMs = 0,
            silenceTimeoutMs = 50, readTimeoutMs = 10, trafficExpected = { false },
        )
        link.start(config, syncTimeSeconds = 0)
        pipe.deliver(plugged(5))
        Thread.sleep(200)
        assertTrue(reasons.isEmpty())
        assertTrue(link.isRunning)
        link.stop()
    }

    @Test fun `silence with a phone connected closes the link`() {
        val pipe = FakeCarlinkitPipe()
        val closed = CountDownLatch(1)
        val link = CarlinkitLink(
            pipe = pipe, onMessage = {}, onClosed = { closed.countDown() },
            heartbeatIntervalMs = 60_000, messageSpacingMs = 0, staleClearDelayMs = 0, autoConnectDelayMs = 0,
            silenceTimeoutMs = 50, readTimeoutMs = 10, trafficExpected = { true },
        )
        link.start(config, syncTimeSeconds = 0)
        pipe.deliver(plugged(5))
        assertTrue(closed.await(2, TimeUnit.SECONDS))
    }

    @Test fun `stopping is not reported as a drop`() {
        val pipe = FakeCarlinkitPipe()
        val reasons = Collections.synchronizedList(mutableListOf<String>())
        val link = link(pipe, onClosed = { reasons += it }, firstResponseMs = 50)
        link.start(config, syncTimeSeconds = 0)
        link.stop()
        Thread.sleep(120)
        assertTrue(reasons.isEmpty())
        assertEquals(false, link.send(CarlinkitSerializer.heartbeat()))
    }

    private fun waitUntil(timeoutMs: Long = 2_000, condition: () -> Boolean) {
        val until = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            check(System.currentTimeMillis() < until) { "condition not met in ${timeoutMs}ms" }
            Thread.sleep(5)
        }
    }
}
