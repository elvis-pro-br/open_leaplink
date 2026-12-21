package com.leaplink.app.video

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidAutoResolutionTest {
    @After fun reset() = AndroidAutoResolution.update(AndroidAutoResolution.AUTO)

    @Test fun `automatic keeps the decodable resolution and negotiation`() {
        AndroidAutoResolution.update(AndroidAutoResolution.AUTO)
        assertEquals("1440p", AndroidAutoResolution.resolutionFor("1440p"))
        assertTrue(AndroidAutoResolution.autoNegotiate(saved = true))
    }

    @Test fun `a chosen resolution is the ceiling and still negotiates`() {
        AndroidAutoResolution.update(AndroidAutoResolution.FULL_HD)
        assertEquals("1080p", AndroidAutoResolution.resolutionFor("1440p"))
        assertTrue(AndroidAutoResolution.autoNegotiate(saved = true))
    }

    @Test fun `a chosen resolution never passes what the head unit decodes`() {
        AndroidAutoResolution.update(AndroidAutoResolution.QHD)
        assertEquals("1080p", AndroidAutoResolution.resolutionFor("1080p"))
    }
}
