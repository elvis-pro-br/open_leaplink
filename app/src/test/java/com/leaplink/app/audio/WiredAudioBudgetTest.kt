package com.leaplink.app.audio

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.*
import org.junit.Test

class WiredAudioBudgetTest {
    @Test fun claimedChunkStillCountsAndOverflowPreservesEarlierPcm() {
        val claimed = CountDownLatch(1)
        val release = CountDownLatch(1)
        val sink = AtomicLong(20)
        val drain = BoundedAudioDrain(100, "BudgetTest", onWrite = {}, onPause = {}, onFlush = {},
            onChunkClaimed = { claimed.countDown(); release.await(2, TimeUnit.SECONDS) },
            countInFlight = true, externalPendingBytes = sink::get, preserveQueued = true)
        try {
            drain.start()
            assertTrue(drain.offer(ByteArray(70)).accepted)
            assertTrue(claimed.await(2, TimeUnit.SECONDS))
            assertEquals(90L, drain.totalPendingBytes)
            val rejected = drain.offer(ByteArray(11))
            assertFalse(rejected.accepted)
            assertEquals(11, rejected.droppedBytes)
            assertEquals(90L, drain.totalPendingBytes)
            assertTrue(drain.offer(ByteArray(10)).accepted)
            assertEquals(100L, drain.totalPendingBytes)
        } finally { release.countDown(); drain.stopAndFlush() }
    }
    @Test fun writtenBytesMoveIntoNativeReserveWithoutOpeningFalseAdmissionSpace() {
        val claimed = CountDownLatch(1)
        val release = CountDownLatch(1)
        val sink = AtomicLong()
        lateinit var drain: BoundedAudioDrain
        drain = BoundedAudioDrain(100, "TransferTest", onWrite = {
            drain.written(40) { sink.addAndGet(40) }
            claimed.countDown()
            release.await(2, TimeUnit.SECONDS)
        }, onPause = {}, onFlush = { sink.set(0) },
            countInFlight = true, externalPendingBytes = sink::get, preserveQueued = true)
        try {
            drain.start()
            assertTrue(drain.offer(ByteArray(90)).accepted)
            assertTrue(claimed.await(2, TimeUnit.SECONDS))
            assertEquals(90L, drain.totalPendingBytes)
            assertFalse(drain.offer(ByteArray(11)).accepted)
            sink.addAndGet(-20)
            assertTrue(drain.offer(ByteArray(30)).accepted)
            assertEquals(100L, drain.totalPendingBytes)
        } finally { release.countDown(); drain.stopAndFlush() }
    }
}
