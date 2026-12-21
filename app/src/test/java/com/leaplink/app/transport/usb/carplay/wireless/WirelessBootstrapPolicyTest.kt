package com.leaplink.app.transport.usb.carplay.wireless

import org.junit.Assert.*
import org.junit.Test

class WirelessBootstrapPolicyTest {
    @Test fun `normal handoff survives RFCOMM EOF like DiPlay`() {
        assertFalse(WirelessBootstrapPolicy.handoffInProgress(false, false, false))
        assertTrue(WirelessBootstrapPolicy.handoffInProgress(true, false, false))
        assertTrue(WirelessBootstrapPolicy.handoffInProgress(false, true, false))
        assertTrue(WirelessBootstrapPolicy.handoffInProgress(false, false, true))
    }
    @Test fun `black screen or a retired session cannot qualify as a working fallback`() {
        assertFalse(WirelessBootstrapPolicy.permitsRenderedFallback(true, false))
        assertFalse(WirelessBootstrapPolicy.permitsRenderedFallback(false, true))
        assertTrue(WirelessBootstrapPolicy.permitsRenderedFallback(true, true))
        assertEquals(45_000L, WirelessBootstrapPolicy.HANDOFF_TIMEOUT_MS)
    }
    @Test fun `friendly name meets Android P2P prefix and SSID byte limit`() {
        val name = WirelessBootstrapPolicy.networkName("A9c123")
        assertTrue(name.startsWith("DIRECT-"))
        assertTrue(name.contains("LeapLink Direct"))
        assertTrue(name.contains("LeapLink Direct Wi-Fi"))
        assertEquals(32, name.toByteArray(Charsets.UTF_8).size)
        assertNotEquals(name, WirelessBootstrapPolicy.networkName("A9c124"))
    }
}
