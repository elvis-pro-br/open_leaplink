package com.leaplink.app.media

import org.junit.Assert.assertEquals
import org.junit.Test

class PanelThrottleTest {
    private var now = 5_000L
    private val throttle = PanelThrottle({ now })

    @Test fun `the first piece goes at once and the rest in one refresh 600 ms later`() {
        assertEquals(0L, throttle.delayFor())
        now += 100
        assertEquals(500L, throttle.delayFor())
        now += 300
        assertEquals("o que chega na janela não a adia", 200L, throttle.delayFor())
        now += 200
        assertEquals("passada a janela, de novo na hora", 0L, throttle.delayFor())
    }

    @Test fun `reset opens a new window`() {
        throttle.delayFor()
        now += 100
        throttle.reset()
        assertEquals(0L, throttle.delayFor())
    }
}
