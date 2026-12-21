package com.leaplink.app.transport.usb.carplay.wireless

/** Authenticated ingress or scheduled buffered audio; armed only after the first rendered frame. */
internal class WirelessMediaLiveness(private val nowNanos: () -> Long = System::nanoTime) {
    enum class State { STARTING, PROJECTING, RECONNECTING, EXPIRED }
    private var armed = false
    private var lastMediaNanos = 0L
    private var lastBufferedPlaybackNanos = 0L
    private var disconnected = false
    private var state = State.STARTING

    @Synchronized fun firstFrameRendered() {
        if (armed) return // Repeated codec configuration must not extend a loss deadline.
        armed = true
        lastMediaNanos = nowNanos()
        state = State.PROJECTING
    }

    @Synchronized fun receivedMedia(arrivalNanos: Long = nowNanos()) {
        if (!armed || state == State.EXPIRED) return
        if (silenceMs() >= DISCONNECT_AFTER_MS) { state = State.EXPIRED; return }
        val verifiedArrival = minOf(arrivalNanos, nowNanos())
        if (verifiedArrival <= lastMediaNanos) return
        lastMediaNanos = verifiedArrival
        disconnected = false
    }

    @Synchronized fun transportClosed() { if (armed) disconnected = true }
    /** Preloaded music can play without new TCP packets. Never report these as network ingress. */
    @Synchronized fun bufferedPlayback(playbackNanos: Long = nowNanos()) {
        if (!armed || state == State.EXPIRED) return
        if (silenceMs() >= DISCONNECT_AFTER_MS) { state = State.EXPIRED; return }
        lastBufferedPlaybackNanos = maxOf(lastBufferedPlaybackNanos, minOf(playbackNanos, nowNanos()))
    }
    @Synchronized fun isArmed(): Boolean = armed
    @Synchronized fun silenceMs(): Long = if (!armed) 0L else
        ((nowNanos() - maxOf(lastMediaNanos, lastBufferedPlaybackNanos)).coerceAtLeast(0L) / 1_000_000L)

    /** Polling never resets the deadline; fresh media or continued buffered playback is required. */
    @Synchronized fun poll(): State {
        if (!armed || state == State.EXPIRED) return state
        val silent = silenceMs()
        state = when {
            silent >= DISCONNECT_AFTER_MS -> State.EXPIRED
            disconnected || silent >= RECONNECT_AFTER_MS -> State.RECONNECTING
            else -> State.PROJECTING
        }
        return state
    }

    companion object {
        const val RECONNECT_AFTER_MS = 1_500L
        const val DISCONNECT_AFTER_MS = 4_500L
        const val POLL_MS = 100L
    }
}
