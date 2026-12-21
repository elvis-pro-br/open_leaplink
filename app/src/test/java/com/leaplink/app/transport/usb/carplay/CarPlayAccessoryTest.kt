package com.leaplink.app.transport.usb.carplay

import com.leaplink.app.transport.usb.carplay.airplay.AirPlayIdentity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** O que a central diz ao iPhone sobre si, alinhado ao DiPlay (comparação de 11/10). */
class CarPlayAccessoryTest {

    private fun identity(seed: Int) = AirPlayIdentity(
        privateKey = ByteArray(32) { seed.toByte() },
        publicKey = ByteArray(32) { (seed + it).toByte() },
        pairingId = "pairing-$seed",
    )

    @Test fun sourceVersionIsTheOneDiPlayShips() {
        assertEquals("950.7.1", CarPlayAccessory.SOURCE_VERSION)
    }

    /** Mesma conta do `DiPlayBootstrap.deviceId`: SHA-256 da chave, 6 bytes, bit local. */
    @Test fun deviceIdIsDerivedFromTheAirPlayKeyLikeDiPlay() {
        val id = CarPlayAccessory.deviceIdFor(identity(1))
        assertTrue(id, Regex("^([0-9A-F]{2}:){5}[0-9A-F]{2}$").matches(id))
        val first = id.substring(0, 2).toInt(16)
        assertEquals("bit de endereço local administrado", 0x02, first and 0x03)
        assertEquals(id, CarPlayAccessory.deviceIdFor(identity(1)))
        assertNotEquals(id, CarPlayAccessory.deviceIdFor(identity(2)))
    }

    @Test fun airPlayConfigUsesTheGivenDeviceIdForInfoAndBluetoothLabel() {
        val config = CarPlayAccessory.airPlayConfig(1920, 720, deviceId = "02:11:22:33:44:55")
        assertEquals("02:11:22:33:44:55", config.deviceId)
        assertEquals("02:11:22:33:44:55", config.btMac)
    }

    @Test fun macStringIsLowercaseColonSeparated() {
        val mac = byteArrayOf(0xc6.toByte(), 0x5b, 0xac.toByte(), 0x29, 0xc4.toByte(), 0x9d.toByte())
        assertEquals("c6:5b:ac:29:c4:9d", CarPlayAccessory.macString(mac))
    }

    /** Sem fio limitado a Full HD, mantendo a proporção; o cabo segue até 2560×1440. */
    @Test fun wirelessVideoIsCappedAtFullHdKeepingTheAspect() {
        assertEquals(2560 to 1176, CarPlayAccessory.videoSizeFor(2560, 1176))
        assertEquals(1920 to 882, CarPlayAccessory.videoSizeFor(2560, 1176, wireless = true))
        assertEquals(1920 to 1080, CarPlayAccessory.videoSizeFor(2560, 1440, wireless = true))
        assertEquals(1340 to 800, CarPlayAccessory.videoSizeFor(1340, 800, wireless = true))
    }

    /** Como o DiPlay: o Bluetooth real vai no bluetoothIDs; sem ele, o deviceID. */
    @Test fun bluetoothIdsUseTheRealAdapterAddressWhenKnown() {
        val real = CarPlayAccessory.airPlayConfig(1920, 720, deviceId = "02:11:22:33:44:55", bluetoothAddress = "D4:5B:51:A9:11:37")
        assertEquals("D4:5B:51:A9:11:37", real.btMac)
        assertEquals("02:11:22:33:44:55", real.deviceId)
        assertTrue(CarPlayAccessory.isRealMac("D4:5B:51:A9:11:37"))
        assertTrue(!CarPlayAccessory.isRealMac("02:00:00:00:00:00"))
        assertTrue(!CarPlayAccessory.isRealMac("00:00:00:00:00:00"))
        assertTrue(!CarPlayAccessory.isRealMac("nada"))
    }

    @Test fun `hevc is off by default and reaches the info plist when asked`() {
        val plain = CarPlayAccessory.airPlayConfig(2560, 1176, deviceId = "02:11:22:33:44:55")
        assertEquals(false, plain.hevc)
        assertTrue("hevcInfo" !in com.leaplink.app.transport.usb.carplay.airplay.AirPlayInfoPlist.build(plain))
        val hevc = CarPlayAccessory.airPlayConfig(2560, 1176, deviceId = "02:11:22:33:44:55", hevc = true)
        assertTrue("hevcInfo" in com.leaplink.app.transport.usb.carplay.airplay.AirPlayInfoPlist.build(hevc))
    }

    @Test fun `hevc needs a hardware decoder`() {
        val hw = HevcSupport.Decoder("c2.qti.hevc.decoder", hardware = true)
        val sw = HevcSupport.Decoder("c2.android.hevc.decoder", hardware = false)
        assertTrue(HevcSupport.usable(true, listOf(sw, hw)))
        assertEquals(false, HevcSupport.usable(true, listOf(sw)))
        assertEquals(false, HevcSupport.usable(false, listOf(hw)))
        assertEquals(false, HevcSupport.isHardwareName("OMX.google.hevc.decoder"))
        assertTrue(HevcSupport.isHardwareName("c2.qti.hevc.decoder"))
    }
}
