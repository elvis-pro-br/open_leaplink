package com.leaplink.app.video

import java.util.concurrent.atomic.AtomicBoolean

/**
 * Timing belongs to one CarPlay session; the shared AA decoder keeps its policy.
 * Clock mapping/pacing follows DiPlay shared/media at 9e244d95 (GPL-3.0).
 */
internal class CarPlayVideoSession(
    val smooth: Boolean,
    fps: Int,
    wireless: Boolean,
    startedNs: Long,
    val cancelled: () -> Boolean,
) {
    val metrics = CarPlayVideoMetrics(wireless, startedNs)
    @Volatile var operatingRate = fps.coerceIn(1, 60)
        private set
    private val recoverCodec = AtomicBoolean(false)
    private val pacer = FramePacer()
    private val delay = if (smooth) PacingDelay((40 + 3_000 / fps.coerceIn(30, 60)) * 1_000_000L) else null
    private class Input(val queuedNs: Long, val localNs: Long, var pauseHeld: Boolean = false)
    private val inputs = LinkedHashMap<Long, Input>()
    private val recent = ArrayDeque<Input>()
    private var lastQueuedNs: Long? = null
    private var lastLocalNs = 0L
    private var lastPtsUs = -1L
    private var outputsSinceConfigure = 0L

    /** Register before queueInputBuffer: the output thread can run as soon as input is committed. */
    @Synchronized fun queued(frame: VideoFrame, nowNs: Long): Long {
        val localNs = if (delay != null && frame.senderNanos > 0L && frame.arrivalNanos != null)
            pacer.localTime(frame.senderNanos, frame.arrivalNanos) else 0L
        if (lastQueuedNs?.let { nowNs - it > STILL_NS } == true) inputs.values.forEach { it.pauseHeld = true }
        if (localNs > 0L && lastLocalNs > 0L && localNs - lastLocalNs > SENDER_PAUSE_NS) {
            recent.forEach { it.pauseHeld = true }
        }
        val input = Input(nowNs, localNs)
        val ptsUs = maxOf(frame.ptsMs * 1_000L, lastPtsUs + 1L)
        lastPtsUs = ptsUs
        inputs[ptsUs] = input
        while (inputs.size > MAX_INPUTS) inputs.remove(inputs.keys.first())
        recent.addLast(input)
        while (recent.size > PAUSE_HELD_FRAMES) recent.removeFirst()
        lastQueuedNs = nowNs
        if (localNs > 0L) lastLocalNs = localNs
        return ptsUs
    }

    @Synchronized fun discard(ptsUs: Long) { inputs.remove(ptsUs) }

    /** 0 means immediate output. Pauses/static screens must not inflate adaptive delay. */
    @Synchronized fun output(ptsUs: Long, nowNs: Long, shown: Boolean): Long {
        val input = inputs.remove(ptsUs) ?: return 0L
        outputsSinceConfigure++
        if (!input.pauseHeld) metrics.decoded(nowNs - input.queuedNs)
        val pacing = delay ?: return 0L
        if (!shown || input.pauseHeld) return 0L
        if (input.localNs <= 0L) { metrics.pacing(pacing.nanos, missed = true); return 0L }
        pacing.onFrame(nowNs - input.localNs)
        val target = input.localNs + pacing.nanos
        val scheduled = target - nowNs in 1..MAX_AHEAD_NS
        metrics.pacing(pacing.nanos, missed = !scheduled)
        return if (scheduled) target else 0L
    }

    @Synchronized fun resetCodec() {
        inputs.clear(); recent.clear(); lastQueuedNs = null; lastLocalNs = 0L
        lastPtsUs = -1L; outputsSinceConfigure = 0L
        recoverCodec.set(false)
    }

    @Synchronized fun configured(rate: Int): Boolean {
        val dropped = operatingRate > 0 && rate == 0
        if (dropped) operatingRate = 0
        return dropped
    }

    /** A vendor can accept the optional rate at configure and reject it on first output. */
    @Synchronized fun codecFailed(): Boolean {
        val dropped = outputsSinceConfigure == 0L && operatingRate > 0
        if (dropped) operatingRate = 0
        recoverCodec.set(true)
        return dropped
    }

    fun takeCodecRecovery(): Boolean = recoverCodec.getAndSet(false)

    private companion object {
        const val MAX_INPUTS = 256
        const val PAUSE_HELD_FRAMES = 3
        const val STILL_NS = 500_000_000L
        const val SENDER_PAUSE_NS = 120_000_000L
        const val MAX_AHEAD_NS = 250_000_000L
    }
}
