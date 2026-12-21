package com.leaplink.app.ui.projection

import com.leaplink.app.transport.usb.UsbConnectionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbHomeTextTest {
    @Test fun connectingCoversEveryStepBetweenPlugAndSession() {
        assertTrue(UsbHomeText.isConnecting(UsbConnectionState.PERMISSION_REQUESTED))
        assertTrue(UsbHomeText.isConnecting(UsbConnectionState.SWITCHING_TO_ACCESSORY))
        assertTrue(UsbHomeText.isConnecting(UsbConnectionState.CONNECTING))
        assertFalse(UsbHomeText.isConnecting(UsbConnectionState.IDLE))
        assertFalse(UsbHomeText.isConnecting(UsbConnectionState.CONNECTED))
    }

    @Test fun idleAsksForTheCable() {
        assertEquals("Conecte o celular no cabo USB", UsbHomeText.statusFor(UsbConnectionState.IDLE, false))
        assertEquals(
            "Dispositivo USB detectado",
            UsbHomeText.statusFor(UsbConnectionState.AWAITING_USER_SELECTION, true),
        )
    }

    @Test fun unknownTimestampHasNoDate() {
        assertEquals("Já conectado", UsbHomeText.lastUsed(0L))
    }

    @Test fun aCableWithNothingConnectableOnlyInforms() {
        // Um iPhone ou um adaptador sozinho no cabo: "toque no seu" seria uma
        // instrucao que nao leva a nada.
        assertEquals("No cabo agora", UsbHomeText.pickTitle(0, autoConnectEnabled = true))
        assertEquals("No cabo agora", UsbHomeText.pickTitle(0, autoConnectEnabled = false))
    }

    @Test fun aCableWithPhonesAsksForTheTap() {
        assertEquals("Toque para projetar", UsbHomeText.pickTitle(1, autoConnectEnabled = false))
        assertEquals(
            "Vários aparelhos no cabo — toque no seu",
            UsbHomeText.pickTitle(2, autoConnectEnabled = true),
        )
    }

    @Test fun aMemoryLineNamesTheProtocolItProjectedBy() {
        // Os tres dividem uma lista so: sem o protocolo, duas memorias de
        // nomes parecidos ficam indistinguiveis.
        assertEquals(
            "CarPlay · Já conectado",
            UsbHomeText.memoryDetail(com.leaplink.app.protocol.ProtocolKind.CARPLAY, 0L),
        )
        assertEquals(
            "Carlinkit · Já conectado",
            UsbHomeText.memoryDetail(com.leaplink.app.protocol.ProtocolKind.CARLINKIT, 0L),
        )
        assertTrue(
            UsbHomeText.memoryDetail(
                com.leaplink.app.protocol.ProtocolKind.ANDROID_AUTO, 0L,
            ).startsWith("Android Auto · "),
        )
    }
}
