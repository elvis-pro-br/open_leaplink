package com.leaplink.app.transport.usb.carplay

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit

/**
 * Exercita o USBMUX com um pipe dublê — o que a costura [UsbMuxBytePipe] passou
 * a permitir. Cobre as três armadilhas documentadas em [UsbMuxHost] e o
 * handshake TCP, que são exatamente as partes onde um erro apareceria no carro
 * como "o iPhone não conecta", sem dizer por quê.
 */
class UsbMuxHostTest {

    private val muxHeader = 16
    private val tcpHeader = 20

    /**
     * Pipe roteirizado: a escrita vai para uma fila que o teste inspeciona, e a
     * leitura devolve o que o teste enfileirou. `read` sem nada devolve `null`
     * (timeout), que é a convenção do contrato.
     */
    private class FakePipe : UsbMuxBytePipe {
        val written = LinkedBlockingDeque<ByteArray>()
        private val toRead = LinkedBlockingDeque<ByteArray>()
        @Volatile var closed = false

        fun enqueueRead(bytes: ByteArray) = toRead.addLast(bytes)

        override fun write(data: ByteArray, timeoutMillis: Int) {
            written.addLast(data)
        }

        override fun read(timeoutMillis: Long): ByteArray? =
            toRead.poll(timeoutMillis.coerceAtMost(50), TimeUnit.MILLISECONDS)

        override fun close() {
            closed = true
        }
    }

