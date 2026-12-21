package com.leaplink.app.transport.usb.carplay.wireless

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Teste40: o canal do hotspot local de 2,4 GHz, lido ou em rodízio, e a segurança anunciada. */
class LocalHotspotChannelTest {
    @Test fun `without a radio reading each failed attempt announces the next channel`() {
        val seen = (1..4).map { LocalHotspotChannelGuess.current().also { LocalHotspotChannelGuess.advance() } }
        val start = LocalHotspotChannelGuess.CHANNELS.indexOf(seen[0])
        assertEquals((0..3).map { LocalHotspotChannelGuess.CHANNELS[(start + it) % 3] }, seen)
    }

    @Test fun `an nl80211 frequency in MHz is accepted as is`() {
        assertEquals(2437, LegacyHotspotRadio.decodeFrequency(2437, 6, "2.4 GHz"))
        assertEquals(2412, LegacyHotspotRadio.decodeFrequency(2412, 6, "2.4 GHz"))
        assertEquals(null, LegacyHotspotRadio.decodeFrequency(2400, 6, "2.4 GHz"))
    }

    @Test fun `the reader tries nl80211 before the legacy ioctl`() {
        val radio = projectFile("app/src/main/java/com/leaplink/app/transport/usb/carplay/wireless/LegacyHotspotRadio.kt").readText()
        assertTrue(radio.indexOf("queryNl80211(") < radio.indexOf("LegacyHotspotNative.query(interfaceName)"))
        val native = projectFile("app/src/main/cpp/local_hotspot_radio.c").readText()
        assertTrue(native.contains("Java_com_leaplink_app_transport_usb_carplay_wireless_LegacyHotspotNative_queryNl80211"))
    }

    @Test fun `a mixed WPA2 WPA3 hotspot is announced as WPA2 like the Carlinkit dongle`() {
        val manager = projectFile("app/src/main/java/com/leaplink/app/transport/usb/carplay/wireless/LocalOnlyHotspotManager.kt").readText()
        assertTrue(manager.contains("configuration.security == Iap2WirelessSecurity.WPA3_TRANSITION)\n                Iap2WirelessSecurity.WPA_WPA2"))
        assertTrue(manager.contains("security = advertisedSecurity,"))
    }

    @Test fun `the local hotspot is the default and the head unit hotspot option is gone`() {
        val prefs = projectFile("app/src/main/java/com/leaplink/app/transport/usb/carplay/wireless/CarPlayWirelessPreferences.kt").readText()
        assertTrue(prefs.contains("getBoolean(KEY_LOCAL_HOTSPOT, true)"))
        assertTrue(prefs.contains("val manualHotspot get() = false"))
        val settings = projectFile("app/src/main/java/com/leaplink/app/ui/settings/CarPlaySettings.kt").readText()
        assertTrue(settings.contains("Hotspot local do LeapLink (padrão)"))
        assertTrue(!settings.contains("Hotspot da central\""))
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
