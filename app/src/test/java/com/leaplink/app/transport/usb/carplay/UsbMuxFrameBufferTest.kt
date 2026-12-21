package com.leaplink.app.transport.usb.carplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * O desenquadrador do USBMUX é a peça da Fase 1 que dá para provar sem iPhone:
 * entra ByteArray, sai quadro. Os testes cobrem o caminho normal, o quadro
 * partido e — o que mais importa — a janela estreita de recuperação do padding
 * de 4 bytes, que precisa aceitar o caso capturado e **recusar** tudo o mais.
 */
class UsbMuxFrameBufferTest {

    private val header = UsbMuxFrameBuffer.HEADER_BYTES
    private val magic = UsbMuxFrameBuffer.CAPTURED_REPLY_MAGIC

    private fun u32(value: Int) = byteArrayOf(
        (value ushr 24).toByte(), (value ushr 16).toByte(),
        (value ushr 8).toByte(), value.toByte(),
    )

    /** Monta um quadro USBMUX: protocolo, word8, sequência e payload. */
    private fun frame(
        protocol: Int,
        word8: Int = 0,
        sequence: Int = 0,
        payload: ByteArray = ByteArray(0),
    ): ByteArray = u32(protocol) + u32(header + payload.size) + u32(word8) +
        byteArrayOf((sequence ushr 8).toByte(), sequence.toByte(), 0, 0) + payload

    /** Um quadro TCP válido: portas não-zero e header de 20 bytes (offset 5<<4). */
    private fun tcpPayload(extra: Int = 0): ByteArray {
        val tcp = ByteArray(UsbMuxFrameBuffer.TCP_HEADER_BYTES + extra)
        tcp[0] = 0x1F; tcp[1] = 0x90.toByte()   // porta de origem != 0
        tcp[2] = 0x04; tcp[3] = 0xD2.toByte() // porta de destino != 0
        tcp[12] = (5 shl 4).toByte()   // data offset = 5 palavras = 20 bytes
        return tcp
    }

    /** O quadro VERSION de 20 bytes com word8 == 2 — abre a janela de padding. */
    private fun versionFrame(): ByteArray =
        u32(UsbMuxFrameBuffer.PROTOCOL_VERSION) + u32(UsbMuxFrameBuffer.VERSION_BYTES) +
            u32(2) + ByteArray(8)

    @Test fun `delivers a whole frame and keeps nothing behind`() {
        val buffer = UsbMuxFrameBuffer()
        buffer.append(frame(protocol = 6, word8 = 1, sequence = 0x0102, payload = byteArrayOf(9, 9)))

        val taken = buffer.takeFrame()!!
        assertEquals(6, taken.protocol)
        assertEquals(header + 2, taken.length)
        assertEquals(1, taken.word8)
        assertEquals(0x0102, taken.sequence)
        assertTrue(taken.payload.contentEquals(byteArrayOf(9, 9)))
        assertEquals(0, buffer.bufferedBytes)
        assertNull("sem bytes sobrando não há segundo quadro", buffer.takeFrame())
    }

    @Test fun `a frame split across two usb reads is reassembled`() {
        val whole = frame(protocol = 6, payload = byteArrayOf(1, 2, 3, 4))
        val buffer = UsbMuxFrameBuffer()

        buffer.append(whole.copyOfRange(0, 6))
        assertNull("header incompleto não entrega quadro", buffer.takeFrame())
        buffer.append(whole.copyOfRange(6, whole.size))

        val taken = buffer.takeFrame()!!
        assertTrue(taken.payload.contentEquals(byteArrayOf(1, 2, 3, 4)))
    }

    @Test fun `two frames in one usb read come out in order`() {
        val buffer = UsbMuxFrameBuffer()
        buffer.append(frame(protocol = 6, sequence = 1) + frame(protocol = 1, sequence = 2))

        assertEquals(1, buffer.takeFrame()!!.sequence)
        assertEquals(2, buffer.takeFrame()!!.sequence)
        assertNull(buffer.takeFrame())
    }