    private fun u32(v: Int) = byteArrayOf(
        (v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte(),
    )

    private fun u16(v: Int) = byteArrayOf((v ushr 8).toByte(), v.toByte())

    /** Quadro MUX cru: protocolo, word8, sequência, ack, payload. */
    private fun muxFrame(
        protocol: Int,
        word8: Int = 0,
        sequence: Int = 0,
        ack: Int = 0,
        payload: ByteArray = ByteArray(0),
    ): ByteArray = u32(protocol) + u32(muxHeader + payload.size) + u32(word8) +
        u16(sequence) + u16(ack) + payload

    /** A resposta de versão: o MESMO pacote proto=0/len=20/ver=2 (armadilha 1). */
    private fun versionReply(): ByteArray = u32(0) + u32(20) + u32(2) + ByteArray(8)

    /** Segmento TCP dentro de um quadro MUX protocolo 6. */
    private fun tcpFrame(
        sourcePort: Int,
        destinationPort: Int,
        flags: Int,
        sequence: Int = 0,
        ack: Int = 0,
        payload: ByteArray = ByteArray(0),
    ): ByteArray {
        val tcp = ByteArray(tcpHeader + payload.size)
        u16(sourcePort).copyInto(tcp, 0)
        u16(destinationPort).copyInto(tcp, 2)
        u32(sequence).copyInto(tcp, 4)
        u32(ack).copyInto(tcp, 8)
        tcp[12] = (5 shl 4).toByte()
        tcp[13] = flags.toByte()
        u16(512).copyInto(tcp, 14)
        payload.copyInto(tcp, tcpHeader)
        return muxFrame(protocol = 6, word8 = 0, payload = tcp)
    }

    private fun openHost(pipe: FakePipe): UsbMuxHost {
        pipe.enqueueRead(versionReply())
        return UsbMuxHost.open(pipe, readTimeoutMillis = 50)
    }

    @Test fun `the version handshake accepts the echoed request packet`() {
        val pipe = FakePipe()

        val host = openHost(pipe)

        // Primeiro: o pedido de versão. Depois: o SETUP.
        val request = pipe.written.poll()!!
        assertEquals("proto 0 no pedido de versão", 0, request[3].toInt())
        assertEquals("length 20", 20, request[7].toInt())
        assertEquals("version 2", 2, request[11].toInt())
        val setup = pipe.written.poll()
        assertNotNull("SETUP enviado após aceitar a versão", setup)
        host.close()
    }

    @Test fun `discards stale tcp frames queued before the version reply`() {
        // Armadilha 2: processo substituído deixa payload TCP velho no endpoint.
        val pipe = FakePipe()
        pipe.enqueueRead(tcpFrame(1, 9999, flags = 0x10, payload = byteArrayOf(1, 2, 3)))
        pipe.enqueueRead(tcpFrame(1, 9999, flags = 0x10, payload = byteArrayOf(4, 5, 6)))
        pipe.enqueueRead(versionReply())

        val host = UsbMuxHost.open(pipe, readTimeoutMillis = 50)

        assertTrue("chegou ao SETUP apesar dos quadros velhos", pipe.written.size >= 2)
        host.close()
    }

    @Test fun `a non-version non-tcp reply is a protocol error`() {
        val pipe = FakePipe()
        // Protocolo 1 não é "resposta de versão" (armadilha 1): tem de falhar,
        // e falhar como erro de protocolo, nao como timeout.
        pipe.enqueueRead(muxFrame(protocol = 1, word8 = 0, payload = byteArrayOf(4, 65)))

        assertThrows(CarPlayUsbException.Protocol::class.java) {
            UsbMuxHost.open(pipe, readTimeoutMillis = 50)
        }
        assertTrue("o pipe foi fechado ao falhar o open", pipe.closed)
    }

    @Test fun `a silent phone times out instead of hanging`() {
        val pipe = FakePipe() // nada enfileirado para ler
        val error = assertThrows(CarPlayUsbException.TimedOut::class.java) {
            UsbMuxHost.open(pipe, readTimeoutMillis = 50)
        }
        assertTrue(error.message!!.contains("versão"))
    }

    @Test fun `a tcp connect completes on syn-ack and acknowledges it`() {
        val pipe = FakePipe()
        val host = openHost(pipe)
        pipe.written.clear()

        // A thread leitora responde ao SYN com SYN+ACK na porta de origem 1.
        pipe.enqueueRead(tcpFrame(sourcePort = UsbMuxHost.LOCKDOWN_PORT, destinationPort = 1,
            flags = 0x02 or 0x10, sequence = 100))

        val stream = host.connect(UsbMuxHost.LOCKDOWN_PORT, timeoutMillis = 2_000)

        assertNotNull(stream)
        // Saíram o SYN e o ACK; o ACK confirma sequence+1 do iPhone.
        assertTrue("SYN e ACK enviados", pipe.written.size >= 2)
        host.close()
    }

    @Test fun `payload reaches the stream and an empty array marks the fin`() {
        val pipe = FakePipe()
        val host = openHost(pipe)
        pipe.enqueueRead(tcpFrame(UsbMuxHost.LOCKDOWN_PORT, 1, flags = 0x02 or 0x10, sequence = 7))
        val stream = host.connect(UsbMuxHost.LOCKDOWN_PORT, timeoutMillis = 2_000)

        pipe.enqueueRead(
            tcpFrame(UsbMuxHost.LOCKDOWN_PORT, 1, flags = 0x10, payload = byteArrayOf(10, 20, 30)),
        )
        assertArrayEquals(byteArrayOf(10, 20, 30), stream.recv(64, 2_000))

        // FIN: recv passa a devolver array vazio, nao null (que e timeout).
        pipe.enqueueRead(tcpFrame(UsbMuxHost.LOCKDOWN_PORT, 1, flags = 0x01 or 0x10))
        val afterFin = stream.recv(64, 2_000)
        assertEquals("FIN é array vazio, não null", 0, afterFin!!.size)
        host.close()
    }

    @Test fun `recv returns null on timeout while the stream is still alive`() {
        val pipe = FakePipe()
        val host = openHost(pipe)
        pipe.enqueueRead(tcpFrame(UsbMuxHost.LOCKDOWN_PORT, 1, flags = 0x02 or 0x10))
        val stream = host.connect(UsbMuxHost.LOCKDOWN_PORT, timeoutMillis = 2_000)

        // Silêncio normal: null, e a conexão segue utilizável.
        assertEquals(null, stream.recv(64, 100))
        host.close()
    }

    @Test fun `a peer reset is a transport failure, not a clean close`() {
        val pipe = FakePipe()
        val host = openHost(pipe)
        pipe.enqueueRead(tcpFrame(UsbMuxHost.LOCKDOWN_PORT, 1, flags = 0x02 or 0x10))
        val stream = host.connect(UsbMuxHost.LOCKDOWN_PORT, timeoutMillis = 2_000)

        pipe.enqueueRead(tcpFrame(UsbMuxHost.LOCKDOWN_PORT, 1, flags = 0x04))
        // Quem levou RST precisa saber que levou: erro, não array vazio.
        val error = assertThrows(CarPlayUsbException.DeviceUnavailable::class.java) {
            repeat(20) { stream.recv(64, 100) }
        }
        assertTrue(error.message!!.contains("resetada"))
        host.close()
    }

    @Test fun `sending before the connect completes is refused`() {
        val pipe = FakePipe()
        val host = openHost(pipe)
        val stream = UsbMuxTcpStream(host, sourcePort = 42, destinationPort = 62078)

        assertThrows(CarPlayUsbException.DeviceUnavailable::class.java) {
            stream.send(byteArrayOf(1))
        }
        host.close()
    }

    @Test fun `closing the host closes the pipe`() {
        val pipe = FakePipe()
        openHost(pipe).close()
        assertTrue(pipe.closed)
    }

    @Test fun `an invalid destination port is rejected before any io`() {
        val pipe = FakePipe()
        val host = openHost(pipe)
        assertThrows(IllegalArgumentException::class.java) { host.connect(0) }
        assertThrows(IllegalArgumentException::class.java) { host.connect(0x10000) }
        host.close()
    }
}
