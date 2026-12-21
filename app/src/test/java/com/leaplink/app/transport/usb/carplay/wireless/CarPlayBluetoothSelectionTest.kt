package com.leaplink.app.transport.usb.carplay.wireless

import org.junit.Assert.*
import org.junit.Test

class CarPlayBluetoothSelectionTest {
    @Test fun renamedPhoneWithIapUuidIsSelectedAmongOtherPairedDevices() {
        assertEquals("phone", selectCarPlayBluetoothDevice(listOf(
            CarPlayBluetoothCandidate("headset", "Headphones", true, false),
            CarPlayBluetoothCandidate("phone", "Elvis", false, true))))
    }
    @Test fun singlePairedDeviceDoesNotNeedAnEnglishIphoneName() {
        assertEquals("phone", selectCarPlayBluetoothDevice(listOf(CarPlayBluetoothCandidate("phone", "手机", false, false))))
    }
    @Test fun ambiguousPhonesAreNeverChosenBySetIterationOrder() {
        assertNull(selectCarPlayBluetoothDevice(listOf(
            CarPlayBluetoothCandidate("first", "iPhone", false, true),
            CarPlayBluetoothCandidate("second", "iPhone", false, true))))
    }
}
