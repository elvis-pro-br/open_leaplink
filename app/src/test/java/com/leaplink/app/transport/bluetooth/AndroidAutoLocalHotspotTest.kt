package com.leaplink.app.transport.bluetooth

import com.leaplink.app.transport.usb.carplay.iap2.Iap2WirelessSecurity
import com.leaplink.app.transport.usb.carplay.wireless.WirelessHotspotBackend
import com.leaplink.app.transport.usb.carplay.wireless.WirelessHotspotInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress

/** Android Auto sem fio pelo hotspot local, como no CarPlay (19/10/2026). */
class AndroidAutoLocalHotspotTest {
    private fun info(backend: WirelessHotspotBackend, band: String, mhz: Int?) = WirelessHotspotInfo(
        ssid = "AndroidShare_1234", passphrase = "abcdefgh12", security = Iap2WirelessSecurity.WPA_WPA2,
        channel = 1, frequencyMHz = mhz, bssid = "aa:bb:cc:dd:ee:ff", interfaceName = "wlan1",
        hostAddress = InetAddress.getByName("192.168.43.1"), bandLabel = band, backend = backend,
    )

    @Test fun `an unread local hotspot channel advertises the whole 2_4 GHz band`() {
        val channels = AndroidAutoP2pLease.supportedChannelsMhz(info(WirelessHotspotBackend.LOCAL_ONLY_HOTSPOT, "2.4 GHz", null))
        assertEquals((0..10).map { 2412 + it * 5 }, channels)
        assertEquals(2412, channels.first())
        assertEquals(2462, channels.last())
    }

    @Test fun `a known frequency is advertised alone`() {
        assertEquals(listOf(2437), AndroidAutoP2pLease.supportedChannelsMhz(info(WirelessHotspotBackend.LOCAL_ONLY_HOTSPOT, "2.4 GHz", 2437)))
    }

    @Test fun `the local hotspot is the only Android Auto network and the handshake uses the live channel list`() {
        val control = projectFile("app/src/main/java/com/leaplink/app/transport/bluetooth/AaWirelessBtControl.kt").readText()
        assertTrue(control.contains("prefs.wppLiveChannelsMhz.first().ifEmpty { apChannelsMhz(prefs.wppChannelMhz.first()) }"))
        val vm = projectFile("app/src/main/java/com/leaplink/app/ui/projection/ProjectionViewModel.kt").readText()
        assertTrue(vm.contains("com.leaplink.app.transport.usb.carplay.wireless.LocalOnlyHotspotManager(getApplication())"))
        assertTrue(!vm.contains("WifiP2pGroupManager"))
    }

    private fun projectFile(path: String): File {
        var dir = File(System.getProperty("user.dir") ?: error("user.dir unavailable"))
        repeat(8) {
            val candidate = File(dir, path)
            if (candidate.isFile) return candidate
            dir = dir.parentFile ?: return@repeat
        }
        error("Could not locate $path")
    }
}
