package com.leaplink.app.audio

import org.junit.Assert.*
import org.junit.Test

class CommunicationModeLeasesTest {
    private class Stack {
        var ours = 0
        var native: Int? = null
        val requests = mutableListOf<Int>()
        val leases = CommunicationModeLeases({ native ?: ours }, { requests += it; ours = it })
    }
    @Test fun `native call masking our request does not leave it behind after release`() {
        val stack = Stack()
        val lease = stack.leases.acquire {}
        assertEquals(3, stack.ours)
        stack.native = 2
        lease.close()
        assertEquals(0, stack.ours)
        assertEquals(2, stack.native)
        stack.native = null
        assertEquals(0, stack.ours)
        assertEquals(listOf(3, 0), stack.requests)
    }
    @Test fun `output and capture leases release only after both close`() {
        val stack = Stack()
        val output = stack.leases.acquire {}
        val capture = stack.leases.acquire {}
        output.close(); output.close()
        assertEquals(listOf(3), stack.requests)
        capture.close()
        assertEquals(listOf(3, 0), stack.requests)
    }
    @Test fun `preexisting native in call is never restored with a privileged request`() {
        val stack = Stack().apply { native = 2 }
        stack.leases.acquire {}.close()
        assertEquals(listOf(3, 0), stack.requests)
        assertEquals(2, stack.native)
    }
    @Test fun `another communication owner remains after our request is withdrawn`() {
        val stack = Stack().apply { native = 3 }
        stack.leases.acquire {}.close()
        assertEquals(3, stack.native)
        assertEquals(0, stack.ours)
    }
    @Test fun `denied mode acquisition does not restore or disturb another owner`() {
        val requests = mutableListOf<Int>()
        val controller = CommunicationModeLeases({ 2 }, { requests += it; throw SecurityException() })
        controller.acquire {}.close()
        assertEquals(listOf(3), requests)
    }
}
