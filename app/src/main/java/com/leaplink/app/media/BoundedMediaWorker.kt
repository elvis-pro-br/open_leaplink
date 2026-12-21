package com.leaplink.app.media

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/** Bounds caller latency and outstanding work; a Binder transact itself is not cancellable. */
internal class BoundedMediaWorker(private val executor: Executor = Executors.newSingleThreadExecutor {
    Thread(it, "leapos-cp-media").apply { isDaemon = true }
}) {
    private val occupied = AtomicBoolean(false)
    val busy: Boolean get() = occupied.get()

    suspend fun <T> call(timeoutMs: Long, current: () -> Boolean, block: (valid: () -> Boolean) -> T): T? =
        withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine<T?> { continuation ->
                if (!current() || !occupied.compareAndSet(false, true)) {
                    continuation.resume(null)
                    return@suspendCancellableCoroutine
                }
                try {
                    executor.execute {
                        val result = try {
                            if (continuation.isActive && current())
                                runCatching { block { continuation.isActive && current() } }.getOrNull() else null
                        } finally { occupied.set(false) }
                        if (continuation.isActive) continuation.resume(if (current()) result else null)
                    }
                } catch (_: java.util.concurrent.RejectedExecutionException) {
                    occupied.set(false)
                    continuation.resume(null)
                }
            }
        }
}
