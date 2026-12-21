package com.leaplink.app.transport.bluetooth

import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** A cancelled middle selection still waits for older cleanup before releasing the next selection. */
internal suspend fun awaitPreviousWirelessRequest(previous: Job?) {
    withContext(NonCancellable) { previous?.cancelAndJoin() }
    currentCoroutineContext().ensureActive()
}
