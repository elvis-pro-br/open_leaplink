package com.leaplink.app.video

/**
 * Repeated input acquisition, inspired by DiPlay. Output is already drained by
 * MediaCodecDecoder's separate thread. Every retry fits the remaining frame age;
 * a cancelled session or replaced codec stops acquisition before the next call.
 */
internal object VideoInputPump {
    const val STEP_US = 10_000L
    const val MAX_FRAME_AGE_NANOS = 150_000_000L
    /** A short residual queue budget is not evidence of a stuck codec. */
    const val STALL_RECOVERY_NANOS = 100_000_000L

    fun acquire(
        arrivalNanos: Long?,
        maxAgeNanos: Long,
        running: () -> Boolean,
        dequeue: (Long) -> Int,
        nanoTime: () -> Long = System::nanoTime,
    ): Int {
        val started = nanoTime()
        val origin = arrivalNanos ?: started
        while (running()) {
            val remaining = maxAgeNanos - (nanoTime() - origin).coerceAtLeast(0L)
            if (remaining <= 0L) return -1
            val index = dequeue(minOf(STEP_US, remaining / 1_000L))
            if (index >= 0) return index
        }
        return -1
    }
}
