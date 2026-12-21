package com.leaplink.app.video

import java.util.Locale

/** Bounded five-second counters. No frame contents, VINs or device identifiers. */
internal class CarPlayVideoMetrics(private val wireless: Boolean, startedNs: Long) {
    private class Samples {
        private val values = LongArray(1024)
        private var count = 0
        fun add(ns: Long) { if (count < values.size) values[count++] = ns.coerceAtLeast(0L) }
        fun summary(label: String): String {
            if (count == 0) return "$label=none"
            val sorted = values.copyOf(count).also { it.sort() }
            return "$label.p50Ms=${sorted[(count - 1) * 50 / 100] / 1_000_000} " +
                "$label.p90Ms=${sorted[(count - 1) * 90 / 100] / 1_000_000} $label.n=$count"
        }
        fun clear() { count = 0 }
        fun p50Ms(): Int = if (count == 0) -1 else (values.copyOf(count).also { it.sort() }[(count - 1) / 2] / 1_000_000).toInt()
    }

    private var windowStartNs = startedNs
    private var lastArrivalNs: Long? = null
    private var received = 0L
    private var submitted = 0L
    private var presentationCallbacks = 0L
    private var bytes = 0L
    private var maxGapNs = 0L
    private var recoveries = 0L
    private var inputRejected = 0L
    private var late = 0L
    private var delayNs = 0L
    private var pendingTouchNs: Long? = null
    private var maxTouchSendNs = 0L
    private val queueAge = Samples()
    private val inputWait = Samples()
    private val decode = Samples()
    private val touchNextFrame = Samples()

    @Synchronized fun received(size: Int, arrivalNs: Long) {
        lastArrivalNs?.let { previous ->
            val gap = arrivalNs - previous
            if (gap in 0 until IDLE_NS) maxGapNs = maxOf(maxGapNs, gap)
        }
        lastArrivalNs = arrivalNs
        pendingTouchNs?.let { touch ->
            val elapsed = arrivalNs - touch
            if (elapsed >= 0L) {
                if (elapsed < IDLE_NS) touchNextFrame.add(elapsed)
                pendingTouchNs = null
            }
        }
        received++
        bytes += size.coerceAtLeast(0)
    }

    @Synchronized fun input(ageNs: Long, waitNs: Long) { queueAge.add(ageNs); inputWait.add(waitNs) }
    @Synchronized fun decoded(elapsedNs: Long) { decode.add(elapsedNs) }
    @Synchronized fun submitted() { submitted++ }
    @Synchronized fun presented() { presentationCallbacks++ }
    @Synchronized fun recovery() { recoveries++ }
    @Synchronized fun rejected() { inputRejected++ }
    @Synchronized fun pacing(delay: Long, missed: Boolean) { delayNs = delay; if (missed) late++ }
    @Synchronized fun touchSent(startNs: Long, endNs: Long) {
        maxTouchSendNs = maxOf(maxTouchSendNs, endNs - startNs)
        // One pending sample: coalesce a stream of MOVE events just as the HID sender does.
        pendingTouchNs = endNs
    }

    /** touchNextFrame is correlation with the next received frame, not measured UI response. */
    @Synchronized fun report(nowNs: Long, force: Boolean = false): String? {
        val elapsed = nowNs - windowStartNs
        if (!force && elapsed < WINDOW_NS) return null
        val seconds = if (elapsed > 0L) elapsed / 1e9 else Double.POSITIVE_INFINITY
        val line = "carplay video timing wireless=$wireless windowMs=${elapsed.coerceAtLeast(0L) / 1_000_000} " +
            String.format(Locale.ROOT, "rxFps=%.1f submittedFps=%.1f kbps=%.0f ",
                received / seconds, submitted / seconds, bytes * 8 / 1000.0 / seconds) +
            "maxGapMs=${maxGapNs / 1_000_000} presentationCallbacks=$presentationCallbacks " +
            "recoveries=$recoveries inputRejected=$inputRejected late=$late pacingDelayMs=${delayNs / 1_000_000} " +
            queueAge.summary("queueAge") + " " + inputWait.summary("inputWait") + " " +
            decode.summary("decode") + " " + touchNextFrame.summary("touchNextFrame") +
            " touchSendMaxMs=${maxTouchSendNs / 1_000_000}"
        val queue = queueAge.p50Ms()
        val decodeMs = decode.p50Ms()
        if (queue >= 0 || decodeMs >= 0) {
            com.leaplink.app.diagnostics.LiveQuality.carPlay(
                queue.coerceAtLeast(0) + decodeMs.coerceAtLeast(0), touchNextFrame.p50Ms())
        }
        windowStartNs = nowNs
        received = 0; submitted = 0; bytes = 0; maxGapNs = 0
        presentationCallbacks = 0; recoveries = 0; inputRejected = 0; late = 0; maxTouchSendNs = 0
        queueAge.clear(); inputWait.clear(); decode.clear(); touchNextFrame.clear()
        return line
    }

    private companion object {
        const val WINDOW_NS = 5_000_000_000L
        const val IDLE_NS = 2_000_000_000L
    }
}
