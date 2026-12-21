// Portado do núcleo shared do DiPlay/xcertplay (GPL-3.0).
// Origem: network/P2pOwnershipTest.kt; ver docs/PORTING-CARPLAY.md.
package com.leaplink.app.transport.usb.carplay.wireless

import org.junit.Assert.*
import org.junit.Test

class P2pOwnershipTest {
    @Test fun reinstallWithoutPreferencesCanReclaimOnlyItsOwnNamespace() {
        val prefix = P2pOwnership.prefix("com.shihab.diplay", "device-user-signing-key-id")
        val ssid = prefix + "aB23"
        assertTrue(P2pOwnership.canReclaim(true, ssid, null, prefix))
        assertFalse(P2pOwnership.canReclaim(false, ssid, null, prefix))
        assertFalse(P2pOwnership.canReclaim(true, ssid, null, P2pOwnership.prefix("other.app", "device-user-signing-key-id")))
        assertFalse(P2pOwnership.canReclaim(true, ssid, null, P2pOwnership.prefix("com.shihab.diplay", "other-device")))
        assertTrue(ssid.length <= 32)
    }

    @Test fun legacyGroupNeedsExactRecordAndUnknownGroupsNeedExplicitReset() {
        val prefix = P2pOwnership.prefix("app", "id")
        assertTrue(P2pOwnership.canReclaim(true, "DIRECT-xcaB23", "DIRECT-xcaB23", prefix))
        assertFalse(P2pOwnership.canReclaim(true, "DIRECT-xcaB23", null, prefix))
        assertFalse(P2pOwnership.canReclaim(true, null, null, prefix))
        assertFalse(P2pOwnership.canReclaim(true, prefix + "", null, prefix))
        assertFalse(P2pOwnership.canReclaim(true, prefix + "aB23-extra", null, prefix))
    }

    @Test fun `a group with the LeapLink name is ours even without the record`() {
        val prefix = P2pOwnership.prefix("com.tencent.qqmusiccar", "id")
        val name = WirelessBootstrapPolicy.networkName("aBc12z")
        assertEquals("DIRECT-aB-LeapLink Direct Wi-Fiz", name)
        assertEquals("leaplink_name", P2pOwnership.reason(true, name, null, prefix))
        assertEquals("recorded", P2pOwnership.reason(true, name, name, prefix))
        assertNull("só o dono do grupo pode desfazê-lo", P2pOwnership.reason(false, name, null, prefix))
        assertNull(P2pOwnership.reason(true, "DIRECT-aB-Android_1234", null, prefix))
        assertNull(P2pOwnership.reason(true, name + "x", null, prefix))
    }
}
