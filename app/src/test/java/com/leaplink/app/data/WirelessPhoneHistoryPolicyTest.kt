package com.leaplink.app.data

import com.leaplink.app.protocol.ProtocolKind
import org.junit.Assert.*
import org.junit.Test

class WirelessPhoneHistoryPolicyTest {
    private fun phone(id: Int, time: Long = id.toLong(), protocol: ProtocolKind = ProtocolKind.CARPLAY) =
        WirelessPhone("AA:BB:CC:DD:EE:%02X".format(id), "Phone $id", protocol, time)

    @Test fun legacyHistoryIsTrimmedToFiveMostRecentPhonesAcrossBothProtocols() {
        val history = (1..20).map { phone(it, protocol = if (it % 2 == 0) ProtocolKind.ANDROID_AUTO else ProtocolKind.CARPLAY) }
        assertEquals(listOf(20, 19, 18, 17, 16).map { phone(it).address }, WirelessPhoneHistoryPolicy.normalize(history).map { it.address })
    }
    @Test fun repeatedAddressKeepsNewestRecordBeforeTrimming() {
        val old = phone(1, 1).copy(address = phone(1).address.lowercase())
        val newest = phone(1, 99).copy(name = "Renamed")
        val result = WirelessPhoneHistoryPolicy.normalize(listOf(old, phone(2), newest))
        assertEquals(2, result.size)
        assertEquals(newest, result.first())
    }
    @Test fun successfulProjectionMovesExistingPhoneToTopWithoutDuplicate() {
        val result = WirelessPhoneHistoryPolicy.record((1..5).map { phone(it) }, phone(2).address.lowercase(), "", ProtocolKind.ANDROID_AUTO, 100)
        assertEquals(phone(2).address, result.first().address)
        assertEquals("Phone 2", result.first().name)
        assertEquals(ProtocolKind.ANDROID_AUTO, result.first().protocol)
        assertEquals(5, result.map { it.address }.distinct().size)
    }
    @Test fun sixthConfirmedPhoneEvictsOldestOnly() {
        val history = (5 downTo 1).map { phone(it) }
        val result = WirelessPhoneHistoryPolicy.record(history, phone(6).address, "Phone 6", ProtocolKind.CARPLAY, 100)
        assertEquals(listOf(6, 5, 4, 3, 2).map { phone(it).address }, result.map { it.address })
    }
    @Test fun backwardsVehicleClockStillKeepsLatestProjectionFirstAfterReload() {
        val result = WirelessPhoneHistoryPolicy.record(listOf(phone(1, 5000)), phone(2).address, "Phone 2", ProtocolKind.CARPLAY, 0)
        assertEquals(phone(2).address, WirelessPhoneHistoryPolicy.normalize(result).first().address)
        assertTrue(result.first().lastConnectedMs > 5000)
    }
    @Test fun corruptAddressAndNonWirelessProtocolDoNotOccupySlots() {
        assertEquals(listOf(phone(1)), WirelessPhoneHistoryPolicy.normalize(listOf(
            phone(2).copy(address = "invalid"), phone(3, protocol = ProtocolKind.CARLINKIT), phone(1))))
    }
}
