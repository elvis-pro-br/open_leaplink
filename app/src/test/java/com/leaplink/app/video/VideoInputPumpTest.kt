package com.leaplink.app.video

import org.junit.Assert.*
import org.junit.Test

class VideoInputPumpTest {
    private val ms = 1_000_000L

    @Test fun transientInputStarvationRetriesAndKeepsTheFrame() {
        var now = 20 * ms
        val timeouts = mutableListOf<Long>()
        val index = VideoInputPump.acquire(0L, 150 * ms, { true }, { timeout ->
            timeouts += timeout
            now += timeout * 1000
            if (timeouts.size == 3) 7 else -1
        }, { now })
        assertEquals(7, index)
        assertEquals(listOf(10_000L, 10_000L, 10_000L), timeouts)
    }

    @Test fun inputWaitUsesOnlyTheAgeBudgetLeftAfterQueuing() {
        var now = 145 * ms
        val timeouts = mutableListOf<Long>()
        val result = VideoInputPump.acquire(0L, 150 * ms, { true }, { timeout ->
            timeouts += timeout; now += timeout * 1000; -1
        }, { now })
        assertEquals(-1, result)
        assertEquals(listOf(5_000L), timeouts)
        assertEquals(150 * ms, now)
    }

    @Test fun expiredFramesNeverEnterTheNativeWait() {
        val index = VideoInputPump.acquire(0L, 150 * ms, { true }, { fail("stale frame waited"); 0 }, { 150 * ms })
        assertEquals(-1, index)
    }

    @Test fun cancellationStopsRetriesAfterTheCurrentTenMillisecondSlice() {
        var running = true
        var now = 0L
        var calls = 0
        val index = VideoInputPump.acquire(0L, 150 * ms, { running }, { timeout ->
            calls++; now += timeout * 1000; running = false; -1
        }, { now })
        assertEquals(-1, index)
        assertEquals(1, calls)
        assertEquals(10 * ms, now)
    }

    @Test fun absentIngressTimeStillHasABoundedWait() {
        var now = 1_000 * ms
        val index = VideoInputPump.acquire(null, 150 * ms, { true }, { timeout -> now += timeout * 1000; -1 }, { now })
        assertEquals(-1, index)
        assertEquals(1_150 * ms, now)
    }
}
