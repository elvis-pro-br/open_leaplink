package com.leaplink.app.transport.bluetooth

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class WirelessRequestBarrierTest {
    @Test fun thirdTapWaitsForOldCleanupEvenWhenMiddleTapIsCancelled() = runBlocking {
        val cleanupStarted = CompletableDeferred<Unit>()
        val releaseCleanup = CompletableDeferred<Unit>()
        var middleStarted = false
        var newestStarted = false
        val oldest = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() }
            finally { withContext(NonCancellable) { cleanupStarted.complete(Unit); releaseCleanup.await() } }
        }
        val middle = launch(start = CoroutineStart.UNDISPATCHED) {
            awaitPreviousWirelessRequest(oldest)
            middleStarted = true
        }
        cleanupStarted.await()
        middle.cancel()
        val newest = launch(start = CoroutineStart.UNDISPATCHED) {
            awaitPreviousWirelessRequest(middle)
            newestStarted = true
        }
        yield()
        assertFalse(newestStarted)
        releaseCleanup.complete(Unit)
        newest.join()
        assertFalse(middleStarted)
        assertTrue(newestStarted)
    }
}
