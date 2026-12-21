package com.leaplink.app.media

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class BoundedMediaWorkerTest {
    @Test fun hungRpcTimesOutWithoutQueueingMoreWorkAndExpiredRequestCannotStartAnotherAction() = runBlocking {
        val executor = Executors.newSingleThreadExecutor()
        val worker = BoundedMediaWorker(executor)
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val lateMutation = AtomicBoolean(false)
        try {
            val result = async { worker.call(500, { true }) { valid ->
                entered.complete(Unit)
                check(release.await(3, TimeUnit.SECONDS))
                if (valid()) lateMutation.set(true)
                42
            } }
            withTimeout(2000) { entered.await() }
            assertNull(withTimeout(2000) { result.await() })
            assertTrue(worker.busy)
            assertNull(worker.call(100, { true }) { fail("Must not queue another RPC"); 0 })
            release.countDown()
            withTimeout(2000) { while (worker.busy) delay(1) }
            assertFalse(lateMutation.get())
            assertEquals(7, worker.call(1000, { true }) { 7 })
        } finally { release.countDown(); executor.shutdownNow() }
    }
    @Test fun unavailableOrThrowingServiceDoesNotPoisonLaterQueries() = runBlocking {
        val executor = Executors.newSingleThreadExecutor()
        val worker = BoundedMediaWorker(executor)
        try {
            assertNull(worker.call(1000, { true }) { throw IllegalStateException("OEM unavailable") })
            assertFalse(worker.busy)
            assertEquals(2, worker.call(1000, { true }) { 2 })
            assertNull(worker.call(1000, { false }) { fail("Retired request"); 0 })
            assertFalse(worker.busy)
        } finally { executor.shutdownNow() }
    }
    @Test fun retiredSessionDiscardsACompletedRead() = runBlocking {
        val executor = Executors.newSingleThreadExecutor()
        val worker = BoundedMediaWorker(executor)
        val current = AtomicBoolean(true)
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        try {
            val result = async { worker.call(2000, current::get) {
                entered.complete(Unit)
                check(release.await(3, TimeUnit.SECONDS))
                2
            } }
            withTimeout(1000) { entered.await() }
            current.set(false)
            release.countDown()
            assertNull(result.await())
            assertFalse(worker.busy)
        } finally { release.countDown(); executor.shutdownNow() }
    }
}
