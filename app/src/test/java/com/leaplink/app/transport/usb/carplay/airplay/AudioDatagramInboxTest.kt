package com.leaplink.app.transport.usb.carplay.airplay

import org.junit.Assert.*
import org.junit.Test

class AudioDatagramInboxTest {
    private var now = 0L
    private fun inbox(count: Int = 2, bytes: Int = 10) = AudioDatagramInbox(600_000_000L,
        maxPackets = count, maxBytes = bytes, nowNanos = { now })
    @Test fun stalledConsumerCannotGrowUnbounded() {
        val queue = inbox()
        repeat(10) { queue.offer(byteArrayOf(it.toByte()), now) }
        assertEquals(2, queue.pendingPackets)
        assertEquals(8L, queue.overflowDropped)
        assertEquals(8.toByte(), queue.take(0)!!.bytes.single())
        assertEquals(9.toByte(), queue.take(0)!!.bytes.single())
    }
    @Test fun byteLimitAppliesBeforePacketCount() {
        val queue = inbox(count = 64, bytes = 6)
        repeat(3) { queue.offer(ByteArray(3) { it.toByte() }, now) }
        assertEquals(2, queue.pendingPackets)
        assertEquals(1L, queue.overflowDropped)
    }
    @Test fun tooLargeDatagramDoesNotEvictUsefulAudio() {
        val queue = inbox(bytes = 6)
        assertTrue(queue.offer(byteArrayOf(9), now))
        assertFalse(queue.offer(ByteArray(7), now))
        assertEquals(9.toByte(), queue.take(0)!!.bytes.single())
    }
    @Test fun staleAudioIsCountedAndNeverDelivered() {
        val queue = inbox()
        queue.offer(byteArrayOf(1), now)
        now = 600_000_001L
        queue.offer(byteArrayOf(2), now)
        assertEquals(2.toByte(), queue.take(0)!!.bytes.single())
        assertEquals(1L, queue.staleDropped)
    }
    @Test fun closingDiscardsBacklogAndRejectsLaterOffers() {
        val queue = inbox()
        queue.offer(byteArrayOf(1), now)
        queue.close()
        assertNull(queue.take(0))
        assertFalse(queue.offer(byteArrayOf(2), now))
    }
}
