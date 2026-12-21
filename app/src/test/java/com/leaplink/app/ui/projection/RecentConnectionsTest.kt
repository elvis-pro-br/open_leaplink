package com.leaplink.app.ui.projection

import com.leaplink.app.data.KnownUsbPhone
import com.leaplink.app.data.WirelessPhone
import com.leaplink.app.devices.ExternalDevice
import com.leaplink.app.protocol.ProtocolKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecentConnectionsTest {

    private val galaxy = KnownUsbPhone(
        phoneId = "R5CW90",
        friendlyName = "SAMSUNG_Android",
        lastConnectedMs = 3_000,
        modelLabel = "Galaxy A54 5G",
        protocol = ProtocolKind.ANDROID_AUTO,
    )
    private val pixel = WirelessPhone("AA:BB:CC:DD:EE:FF", "Pixel 8", ProtocolKind.ANDROID_AUTO, 2_000)
    private val iphone = ExternalDevice(
        id = "EC:0D:51:C9:5D:BA",
        name = "iPhone de Fernando",
        projects = ProtocolKind.CARPLAY,
        via = ProtocolKind.CARLINKIT,
        badge = "Pareado com o Carlinkit",
        lastConnectedMs = 4_000,
        online = false,
    )

    @Test fun `the three routes share one list, newest first`() {
        val list = RecentConnections.merge(listOf(galaxy), listOf(pixel), listOf(iphone))
        assertEquals(listOf(RecentRoute.ADAPTER, RecentRoute.CABLE, RecentRoute.WIRELESS), list.map { it.route })
    }

    @Test fun `each row says how it connected`() {
        val list = RecentConnections.merge(listOf(galaxy), listOf(pixel), emptyList())
        val cable = list.first { it.route == RecentRoute.CABLE }
        // O modelo informado pelo AA, não o nome cru do USB.
        assertEquals("Galaxy A54 5G", cable.name)
        assertTrue(cable.detail.startsWith("Android Auto pelo cabo · "))
        assertTrue(list.first { it.route == RecentRoute.WIRELESS }.detail.startsWith("Android Auto sem fio · "))
    }

    @Test fun `the dongle itself stays out and its phones follow its reach`() {
        val dongle = galaxy.copy(phoneId = "dongle", protocol = ProtocolKind.CARLINKIT)
        val list = RecentConnections.merge(listOf(dongle), emptyList(), listOf(iphone))
        assertEquals(listOf("adapter:${iphone.id}"), list.map { it.key })
        assertFalse(list.single().available)
    }

    @Test fun `rows without a date go last`() {
        val undated = iphone.copy(id = "11:22:33:44:55:66", lastConnectedMs = null)
        val list = RecentConnections.merge(listOf(galaxy), emptyList(), listOf(undated))
        assertEquals(RecentRoute.CABLE, list.first().route)
    }
}
