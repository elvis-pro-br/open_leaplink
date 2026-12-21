package com.leaplink.app.transport.usb.carplay.airplay

import org.junit.Assert.*
import org.junit.Test

class StartupStabilityGateTest {
    private fun ms(value: Long) = value * 1_000_000L
    private fun gate() = StartupStabilityGate("t", stallMs = 1_000L, onDiagnostic = {}, nowNanos = { 0L })

    @Test fun releasesAfter1500MsWithoutLoss() {
        val gate = gate()
        var sequence = 0
        var t = 0L
        while (t < 1_500L) { assertFalse(gate.admit(ms(t), sequence++)); t += 20 }
        assertTrue(gate.admit(ms(1_500L), sequence++))
        assertTrue(gate.released)
    }

    @Test fun sequenceGapRestartsTheCount() {
        val gate = gate()
        var sequence = 0
        var t = 0L
        while (t < 1_000L) { assertFalse(gate.admit(ms(t), sequence++)); t += 20 }
        sequence += 7 // perdeu 7 pacotes: a contagem recomeça em t = 1000
        while (t < 2_500L) { assertFalse(gate.admit(ms(t), sequence++)); t += 20 }
        assertTrue(gate.admit(ms(2_500L), sequence))
    }

    @Test fun stallRestartsTheCountAndCeilingReleases() {
        val gate = gate()
        assertFalse(gate.admit(ms(0)))
        var t = 0L
        while (t + 1_100 < StartupStabilityGate.MAX_WAIT_MS) { t += 1_100; assertFalse(gate.admit(ms(t))) }
        assertTrue(gate.admit(ms(StartupStabilityGate.MAX_WAIT_MS)))
    }

    @Test fun staysReleased() {
        val gate = gate()
        var sequence = 0
        var t = 0L
        while (t < 1_500L) { gate.admit(ms(t), sequence++); t += 20 }
        assertTrue(gate.admit(ms(1_500), sequence++))
        // Depois de liberado, nem travada nem buraco na sequência fecham o portão.
        assertTrue(gate.admit(ms(9_000), 50))
    }
}
