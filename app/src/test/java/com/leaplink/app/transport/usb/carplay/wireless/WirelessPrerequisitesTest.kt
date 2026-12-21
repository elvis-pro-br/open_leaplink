package com.leaplink.app.transport.usb.carplay.wireless

import org.junit.Assert.*
import org.junit.Test

class WirelessPrerequisitesTest {
    @Test fun `Android 11 and 12 require precise location for the hotspot`() {
        assertEquals(WirelessPrerequisites.Issue.PRECISE_LOCATION, WirelessPrerequisites.issue(30, false, false))
        assertNull(WirelessPrerequisites.issue(30, true, false))
    }
    @Test fun `Android 13 or newer requires nearby devices instead`() {
        assertEquals(WirelessPrerequisites.Issue.NEARBY_DEVICES, WirelessPrerequisites.issue(33, false, false))
        assertNull(WirelessPrerequisites.issue(33, true, false))
    }
    @Test fun `manual hotspot has no requirements`() {
        assertNull(WirelessPrerequisites.issue(30, false, true))
    }
}
