package com.leaplink.app.audio

import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

/** Owns our mode request, independently of the mode another client currently wins. */
internal class CommunicationModeLeases(private val read: () -> Int, private val request: (Int) -> Unit) {
    private var leases = 0
    private var requested = false
    @Synchronized fun acquire(log: (String) -> Unit): Closeable {
        if (leases == 0) {
            val previous = runCatching(read).getOrDefault(-1)
            requested = runCatching { request(IN_COMMUNICATION); true }.getOrElse {
                log("carplay call mode request failed=${it.javaClass.simpleName}"); false
            }
            log("carplay call mode previous=$previous current=${runCatching(read).getOrDefault(-1)} requested=$requested")
        }
        leases++
        val closed = AtomicBoolean()
        return Closeable { if (closed.compareAndSet(false, true)) release(log) }
    }
    @Synchronized private fun release(log: (String) -> Unit) {
        if (leases <= 0 || --leases > 0) return
        if (requested) {
            // MODE_NORMAL withdraws this client's request. Other clients keep
            // their IN_CALL/IN_COMMUNICATION requests in Android's mode stack.
            // Skipping this while IN_CALL wins leaves our request resurrecting
            // later; attempting to restore IN_CALL requires a privileged caller.
            runCatching { request(NORMAL) }.onFailure {
                log("carplay call mode release failed=${it.javaClass.simpleName}")
            }
        }
        requested = false
        log("carplay call mode released current=${runCatching(read).getOrDefault(-1)}")
    }
    companion object {
        const val NORMAL = 0
        const val IN_COMMUNICATION = 3
    }
}
