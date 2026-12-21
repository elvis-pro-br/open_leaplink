package com.leaplink.app.transport.aasdk

import com.leaplink.app.transport.usb.carplay.airplay.StartupStabilityGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AaWirelessStartupGateTest {
    private fun ms(value: Long) = value * 1_000_000L
    private var keyframes = 0
    private fun gate() = AaWirelessStartupGate(onDiagnostic = {}, onKeyframeNeeded = { keyframes++ }, nowNanos = { 0L })

    @Test fun videoReleasesAfter1500MsWithoutStallAndAsksForKeyframe() {
        val gate = gate()
        var t = 0L
        while (t < 1_500L) { assertFalse(gate.admitVideo(ms(t))); t += 33 }
        assertTrue(gate.admitVideo(ms(1_500L)))
        assertTrue(gate.released)
        assertEquals(1, keyframes)
    }

    @Test fun stallRestartsTheCountAndCeilingReleases() {
        val gate = gate()
        assertFalse(gate.admitVideo(ms(0)))
        var t = 0L
        val step = AaWirelessStartupGate.VIDEO_STALL_MS + 100
        while (t + step < StartupStabilityGate.MAX_WAIT_MS) { t += step; assertFalse(gate.admitVideo(ms(t))) }
        assertTrue(gate.admitVideo(ms(StartupStabilityGate.MAX_WAIT_MS)))
    }

    @Test fun stableMusicReleasesVideoToo() {
        val gate = gate()
        assertFalse(gate.admitVideo(ms(0)))
        var t = 0L
        while (t < 1_500L) { assertFalse(gate.admitMusic(ms(t))); t += 20 }
        assertTrue(gate.admitMusic(ms(1_500L)))
        assertTrue(gate.admitVideo(ms(1_510L)))
        assertEquals(1, keyframes)
    }

    @Test fun musicAfterReleasePlaysAtOnce() {
        val gate = gate()
        var t = 0L
        while (t <= 1_600L) { gate.admitVideo(ms(t)); t += 33 }
        assertTrue(gate.released)
        // A primeira música da sessão, minutos depois: nada do começo é descartado.
        assertTrue(gate.admitMusic(ms(300_000L)))
    }

    @Test fun musicRestartIsNotAStall() {
        val gate = gate()
        var t = 0L
        while (t < 800L) { assertFalse(gate.admitMusic(ms(t))); t += 20 }
        gate.musicStopped()
        // Recomeça 2 s depois: medida nova, sem perda; libera 1500 ms depois do recomeço.
        t = 2_800L
        while (t < 4_300L) { assertFalse(gate.admitMusic(ms(t))); t += 20 }
        assertTrue(gate.admitMusic(ms(4_300L)))
        assertEquals(0, keyframes)
    }
}
