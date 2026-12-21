package com.leaplink.app.carlinkit

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CarlinkitPlugTrackerTest {

    private var now = 0L
    private val plug = CarlinkitPlugTracker(newPlugAbsenceMs = 15_000, clock = { now })

    @Test fun `the watchdog reset is the same plug`() {
        plug.present()
        plug.probed = true
        // Ciclo medido no emulador: some por ~4 s a cada ~12 s, indefinidamente.
        repeat(10) {
            now += 10_000
            plug.absent()
            now += 4_000
            plug.present()
            assertTrue(plug.probed)
        }
    }

    @Test fun `a real unplug rearms the probe`() {
        plug.present()
        plug.probed = true
        plug.absent()
        now += 20_000
        plug.present()
        assertFalse(plug.probed)
    }

    @Test fun `repeated absence reports keep the first instant`() {
        plug.probed = true
        plug.absent()
        now += 10_000
        plug.absent()
        now += 6_000
        plug.present()
        assertFalse(plug.probed)
    }
}
