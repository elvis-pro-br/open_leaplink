package com.leaplink.app.transport.usb.carplay.airplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CarPlayClusterMapConfigTest {
    @Test fun `the dashboard map is the square the C10 panel shows`() {
        val config = CarPlayClusterProbe.mapConfig()
        assertEquals(720, config.widthPixels)
        assertEquals(720, config.heightPixels)
        assertEquals(0, config.primaryInputDevice)
        assertEquals(CarPlayClusterProbe.MAP_URL, config.initialUrl)
    }

    @Test fun `the map keeps room for the maneuver card and the status bar`() {
        val safe = CarPlayClusterProbe.mapConfig().safeArea!!
        assertTrue(safe.top > 0)
        assertTrue(safe.bottom > 0)
        assertEquals(true, CarPlayClusterProbe.mapConfig().safeAreaDrawOutside)
    }
}
