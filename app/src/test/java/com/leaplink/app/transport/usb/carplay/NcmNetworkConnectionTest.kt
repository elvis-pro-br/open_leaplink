package com.leaplink.app.transport.usb.carplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A notificação que segura o `0x4301` até o link NCM subir (teste de campo 10/10, 11:15). */
class NcmNetworkConnectionTest {

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    @Test
    fun `conectado como veio do iPhone no C10`() {
        val data = bytes(0xa1, 0x00, 0x01, 0x00, 0x04, 0x00, 0x00, 0x00)
        assertEquals(true, NcmUsbBridge.parseNetworkConnection(data, data.size))
    }

    @Test
    fun `desconectado`() {
        val data = bytes(0xa1, 0x00, 0x00, 0x00, 0x04, 0x00, 0x00, 0x00)
        assertEquals(false, NcmUsbBridge.parseNetworkConnection(data, data.size))
    }

    @Test
    fun `outras notificacoes e leituras curtas nao contam`() {
        val speed = bytes(0xa1, 0x2a, 0x00, 0x00, 0x04, 0x00, 0x08, 0x00, 0, 0, 0, 0, 0, 0, 0, 0)
        assertNull(NcmUsbBridge.parseNetworkConnection(speed, speed.size))
        val short = bytes(0xa1, 0x00, 0x01, 0x00)
        assertNull(NcmUsbBridge.parseNetworkConnection(short, short.size))
    }
}
