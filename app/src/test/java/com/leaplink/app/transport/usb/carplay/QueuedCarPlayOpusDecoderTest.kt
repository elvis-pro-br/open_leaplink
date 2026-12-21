package com.leaplink.app.transport.usb.carplay

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class QueuedCarPlayOpusDecoderTest {
    @Test fun codecFailureIsReportedAndReleasedInsteadOfLeavingASilentLiveWorker() {
        val failed = CountDownLatch(1)
        val releases = AtomicInteger()
        val deliveries = AtomicInteger()
        val backend = object : CarPlayOpusDecoder {
            override fun decode(packet: ByteArray): ByteArray = error("codec failed")
            override fun close() { releases.incrementAndGet() }
        }
        val worker = QueuedCarPlayOpusDecoder({ backend }, { deliveries.incrementAndGet() }, { failed.countDown() })
        worker.decode(byteArrayOf(1, 2, 3, 4))
        assertTrue(failed.await(2, TimeUnit.SECONDS))
        assertTrue(worker.awaitStopped(1000))
        assertEquals(1, releases.get())
        assertEquals(0, deliveries.get())
        worker.close()
    }

    @Test fun drainsDelayedOutputWithoutWaitingForAnotherUdpPacket() {
        val output = CountDownLatch(1)
        val ready = AtomicInteger(0)
        var actualSample = -1
        val backend = object : CarPlayOpusDecoder {
            override fun decode(packet: ByteArray): ByteArray = error("RTP timestamp required")
            override fun decode(packet: ByteArray, sample: Int): ByteArray {
                actualSample = sample; ready.set(1); return byteArrayOf()
            }
            override fun drain(): ByteArray = if (ready.getAndIncrement() >= 3) byteArrayOf(3, 4) else byteArrayOf()
            override fun close() = Unit
        }
        val worker = QueuedCarPlayOpusDecoder({ backend }, { output.countDown() }, { throw AssertionError(it) })
        try {
            assertEquals(0, worker.decode(byteArrayOf(1, 2, 3, 4), 0xfffffff0.toInt()).size)
            assertTrue("Last speech packet must still play", output.await(2, TimeUnit.SECONDS))
            assertEquals(0xfffffff0.toInt(), actualSample)
        } finally { worker.close(); assertTrue(worker.awaitStopped(1000)) }
    }

    @Test fun stopDuringDecodeSuppressesPcmAndReleasesCodecOnItsOwnerThread() {
        val entered = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val releases = AtomicInteger()
        val deliveries = AtomicInteger()
        val backend = object : CarPlayOpusDecoder {
            override fun decode(packet: ByteArray): ByteArray {
                entered.countDown()
                try { unblock.await(2, TimeUnit.SECONDS) } catch (_: InterruptedException) { }
                return byteArrayOf(1, 2)
            }
            override fun close() { releases.incrementAndGet() }
        }
        val worker = QueuedCarPlayOpusDecoder({ backend }, { deliveries.incrementAndGet() }, { throw AssertionError(it) })
        worker.decode(byteArrayOf(1, 2, 3, 4))
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        worker.close(); unblock.countDown()
        assertTrue(worker.awaitStopped(1000))
        assertEquals(0, deliveries.get())
        assertEquals(1, releases.get())
    }
}