    @Test fun `an impossible length is a protocol error, not a silent resync`() {
        val buffer = UsbMuxFrameBuffer()
        // Comprimento declarado absurdo, sem quadro anterior que abra a janela.
        buffer.append(u32(6) + u32(0x7FFFFFFF) + u32(0) + ByteArray(4))

        assertThrows(CarPlayUsbException.Protocol::class.java) { buffer.takeFrame() }
    }

    @Test fun `skips the captured four-byte padding before a valid tcp reply`() {
        val buffer = UsbMuxFrameBuffer()
        // VERSION primeiro: é ele que torna o padding elegível.
        buffer.append(versionFrame())
        assertEquals(UsbMuxFrameBuffer.PROTOCOL_VERSION, buffer.takeFrame()!!.protocol)

        // Agora 4 bytes de padding e um TCP válido com o magic de resposta.
        val tcp = frame(protocol = 6, word8 = magic, payload = tcpPayload())
        buffer.append(ByteArray(UsbMuxFrameBuffer.PADDING_BYTES) + tcp)

        val taken = buffer.takeFrame()!!
        assertEquals("o TCP depois do padding foi recuperado", 6, taken.protocol)
        assertEquals(magic, taken.word8)
        assertEquals(0, buffer.bufferedBytes)
    }

    @Test fun `does not skip padding when no frame opened the window`() {
        val buffer = UsbMuxFrameBuffer()
        // Mesmos bytes do teste acima, mas sem o VERSION antes: nada autoriza
        // pular 4 bytes, então isto tem de ser erro de protocolo.
        val tcp = frame(protocol = 6, word8 = magic, payload = tcpPayload())
        buffer.append(ByteArray(UsbMuxFrameBuffer.PADDING_BYTES) + tcp)

        assertThrows(CarPlayUsbException.Protocol::class.java) { buffer.takeFrame() }
    }

    @Test fun `waits instead of discarding when the padding target is incomplete`() {
        val buffer = UsbMuxFrameBuffer()
        buffer.append(versionFrame())
        buffer.takeFrame()

        // Padding + header TCP que promete 20 bytes de TCP, mas só chegou parte:
        // a decisão não pode ser tomada ainda, e os bytes têm de ficar no lugar.
        val tcp = frame(protocol = 6, word8 = magic, payload = tcpPayload())
        val truncated = ByteArray(UsbMuxFrameBuffer.PADDING_BYTES) + tcp.copyOfRange(0, header + 8)
        buffer.append(truncated)

        assertNull("falta byte para decidir: espera", buffer.takeFrame())
        assertEquals("nada foi descartado", truncated.size, buffer.bufferedBytes)

        // Chegando o resto, o quadro sai.
        buffer.append(tcp.copyOfRange(header + 8, tcp.size))
        assertEquals(6, buffer.takeFrame()!!.protocol)
    }

    @Test fun `reports the padding recovery so the car log shows it`() {
        val lines = mutableListOf<String>()
        val buffer = UsbMuxFrameBuffer { lines += it }
        buffer.append(versionFrame())
        buffer.takeFrame()
        buffer.append(
            ByteArray(UsbMuxFrameBuffer.PADDING_BYTES) +
                frame(protocol = 6, word8 = magic, payload = tcpPayload()),
        )
        buffer.takeFrame()

        assertTrue(lines.any { it.contains("optional reply padding skipped") })
    }

    @Test fun `a diagnostic sink that throws never breaks framing`() {
        // O registro é observabilidade, não parte do protocolo.
        val buffer = UsbMuxFrameBuffer { error("sink quebrado") }
        buffer.append(versionFrame())
        buffer.takeFrame()
        buffer.append(
            ByteArray(UsbMuxFrameBuffer.PADDING_BYTES) +
                frame(protocol = 6, word8 = magic, payload = tcpPayload()),
        )
        assertEquals(6, buffer.takeFrame()!!.protocol)
    }
}
