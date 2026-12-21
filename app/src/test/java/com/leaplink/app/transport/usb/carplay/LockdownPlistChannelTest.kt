package com.leaplink.app.transport.usb.carplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

/**
 * Enquadramento do lockdown: prefixo de 4 bytes + XML. O dublê de fluxo deixa
 * provar o que mais importa — ler quadro partido, recusar comprimento inválido,
 * distinguir timeout de FIN, e o [LockdownPlistChannel.detach] não fechar o
 * fluxo que o TLS vai usar.
 */
class LockdownPlistChannelTest {

    /** Fluxo roteirizado: devolve pedaços na ordem; `null` representa timeout. */
    private class FakeStream(private val chunks: MutableList<ByteArray?> = mutableListOf()) :
        BlockingDuplexByteStream {
        val sent = mutableListOf<ByteArray>()
        var closeCount = 0

        fun willReceive(vararg values: ByteArray?) = apply { chunks += values }

        override fun send(data: ByteArray) {
            sent += data
        }

        override fun recv(maxBytes: Int, timeoutMillis: Long): ByteArray? {
            if (chunks.isEmpty()) return null
            val next = chunks.removeAt(0) ?: return null
            if (next.size <= maxBytes) return next
            chunks.add(0, next.copyOfRange(maxBytes, next.size))
            return next.copyOf(maxBytes)
        }

        override fun close() {
            closeCount++
        }
    }

    private fun framed(xml: String): ByteArray {
        val bytes = xml.toByteArray(StandardCharsets.UTF_8)
        val length = byteArrayOf(
            (bytes.size ushr 24).toByte(), (bytes.size ushr 16).toByte(),
            (bytes.size ushr 8).toByte(), bytes.size.toByte(),
        )
        return length + bytes
    }

    private fun reply(body: String) = framed(
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?><plist version=\"1.0\">$body</plist>",
    )

    private val okReply = "<dict><key>Request</key><string>Pair</string></dict>"

    @Test fun `sends a length prefixed frame`() {
        val stream = FakeStream()
        LockdownPlistChannel(stream).send(
            LockdownPlistValue.Dictionary(
                linkedMapOf("Request" to LockdownPlistValue.Text("QueryType")),
            ),
        )

        val frame = stream.sent.single()
        val declared = ((frame[0].toInt() and 0xFF) shl 24) or
            ((frame[1].toInt() and 0xFF) shl 16) or
            ((frame[2].toInt() and 0xFF) shl 8) or (frame[3].toInt() and 0xFF)
        assertEquals("o prefixo bate com o XML", frame.size - 4, declared)
        assertTrue(
            String(frame, 4, frame.size - 4, StandardCharsets.UTF_8).contains("QueryType"),
        )
    }

    @Test fun `receives a frame delivered in pieces`() {
        val whole = reply(okReply)
        val stream = FakeStream().willReceive(
            whole.copyOfRange(0, 2),
            whole.copyOfRange(2, 7),
            whole.copyOfRange(7, whole.size),
        )

        val decoded = LockdownPlistChannel(stream).receive(5_000)
        assertEquals(LockdownPlistValue.Text("Pair"), decoded.entries["Request"])
    }

    @Test fun `a timeout before the frame arrives is a timeout, not a protocol error`() {
        val stream = FakeStream().willReceive(null)
        assertThrows(CarPlayUsbException.TimedOut::class.java) {
            LockdownPlistChannel(stream).receive(50)
        }
    }

    @Test fun `a fin inside a frame is a protocol error, not a timeout`() {
        // Array vazio = FIN. No meio de um quadro isso é truncamento.
        val stream = FakeStream().willReceive(byteArrayOf(0, 0, 0, 50), ByteArray(0))
        assertThrows(CarPlayUsbException.Protocol::class.java) {
            LockdownPlistChannel(stream).receive(5_000)
        }
    }

    @Test fun `rejects a declared length of zero`() {
        val stream = FakeStream().willReceive(byteArrayOf(0, 0, 0, 0))
        assertThrows(CarPlayUsbException.Protocol::class.java) {
            LockdownPlistChannel(stream).receive(5_000)
        }
    }

    @Test fun `rejects a declared length past the configured maximum`() {
        val stream = FakeStream().willReceive(byteArrayOf(0, 0, 0x10, 0))
        assertThrows(CarPlayUsbException.Protocol::class.java) {
            LockdownPlistChannel(stream, maximumMessageBytes = 1024).receive(5_000)
        }
    }

    @Test fun `request sends then receives on the same channel`() {
        val stream = FakeStream().willReceive(reply(okReply))
        val response = LockdownPlistChannel(stream).request(
            LockdownPlistValue.Dictionary(
                linkedMapOf("Request" to LockdownPlistValue.Text("Pair")),
            ),
            5_000,
        )
        assertEquals(1, stream.sent.size)
        assertEquals(LockdownPlistValue.Text("Pair"), response.entries["Request"])
    }

    @Test fun `detach hands over the stream and never closes it`() {
        val stream = FakeStream()
        val channel = LockdownPlistChannel(stream)

        val detached = channel.detach()
        assertSame("o mesmo fluxo é entregue", stream, detached)

        channel.close()
        assertEquals("destacado, close não toca no fluxo", 0, stream.closeCount)
    }

    @Test fun `the channel is unusable after detach`() {
        val channel = LockdownPlistChannel(FakeStream())
        channel.detach()
        assertThrows(CarPlayUsbException.DeviceUnavailable::class.java) {
            channel.receive(5_000)
        }
        assertThrows(CarPlayUsbException.DeviceUnavailable::class.java) { channel.detach() }
    }

    @Test fun `closing without detach closes the stream exactly once`() {
        val stream = FakeStream()
        val channel = LockdownPlistChannel(stream)
        channel.close()
        channel.close()
        assertEquals(1, stream.closeCount)
    }

    @Test fun `a closed channel refuses io`() {
        val stream = FakeStream()
        val channel = LockdownPlistChannel(stream)
        channel.close()
        assertThrows(CarPlayUsbException.DeviceUnavailable::class.java) {
            channel.send(LockdownPlistValue.Dictionary(emptyMap()))
        }
    }

    @Test fun `rejects construction and timeouts outside the allowed range`() {
        val stream = FakeStream()
        assertThrows(IllegalArgumentException::class.java) {
            LockdownPlistChannel(stream, maximumMessageBytes = 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            LockdownPlistChannel(stream, defaultTimeoutMillis = 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            LockdownPlistChannel(stream).receive(
                LockdownPlistChannel.MAXIMUM_TIMEOUT_MILLIS + 1,
            )
        }
        assertFalse("nada foi enviado nessas recusas", stream.sent.isNotEmpty())
    }
}
