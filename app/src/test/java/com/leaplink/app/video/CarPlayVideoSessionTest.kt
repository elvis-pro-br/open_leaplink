package com.leaplink.app.video

import org.junit.Assert.*
import org.junit.Test

class CarPlayVideoSessionTest {
    private val ms = 1_000_000L
    private val base = 10_000 * ms
    private fun session(smooth: Boolean = false) = CarPlayVideoSession(smooth, 60, true, base) { false }
    private fun frame(sender: Long = 1_000 * ms, arrival: Long = base) =
        VideoFrame(1920, 1080, sender / ms, 0, byteArrayOf(1), arrival, sender)

    @Test fun normalVideoIsImmediateAndStillMeasuresDecodeTime() {
        val session = session()
        val pts = session.queued(frame(), base + 5 * ms)
        assertEquals(0L, session.output(pts, base + 15 * ms, true))
        val log = session.metrics.report(base + 5_000 * ms)!!
        assertTrue(log.contains("decode.p90Ms=10"))
        assertTrue(log.contains("pacingDelayMs=0"))
    }

    @Test fun smoothVideoMapsTheIphoneClockInsteadOfSchedulingOnItsRawTime() {
        val session = session(true)
        val pts = session.queued(frame(), base + ms)
        assertEquals(base + 90 * ms, session.output(pts, base + 20 * ms, true))
    }

    @Test fun unusableSenderTimeFallsBackToImmediatePresentation() {
        val session = session(true)
        val pts = session.queued(frame(sender = 0), base + ms)
        assertEquals(0L, session.output(pts, base + 20 * ms, true))
        assertTrue(session.metrics.report(base + 5_000 * ms)!!.contains("late=1"))
    }

    @Test fun delayedFramesFromAStaticScreenDoNotInflateDecodePercentiles() {
        val session = session(true)
        val old = session.queued(frame(), base)
        val next = session.queued(frame(2_000 * ms, base + 1_000 * ms), base + 1_000 * ms)
        assertEquals(0L, session.output(old, base + 1_001 * ms, true))
        session.output(next, base + 1_005 * ms, true)
        val log = session.metrics.report(base + 5_000 * ms)!!
        assertTrue(log.contains("decode.n=1"))
        assertTrue(log.contains("decode.p90Ms=5"))
    }

    @Test fun duplicatedMillisecondsStillMatchTwoSeparateDecoderOutputs() {
        val session = session()
        val a = session.queued(frame(), base)
        val b = session.queued(frame(), base + ms)
        assertNotEquals(a, b)
        session.output(b, base + 3 * ms, true)
        session.output(a, base + 4 * ms, true)
        assertTrue(session.metrics.report(base + 5_000 * ms)!!.contains("decode.n=2"))
    }

    @Test fun aRefusedOperatingRateStaysDisabledAcrossCodecRecovery() {
        val session = session()
        assertTrue(session.configured(0))
        session.resetCodec()
        assertEquals(0, session.operatingRate)
        assertFalse(session.configured(0))
    }

    @Test fun aBackwardsSenderClockCannotReuseOrReverseCodecPresentationIds() {
        val session = session()
        val before = session.queued(frame(2_000 * ms), base)
        val after = session.queued(frame(1_000 * ms), base + ms)
        assertTrue(after > before)
        session.output(before, base + 3 * ms, true)
        session.output(after, base + 4 * ms, true)
        assertTrue(session.metrics.report(base + 5_000 * ms)!!.contains("decode.n=2"))
    }

    @Test fun aRuntimeFailureBeforeFirstOutputRevokesTheRateAndRequestsOneRecovery() {
        val session = session()
        assertTrue(session.codecFailed())
        assertEquals(0, session.operatingRate)
        assertTrue(session.takeCodecRecovery())
        assertFalse(session.takeCodecRecovery())
    }

    @Test fun resetAndRejectedInputsCannotPolluteTheNextCodecLatency() {
        val session = session()
        val rejected = session.queued(frame(), base)
        session.discard(rejected)
        assertEquals(0L, session.output(rejected, base + 10 * ms, true))
        val previous = session.queued(frame(), base + ms)
        session.resetCodec()
        assertEquals(0L, session.output(previous, base + 20 * ms, true))
        assertTrue(session.metrics.report(base + 5_000 * ms)!!.contains("decode=none"))
    }
}
