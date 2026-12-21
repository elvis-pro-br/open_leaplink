package com.leaplink.app.transport.usb.carplay.wireless

import org.junit.Assert.*
import org.junit.Test

class BluetoothLinkCheckTest {
    @Test fun evenOneReceivedByteExcludesTheUnrealBluetoothProbe() {
        assertTrue(BluetoothLinkCheck.looksUnreal(4, 0))
        assertFalse(BluetoothLinkCheck.looksUnreal(4, 1))
        assertFalse(BluetoothLinkCheck.looksUnreal(50, 0))
    }
    @Test fun onlyInstantSuccessOnTheNonexistentServiceProvesAnUnusableAdapter() {
        assertTrue(BluetoothLinkCheck.controlProvesUnreal(true, 17))
        assertFalse(BluetoothLinkCheck.controlProvesUnreal(false, 4))
        assertFalse(BluetoothLinkCheck.controlProvesUnreal(true, 100))
    }
}
