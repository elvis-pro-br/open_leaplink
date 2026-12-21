package com.leaplink.app.video

import org.junit.Assert.*
import org.junit.Test

class CarPlayVideoMetricsTest {
    @Test fun zeroClockArrivalIsValidAndIdleGapsAreNotReportedAsVideoStalls() {
        val metrics = CarPlayVideoMetrics(false, 0)
        metrics.received(1000, 0)
        metrics.received(1000, 50_000_000)
        metrics.received(1000, 3_000_000_000)
        val log = metrics.report(5_000_000_000)!!
        assertTrue(log.contains("maxGapMs=50"))
        assertTrue(log.contains("rxFps=0.6"))
    }

    @Test fun submittedBuffersAndPresentationCallbacksRemainDistinct() {
        val metrics = CarPlayVideoMetrics(true, 0)
        metrics.submitted(); metrics.submitted(); metrics.presented()
        val log = metrics.report(5_000_000_000)!!
        assertTrue(log.contains("submittedFps=0.4"))
        assertTrue(log.contains("presentationCallbacks=1"))
        assertTrue(metrics.report(10_000_000_000)!!.contains("presentationCallbacks=0"))
    }

    @Test fun touchCorrelationUsesTheFirstFrameAfterSuccessfulSend() {
        val metrics = CarPlayVideoMetrics(true, 0)
        metrics.touchSent(10_000_000, 12_000_000)
        metrics.received(10, 11_000_000) // arrived before the HID send completed
        metrics.received(10, 42_000_000)
        metrics.received(10, 80_000_000)
        val log = metrics.report(5_000_000_000)!!
        assertTrue(log.contains("touchNextFrame.p50Ms=30"))
        assertTrue(log.contains("touchNextFrame.n=1"))
        assertTrue(log.contains("touchSendMaxMs=2"))
    }

    @Test fun windowsUseBoundedSamplesAndCountersReset() {
        val metrics = CarPlayVideoMetrics(true, 0)
        repeat(2000) { metrics.input(20_000_000, 10_000_000) }
        assertTrue(metrics.report(5_000_000_000)!!.contains("inputWait.n=1024"))
        assertTrue(metrics.report(10_000_000_000)!!.contains("inputWait=none"))
    }
}
