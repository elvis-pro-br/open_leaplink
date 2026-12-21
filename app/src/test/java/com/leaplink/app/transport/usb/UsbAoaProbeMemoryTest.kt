package com.leaplink.app.transport.usb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbAoaProbeMemoryTest {

    @Test fun `a device that answered -1 becomes silent`() {
        val m = UsbAoaProbeMemory().withNonResponder(0x2996, 0x0105)
        assertTrue(m.isKnownSilent(0x2996, 0x0105))
        assertFalse(m.respondsAoa(0x2996, 0x0105))
    }

    @Test fun `a phone that once answered AOA is never marked silent`() {
        // O handle antigo do celular, logo depois da troca para acessorio,
        // responde -1. Isso nao pode esconder o proprio celular.
        val m = UsbAoaProbeMemory()
            .withResponder(0x04E8, 0x6860)
            .withNonResponder(0x04E8, 0x6860)
        assertFalse(m.isKnownSilent(0x04E8, 0x6860))
        assertTrue(m.respondsAoa(0x04E8, 0x6860))
    }

    @Test fun `answering AOA lifts an earlier silent mark`() {
        val m = UsbAoaProbeMemory()
            .withNonResponder(0x04E8, 0x6860)
            .withResponder(0x04E8, 0x6860)
        assertFalse(m.isKnownSilent(0x04E8, 0x6860))
    }

    @Test fun `serialization round-trips and drops garbage`() {
        val keys = setOf("04E8:6860", "2996:0105")
        assertEquals(keys, UsbAoaProbeMemory.parse(UsbAoaProbeMemory.serialize(keys)))
        assertEquals(setOf("04E8:6860"), UsbAoaProbeMemory.parse(" 04e8:6860 ,lixo,,12:34"))
        assertEquals(emptySet<String>(), UsbAoaProbeMemory.parse(""))
    }
}
