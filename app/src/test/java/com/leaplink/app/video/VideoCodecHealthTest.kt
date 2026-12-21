package com.leaplink.app.video

import android.media.MediaCodec
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class VideoCodecHealthTest {
    @Before fun setUp() = VideoCodecHealth.resetForTest()
    @After fun tearDown() = VideoCodecHealth.resetForTest()

    @Test
    fun releaseWithinDeadlineLeavesHardwareUsable() {
        val codec = mockk<MediaCodec>(relaxed = true)

        assertTrue(VideoCodecHealth.release(codec, "teste", timeoutMs = 1_000))
        verify(exactly = 1) { codec.release() }
        verify(exactly = 0) { codec.stop() }
        assertFalse(VideoCodecHealth.wedged.value)
    }

    @Test
    fun releaseThatNeverReturnsMarksHardwareWedgedWithoutBlockingTheCaller() {
        val codec = mockk<MediaCodec>(relaxed = true)
        every { codec.release() } answers { Thread.sleep(5_000) }

        val startedNs = System.nanoTime()
        assertFalse(VideoCodecHealth.release(codec, "teste", timeoutMs = 100))
        assertTrue((System.nanoTime() - startedNs) / 1_000_000 < 2_000)
        assertTrue(VideoCodecHealth.wedged.value)
    }

    @Test
    fun onlyQualcommDecodersCountAsHardware() {
        assertTrue(VideoCodecHealth.isHardware("c2.qti.hevc.decoder"))
        assertTrue(VideoCodecHealth.isHardware("OMX.qcom.video.decoder.hevc"))
        assertFalse(VideoCodecHealth.isHardware("c2.android.hevc.decoder"))
        assertFalse(VideoCodecHealth.isHardware("OMX.google.hevc.decoder"))
    }
}
