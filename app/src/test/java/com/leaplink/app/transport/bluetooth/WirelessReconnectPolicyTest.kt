package com.leaplink.app.transport.bluetooth

import com.leaplink.app.data.WirelessPhone
import com.leaplink.app.protocol.ProtocolKind
import org.junit.Assert.*
import org.junit.Test

class WirelessReconnectPolicyTest {
    private fun phone(id: Int, blue: Boolean = true, protocol: ProtocolKind = ProtocolKind.CARPLAY) =
        BluetoothPhone("AA:BB:CC:DD:EE:%02X".format(id), "Phone $id", protocol, true, blue)
    private fun saved(id: Int, protocol: ProtocolKind = ProtocolKind.CARPLAY) =
        WirelessPhone(phone(id).address, phone(id).name, protocol, id.toLong())

    @Test fun twoBluePhonesPreferMostRecentlyProjectedNotDiscoveryOrder() {
        assertEquals(phone(2), WirelessReconnectPolicy().select(listOf(saved(2), saved(1)), listOf(phone(1), phone(2)), 0))
    }
    @Test fun disconnectedFirstPhoneImmediatelyFallsThroughToNextBlueAcrossProtocols() {
        val android = phone(2, protocol = ProtocolKind.ANDROID_AUTO)
        assertEquals(android, WirelessReconnectPolicy().select(listOf(saved(1), saved(2, ProtocolKind.ANDROID_AUTO)), listOf(phone(1, false), android), 0))
    }
    @Test fun failedFirstAttemptLetsSecondBlueTryWithoutWaitingForFirstCooldown() {
        val policy = WirelessReconnectPolicy()
        policy.observe(listOf(phone(1), phone(2)))
        policy.failed(phone(1).address, 100)
        assertEquals(phone(2), policy.select(listOf(saved(1), saved(2)), listOf(phone(1), phone(2)), 101))
        assertEquals(phone(1), policy.select(listOf(saved(1), saved(2)), listOf(phone(1), phone(2)), 10_100))
    }
    @Test fun reconnectingBluetoothClearsFailureCooldownButRepeatedRefreshDoesNot() {
        val policy = WirelessReconnectPolicy()
        policy.observe(listOf(phone(1)))
        policy.failed(phone(1).address, 10)
        policy.observe(listOf(phone(1)))
        assertNull(policy.select(listOf(saved(1)), listOf(phone(1)), 11))
        policy.observe(listOf(phone(1, false)))
        policy.observe(listOf(phone(1)))
        assertEquals(phone(1), policy.select(listOf(saved(1)), listOf(phone(1)), 12))
    }
    @Test fun storedProjectionProtocolWinsOverRenamedPhonesIncompleteSdp() {
        val current = phone(1, protocol = ProtocolKind.ANDROID_AUTO)
        assertEquals(ProtocolKind.CARPLAY, WirelessReconnectPolicy().select(listOf(saved(1)), listOf(current), 0)?.protocol)
    }
    @Test fun firstUseCanAutomaticallySelectOnePresentBondButDoesNotGuessBetweenTwo() {
        val policy = WirelessReconnectPolicy()
        assertEquals(phone(1), policy.select(emptyList(), listOf(phone(1)), 0))
        assertNull(policy.select(emptyList(), listOf(phone(1), phone(2)), 0))
        assertNull(policy.select(listOf(saved(1)), listOf(phone(1, false), phone(2)), 0))
    }
    @Test fun storedBondAloneNeverCountsAsBlue() {
        assertNull(WirelessReconnectPolicy().select(listOf(saved(1)), listOf(phone(1, false)), 0))
        assertNull(WirelessReconnectPolicy().select(listOf(saved(1)), listOf(phone(1).copy(bonded = false)), 0))
    }
}
