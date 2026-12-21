package com.leaplink.app.transport.usb.carplay.airplay

import org.junit.Assert.*
import org.junit.Test

class RtpAudioReorderBufferTest {
    private var now = 0L
    private val delivered = mutableListOf<Int>()
    private fun buffer(limit: Int = 16) = RtpAudioReorderBuffer(
        deliver = { delivered += it.sequence }, nowNanos = { now }, maxPackets = limit)
    private fun packet(sequence: Int) = RtpAudioReorderBuffer.Packet(sequence,
        byteArrayOf(sequence.toByte()), sequence * 1024)
    @Test fun regularAudioIsDeliveredImmediatelyWithoutWaiting30Ms() {
        val buffer = buffer()
        for (seq in 1..5) buffer.offer(packet(seq))
        assertEquals(listOf(1, 2, 3, 4, 5), delivered)
        assertEquals(0L, buffer.missingPackets)
    }
    @Test fun shortReorderingRecoversTheOriginalOrder() {
        val buffer = buffer()
        buffer.offer(packet(10)); buffer.offer(packet(12))
        assertEquals(listOf(10), delivered)
        now = 20_000_000L
        buffer.offer(packet(11))
        assertEquals(listOf(10, 11, 12), delivered)
        assertEquals(0L, buffer.missingPackets)
    }
    @Test fun missingAudioDoesNotBlockTheStreamBeyondTheReorderDeadline() {
        val buffer = buffer()
        buffer.offer(packet(1)); buffer.offer(packet(3))
        now = 29_999_999L; buffer.poll()
        assertEquals(listOf(1), delivered)
        now = 30_000_000L; buffer.poll()
        assertEquals(listOf(1, 3), delivered)
        assertEquals(1L, buffer.missingPackets)
        buffer.offer(packet(2))
        assertEquals(listOf(1, 3), delivered)
        assertEquals(1L, buffer.lateOrDuplicate)
    }
    @Test fun sequenceWrapIsContinuous() {
        val buffer = buffer()
        for (seq in listOf(65534, 65535, 0, 1)) buffer.offer(packet(seq))
        assertEquals(listOf(65534, 65535, 0, 1), delivered)
        assertEquals(0L, buffer.missingPackets)
    }
    @Test fun repeatedPacketsCannotReplayMusic() {
        val buffer = buffer()
        buffer.offer(packet(4)); buffer.offer(packet(4)); buffer.offer(packet(6)); buffer.offer(packet(6))
        buffer.offer(packet(5))
        assertEquals(listOf(4, 5, 6), delivered)
        assertEquals(2L, buffer.lateOrDuplicate)
    }
    @Test fun gapBacklogHasAHardCountBound() {
        val buffer = buffer(limit = 2)
        for (seq in listOf(1, 3, 5, 7)) buffer.offer(packet(seq))
        assertTrue(buffer.pendingPackets <= 2)
        assertEquals(listOf(1, 3), delivered)
        assertEquals(1L, buffer.missingPackets)
    }

    @Test fun `a packet ahead announces what is missing once, for a retransmit request`() {
        val missing = mutableListOf<Pair<Int, Int>>()
        val buffer = RtpAudioReorderBuffer(deliver = { delivered += it.sequence }, nowNanos = { now },
            onMissing = { first, count -> missing += first to count })
        buffer.offer(packet(100)); buffer.offer(packet(119))
        buffer.offer(packet(120)); buffer.offer(packet(118))
        assertEquals("os 18 do carro (15/10), uma vez só", listOf(101 to 18), missing)
        buffer.offer(packet(65535)) // atrasado de verdade, não é novo
        assertEquals(1, missing.size)
    }

    @Test fun `giving up on missing packets says how many, before the next one plays`() {
        val skipped = mutableListOf<Pair<Int, Int>>()
        val buffer = RtpAudioReorderBuffer(deliver = { delivered += it.sequence }, nowNanos = { now },
            onSkipped = { count, next -> skipped += count to next.sequence; delivered += -count })
        buffer.offer(packet(1)); buffer.offer(packet(20))
        now = 30_000_000L; buffer.poll()
        assertEquals(listOf(18 to 20), skipped)
        assertEquals("o preenchimento vem antes do pacote seguinte", listOf(1, -18, 20), delivered)
    }

    @Test fun `a longer wait gives the retransmitted packet time to arrive`() {
        val buffer = buffer()
        buffer.waitNanos = 250_000_000L
        buffer.offer(packet(1)); buffer.offer(packet(3))
        now = 200_000_000L; buffer.poll()
        buffer.offer(packet(2))
        assertEquals(listOf(1, 2, 3), delivered)
        assertEquals(0L, buffer.missingPackets)
    }

    private fun retrying(missing: MutableList<Pair<Int, Int>>) = RtpAudioReorderBuffer(
        deliver = { delivered += it.sequence }, nowNanos = { now }, waitNanos = 400_000_000L, maxPackets = 96,
        onMissing = { first, count -> missing += first to count }).apply { retryNanos = 130_000_000L; maxRetries = 2 }

    @Test fun `what is still missing is asked again, only the part that did not come back`() {
        val missing = mutableListOf<Pair<Int, Int>>()
        val buffer = retrying(missing)
        buffer.offer(packet(1)); buffer.offer(packet(12))
        assertEquals(listOf(2 to 10), missing)
        buffer.offer(packet(5)); buffer.offer(packet(6))
        now = 129_999_999L; buffer.poll()
        assertEquals(1, missing.size)
        now = 130_000_000L; buffer.poll()
        assertEquals("sem o 5 e o 6, que voltaram", listOf(2 to 10, 2 to 3, 7 to 5), missing)
        assertEquals(8L, buffer.retriedPackets)
    }

    @Test fun `retries stop after the limit and when everything came back`() {
        val missing = mutableListOf<Pair<Int, Int>>()
        val buffer = retrying(missing)
        buffer.offer(packet(1)); buffer.offer(packet(4))
        now = 130_000_000L; buffer.poll()
        now = 260_000_000L; buffer.poll()
        now = 390_000_000L; buffer.poll()
        assertEquals("o pedido e duas tentativas", listOf(2 to 2, 2 to 2, 2 to 2), missing)
        val again = mutableListOf<Pair<Int, Int>>()
        val other = retrying(again)
        other.offer(packet(1)); other.offer(packet(4)); other.offer(packet(2)); other.offer(packet(3))
        now = 1_000_000_000L; other.poll()
        assertEquals(listOf(2 to 2), again)
        assertEquals(listOf(1, 2, 3, 4), delivered.takeLast(4))
    }

    @Test fun `without retries configured nothing is asked twice`() {
        val missing = mutableListOf<Pair<Int, Int>>()
        val buffer = RtpAudioReorderBuffer(deliver = {}, nowNanos = { now }, waitNanos = 400_000_000L,
            onMissing = { first, count -> missing += first to count })
        buffer.offer(packet(1)); buffer.offer(packet(4))
        now = 300_000_000L; buffer.poll()
        assertEquals(listOf(2 to 2), missing)
    }

    @Test fun `a packet after giving up is late, one already delivered is a duplicate`() {
        val buffer = buffer()
        buffer.offer(packet(1)); buffer.offer(packet(3))
        now = 30_000_000L; buffer.poll()
        buffer.offer(packet(2))
        buffer.offer(packet(3))
        buffer.offer(packet(2))
        assertEquals(listOf(1, 3), delivered)
        assertEquals(1L, buffer.latePackets)
        assertEquals("o 3 entregue e o 2 de novo", 2L, buffer.duplicatePackets)
        assertEquals(3L, buffer.lateOrDuplicate)
    }
}
