package com.leaplink.app.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkLossWindowTest {
    @Test fun `video loss uses the last ten seconds`() {
        val w = LinkLossWindow()
        for (s in 0..10) w.add(framesReceived = s * 30L, framesDropped = if (s == 10) 9 else 0, audioDropMs = 0, rebuffers = 0)
        assertTrue(w.full)
        assertEquals(3f, w.videoDropPct(), 0.01f)
    }

    @Test fun `audio loss is dropped music over the window time`() {
        val w = LinkLossWindow()
        for (s in 0..10) w.add(s * 30L, 0, audioDropMs = s * 50L, rebuffers = 0)
        assertEquals(5f, w.audioDropPct(), 0.01f)
        assertEquals(5f, w.lossPct(), 0.01f)
    }

    @Test fun `a new decoder restarts the window`() {
        val w = LinkLossWindow()
        for (s in 0..10) w.add(1000L + s, 0, 0, 0)
        w.add(5, 0, 0, 0)
        assertFalse(w.full)
    }
}
