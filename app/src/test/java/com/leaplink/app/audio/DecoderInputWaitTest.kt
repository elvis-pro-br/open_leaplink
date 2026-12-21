package com.leaplink.app.audio

import org.junit.Assert.*
import org.junit.Test

class DecoderInputWaitTest {
    @Test fun drainingFreesInputWithoutDroppingThePacket() {
        var free = false
        var drains = 0
        val result = DecoderInputWait.acquire({ true }, { if (free) 3 else -1 },
            { drains++; free = true }, { 0L })
        assertEquals(3, result)
        assertEquals(1, drains)
    }
    @Test fun slowDecoderHasOneDrainAndAtMostTheHundredMillisecondBudget() {
        var clock = 0L
        var drains = 0
        var attempts = 0
        val result = DecoderInputWait.acquire({ true }, { attempts++; clock += 10_000_000; -1 },
            { drains++ }, { clock })
        assertEquals(-1, result)
        assertEquals(1, drains)
        assertEquals(10, attempts)
        assertEquals(100_000_000L, clock)
    }
    @Test fun cancellationAfterDrainDoesNotTouchTheCodecAgain() {
        var running = true
        var attempts = 0
        val result = DecoderInputWait.acquire({ running }, { attempts++; -1 }, { running = false }, { 0L })
        assertEquals(-1, result)
        assertEquals(1, attempts)
    }
}
