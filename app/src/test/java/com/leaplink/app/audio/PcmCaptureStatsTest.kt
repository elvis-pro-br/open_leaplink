package com.leaplink.app.audio

import org.junit.Assert.*
import org.junit.Test

class PcmCaptureStatsTest {
    @Test fun signedPcmAndFullScaleNegativeSampleAreMeasuredCorrectly() {
        val s = PcmCaptureStats()
        s.capture(byteArrayOf(0, -128, -1, 127)) // -32768, +32767
        assertEquals(4L, s.bytes)
        assertEquals(0L, s.silentFrames)
        assertEquals("rms=32767 peak=32768", s.levels())
        assertEquals("rms=0 peak=0", s.levels())
    }
    @Test fun partialBufferDoesNotCountUncapturedTailAsVoice() {
        val s = PcmCaptureStats()
        s.capture(byteArrayOf(0, 0, -1, 127), 2)
        assertEquals(1L, s.silentFrames)
        assertEquals(2L, s.bytes)
        assertEquals("rms=0 peak=0", s.levels())
        assertThrows(IllegalArgumentException::class.java) { s.capture(ByteArray(4), 3) }
    }
}
