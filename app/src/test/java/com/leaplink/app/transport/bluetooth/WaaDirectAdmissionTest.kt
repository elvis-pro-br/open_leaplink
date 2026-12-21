package com.leaplink.app.transport.bluetooth

import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class WaaDirectAdmissionTest {
    // Install ownership without starting Android's hardware advertiser in a JVM test.
    private val admission = AaWirelessBtControl::class.java.getDeclaredField("sessionAdmission").apply {
        isAccessible = true
    }.get(AaWirelessBtControl) as WppSessionAdmission

    @After fun clear() {
        val token = admission.installSession("usb")
        admission.clearSession(token)
        AaWirelessBtControl.selectedBluetoothAddress = null
        AaWirelessBtControl.lastValidatedBluetoothAddress = null
    }

    @Test fun listenerRequiresSelectedPhoneAndSuccessfulBluetoothHandshake() {
        admission.installSession("wpp", "p2p0")
        assertFalse(AaWirelessBtControl.admitsDirectConnection("p2p0"))
        AaWirelessBtControl.selectedBluetoothAddress = "12:34:56:78:9A:BC"
        assertFalse(AaWirelessBtControl.admitsDirectConnection("p2p0"))
        AaWirelessBtControl.lastValidatedBluetoothAddress = "12:34:56:78:9A:BD"
        assertFalse(AaWirelessBtControl.admitsDirectConnection("p2p0"))
        AaWirelessBtControl.lastValidatedBluetoothAddress = "12:34:56:78:9a:bc"
        assertTrue(AaWirelessBtControl.admitsDirectConnection("p2p0"))
    }

    @Test fun wrongInterfaceOrRetiredOwnerCannotAdmitTcp() {
        val owner = admission.installSession("wpp", "p2p0")
        AaWirelessBtControl.selectedBluetoothAddress = "12:34:56:78:9A:BC"
        AaWirelessBtControl.lastValidatedBluetoothAddress = "12:34:56:78:9A:BC"
        assertFalse(AaWirelessBtControl.admitsDirectConnection("wlan0"))
        assertTrue(AaWirelessBtControl.admitsDirectConnection("p2p0"))
        admission.clearSession(owner)
        assertFalse(AaWirelessBtControl.admitsDirectConnection("p2p0"))
        admission.installSession("usb")
        assertFalse(AaWirelessBtControl.admitsDirectConnection("p2p0"))
    }
}
