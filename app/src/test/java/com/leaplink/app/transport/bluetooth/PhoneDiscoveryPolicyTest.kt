package com.leaplink.app.transport.bluetooth

import com.leaplink.app.protocol.ProtocolKind
import org.junit.Assert.*
import org.junit.Test

class PhoneDiscoveryPolicyTest {
    private fun phone(id: String, connected: Boolean, bonded: Boolean = true) =
        BluetoothPhone(id, "Telefone", ProtocolKind.ANDROID_AUTO, bonded, connected)
    @Test fun singleConnectedCarBondCanStartWithoutALeapLinkRecord() {
        val current = phone("one", true)
        assertEquals(current, PhoneDiscoveryPolicy.autoCandidate(listOf(phone("old", false), current)))
    }
    @Test fun ambiguityAndStoredBondsWithoutPresenceNeverChooseAPhone() {
        assertNull(PhoneDiscoveryPolicy.autoCandidate(listOf(phone("one", true), phone("two", true))))
        assertNull(PhoneDiscoveryPolicy.autoCandidate(listOf(phone("one", false))))
        assertNull(PhoneDiscoveryPolicy.autoCandidate(listOf(phone("one", true, false))))
    }
    @Test fun customNamesUsePhoneClassOrIapServiceAndExcludeOtherBluetoothEquipment() {
        assertTrue(PhoneDiscoveryPolicy.isPhone(0x200, "Meu aparelho", emptySet()))
        assertTrue(PhoneDiscoveryPolicy.isPhone(null, "Outro nome", setOf(PhoneDiscoveryPolicy.IAP2_SERVICE)))
        assertFalse(PhoneDiscoveryPolicy.isPhone(0x400, "Caixa de som", emptySet()))
        assertFalse(PhoneDiscoveryPolicy.isPhone(0x500, "Teclado", emptySet()))
        assertEquals(ProtocolKind.CARPLAY, PhoneDiscoveryPolicy.protocol("Outro nome", setOf(PhoneDiscoveryPolicy.IAP2_SERVICE)))
    }
}
