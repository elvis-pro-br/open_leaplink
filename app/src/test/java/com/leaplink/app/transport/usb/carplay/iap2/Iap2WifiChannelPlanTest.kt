package com.leaplink.app.transport.usb.carplay.iap2

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Iap2WifiChannelPlanTest {
    @Test fun `channel zero first then the guesses every fifteen seconds`() {
        val plan = Iap2WifiChannelPlan(Iap2WifiChannelPlan.guessesStartingAt(6))
        assertEquals(listOf(0, 6, 11, 1, 6, 11, 1), plan.steps)
        plan.start(1_000)
        assertEquals(0, plan.channel)
        assertFalse(plan.advanceIfDue(30_999))
        assertTrue(plan.advanceIfDue(31_000))
        assertEquals(1, plan.attempt)
        assertEquals(6, plan.channel)
        assertEquals(15_000, plan.millisUntilNext(31_000))
        assertTrue(plan.advanceIfDue(46_000))
        assertEquals(11, plan.channel)
        assertEquals(120_000, plan.totalMillis)
    }

    @Test fun `stops changing once the iPhone shows up and at the last step`() {
        val plan = Iap2WifiChannelPlan(listOf(1, 6, 11), rounds = 1)
        assertNull(plan.millisUntilNext(0))
        plan.start(0)
        plan.settle()
        assertFalse(plan.advanceIfDue(100_000))
        assertEquals(0, plan.channel)

        val last = Iap2WifiChannelPlan(listOf(1), rounds = 1)
        last.start(0)
        assertTrue(last.advanceIfDue(30_000))
        assertNull(last.millisUntilNext(1_000_000))
        assertFalse(last.advanceIfDue(1_000_000))
    }
}
