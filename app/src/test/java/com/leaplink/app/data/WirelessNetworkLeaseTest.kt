package com.leaplink.app.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.preferencesOf
import com.leaplink.app.transport.bluetooth.AndroidAutoP2pLease
import com.leaplink.app.transport.usb.carplay.iap2.Iap2WirelessSecurity
import com.leaplink.app.transport.usb.carplay.wireless.WirelessHotspotBackend
import com.leaplink.app.transport.usb.carplay.wireless.WirelessHotspotInfo
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress

class WirelessNetworkLeaseTest {
    private class Store(initial: Preferences = emptyPreferences()) : DataStore<Preferences> {
        private val state = MutableStateFlow(initial)
        override val data: Flow<Preferences> = state
        var writes = 0
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
            writes++
            return transform(state.value).also { state.value = it }
        }
    }

    private fun prefs(store: Store): AppPreferences =
        AppPreferences::class.java.getDeclaredConstructor(DataStore::class.java).apply {
            isAccessible = true
        }.newInstance(store)

    private fun network(ssid: String = "DIRECT-ab-LeapLink", password: String = "testpass123",
        bssid: String? = "12:34:56:78:9A:BC", iface: String? = "p2p0", mhz: Int? = 5180,
        security: Iap2WirelessSecurity = Iap2WirelessSecurity.WPA_WPA2) = WirelessHotspotInfo(
        ssid, password, security, 36, mhz, bssid, iface,
        InetAddress.getByName("192.168.49.1"), "5 GHz", WirelessHotspotBackend.LOCAL_ONLY_HOTSPOT,
    )

    @Test fun liveNetworkOverridesEveryAdvertisedFieldWithoutWritingDataStore() = runBlocking {
        val store = Store()
        val prefs = prefs(store)
        val lease = AndroidAutoP2pLease(prefs)
        lease.install(network())
        assertEquals("wpp", prefs.directTransport.first())
        assertEquals("DIRECT-ab-LeapLink", prefs.hotspotSsid.first())
        assertEquals("testpass123", prefs.hotspotPassword.first())
        assertEquals("12:34:56:78:9A:BC", prefs.wppBssid.first())
        assertEquals("p2p0", prefs.wppApInterface.first())
        assertEquals(5180, prefs.wppChannelMhz.first())
        lease.restore()
        assertEquals("usb", prefs.directTransport.first())
        assertEquals(0, store.writes)
    }

    @Test fun processRestartNeverRestoresDeadP2pEvenWithLegacyWppPreference() = runBlocking {
        val store = Store(preferencesOf(AppPreferences.DIRECT_TRANSPORT to "wpp"))
        AndroidAutoP2pLease(prefs(store)).install(network())
        assertEquals("usb", prefs(store).directTransport.first())
        assertEquals(0, store.writes)
    }

    @Test fun staleTeardownCannotClearReplacementWithIdenticalCredentials() = runBlocking {
        val prefs = prefs(Store())
        val old = prefs.installWirelessNetwork("DIRECT-ab", "testpass123", "12:34:56:78:9A:BC", "p2p0", 5180)
        prefs.restoreWirelessNetwork(old)
        val replacement = prefs.installWirelessNetwork("DIRECT-ab", "testpass123", "12:34:56:78:9A:BC", "p2p0", 5180)
        assertEquals(old, replacement)
        assertNotSame(old, replacement)
        prefs.restoreWirelessNetwork(old)
        assertEquals("wpp", prefs.directTransport.first())
        prefs.restoreWirelessNetwork(replacement)
        assertEquals("usb", prefs.directTransport.first())
    }

    @Test fun secondAttemptCannotOverwriteLiveNetworkAndRestoreIsIdempotent() = runBlocking {
        val prefs = prefs(Store())
        val first = AndroidAutoP2pLease(prefs)
        val second = AndroidAutoP2pLease(prefs)
        first.install(network())
        try { second.install(network("DIRECT-other")); fail("overlapping P2P lease accepted") }
        catch (_: IllegalStateException) { }
        second.restore()
        assertEquals("DIRECT-ab-LeapLink", prefs.hotspotSsid.first())
        first.restore()
        first.restore()
        assertEquals("usb", prefs.directTransport.first())
    }

    @Test fun invalidOrHiddenNetworkNeverActivatesWpp() = runBlocking {
        val invalid = listOf(network(bssid = null), network(bssid = "02:00:00:00:00:00"),
            network(iface = " "), network(mhz = 0), network(mhz = null),
            network(ssid = ""), network(ssid = "á".repeat(17)),
            network(password = "short"), network(password = "a".repeat(64)))
        for (info in invalid) {
            val store = Store()
            val prefs = prefs(store)
            try { AndroidAutoP2pLease(prefs).install(info); fail("invalid network accepted") }
            catch (_: IllegalArgumentException) { }
            assertEquals("usb", prefs.directTransport.first())
            assertEquals(0, store.writes)
        }
    }
}
