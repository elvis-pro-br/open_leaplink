package com.leaplink.app.video

import org.junit.Assert.*
import org.junit.Test

class VideoCodecAttemptTest {
    @Test fun aDecoderRejectingOnlyTheOperatingRateCanKeepItsOtherHints() {
        val attempts = VideoCodecAttempt.forRate(60)
        val supported = attempts.first { it.operatingRate == 0 }
        assertTrue(supported.tuned)
        assertEquals(2, attempts.indexOfFirst { !it.tuned })
    }

    @Test fun aDecoderRejectingAllHintsStillGetsAMinimalAttempt() {
        val attempts = VideoCodecAttempt.forRate(60)
        val selected = attempts.first { !it.tuned }
        assertEquals(0, selected.operatingRate)
        assertEquals(attempts.size - 1, attempts.indexOf(selected))
    }

    @Test fun androidAutoDoesNotStartRequestingACarPlayOperatingRate() {
        val attempts = VideoCodecAttempt.forRate(0)
        assertTrue(attempts.all { it.operatingRate == 0 })
        assertTrue(attempts.any { !it.tuned })
        assertEquals(attempts.size, attempts.distinct().size)
    }
}
