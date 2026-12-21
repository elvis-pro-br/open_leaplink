package com.leaplink.app.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WirelessConnectionTraceTest {
    @Test fun `a failure carries its message on one line without MAC addresses`() {
        val line = WirelessConnectionTrace.failure(java.io.IOException(
            "LocalOnlyHotspot reported an invalid BSSID: 02:1A:2b:3c:4D:5e\nretry"))
        assertTrue(line.startsWith("failureClass=IOException message=\""))
        assertTrue(line.contains("<mac>"))
        assertFalse(line.contains("02:1A"))
        assertFalse(line.contains("\n"))
    }

    @Test fun `a failure without a message keeps only its class and long messages are cut`() {
        assertEquals("failureClass=IllegalStateException", WirelessConnectionTrace.failure(IllegalStateException()))
        val long = WirelessConnectionTrace.failure(RuntimeException("x".repeat(500)))
        assertTrue(long.length < 260)
    }
}
