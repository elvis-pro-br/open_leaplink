package com.leaplink.app.transport.usb.carplay

import io.mockk.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.nio.charset.StandardCharsets

/**
 * A identificação no fio: três `GetValue` em texto claro, antes de qualquer
 * pareamento. O dublê de fluxo prova o que importa — que as chaves pedidas são as
 * certas, que uma chave que falha não derruba as outras, e que falhar inteiro vira
 * código, não exceção que sobe para o handshake.
 */
class LockdownDeviceInfoTest {
    private val host = mockk<UsbMuxHost>()
    private val stream = mockk<UsbMuxTcpStream>(relaxed = true)
    private val sent = mutableListOf<ByteArray>()

    @After fun reset() = unmockkAll()

    private fun framed(xml: String): ByteArray {
        val bytes = xml.toByteArray(StandardCharsets.UTF_8)
        return byteArrayOf(
            (bytes.size ushr 24).toByte(), (bytes.size ushr 16).toByte(),
            (bytes.size ushr 8).toByte(), bytes.size.toByte(),
        ) + bytes
    }

    private fun value(text: String) = framed(
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?><plist version=\"1.0\">" +
            "<dict><key>Value</key><string>$text</string></dict></plist>",
    )

    private val errorReply = framed(
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?><plist version=\"1.0\">" +
            "<dict><key>Error</key><string>MissingValue</string></dict></plist>",
    )

    /**
     * O dublê respeita `maxBytes` como o fluxo real: o canal lê o prefixo de 4
     * bytes e o corpo em leituras separadas, então devolver o quadro inteiro na
     * primeira chamada faria o enquadramento se perder.
     */
    private fun given(vararg replies: ByteArray) {
        val pending = ArrayDeque(replies.toList())
        every { host.connect(any(), any()) } returns stream
        every { stream.send(capture(sent)) } just Runs
        every { stream.recv(any(), any()) } answers {
            val maxBytes = firstArg<Int>()
            val next = pending.removeFirstOrNull()
            when {
                next == null -> null
                next.size <= maxBytes -> next
                else -> {
                    pending.addFirst(next.copyOfRange(maxBytes, next.size))
                    next.copyOf(maxBytes)
                }
            }
        }
    }

    private fun requests(): List<String> =
        sent.map { String(it, 4, it.size - 4, StandardCharsets.UTF_8) }

    @Test fun readsNameModelAndIosBeforeAnyPairing() {
        given(value("iPhone de Elvis"), value("iPhone17,1"), value("18.4"))

        val info = LockdownPairingClient(host).readDeviceInfo("LeapLink")

        assertEquals("iPhone de Elvis", info.deviceName)
        assertEquals("iPhone17,1", info.productType)
        assertEquals("18.4", info.productVersion)
        assertEquals("iPhone 16 Pro", info.modelName)

        val asked = requests()
        assertEquals(3, asked.size)
        assertTrue(asked.all { it.contains("GetValue") && it.contains("LeapLink") })
        assertTrue(asked[0].contains("DeviceName"))
        assertTrue(asked[1].contains("ProductType"))
        assertTrue(asked[2].contains("ProductVersion"))
        // Nada de SetValue nem de sessão: a parte simples do lockdown basta.
        assertTrue(asked.none { it.contains("SetValue") || it.contains("StartSession") })
    }

    @Test fun oneRefusedKeyDoesNotCostTheOthers() {
        given(errorReply, value("iPhone14,5"), value("17.6.1"))

        val info = LockdownPairingClient(host).readDeviceInfo("LeapLink")

        assertNull(info.deviceName)
        assertEquals("iPhone14,5", info.productType)
        assertEquals("17.6.1", info.productVersion)
        assertFalse(info.isEmpty)
        assertEquals("iPhone 13 • iOS 17.6.1", info.uiLabel())
    }

    @Test fun aDeadCableIsACodeNotAnException() {
        every { host.connect(any(), any()) } throws CarPlayUsbException.DeviceUnavailable("usbmux")

        val info = LockdownPairingClient(host).readDeviceInfo("LeapLink")

        assertTrue(info.isEmpty)
        assertEquals("DeviceUnavailable", info.failureClass)
        assertTrue(info.logLine().startsWith("iphone identification_failed"))
    }

    @Test fun theConnectionIsOursAndIsAlwaysClosed() {
        given(value("iPhone de Elvis"), value("iPhone17,1"), value("18.4"))
        LockdownPairingClient(host).readDeviceInfo("LeapLink")
        verify(exactly = 1) { stream.close() }
    }

    @Test fun blankAnswersCountAsMissing() {
        given(value(""), value("   "), value("18.4"))
        val info = LockdownPairingClient(host).readDeviceInfo("LeapLink")
        assertNull(info.deviceName)
        assertNull(info.productType)
        assertEquals("18.4", info.productVersion)
    }
}
