package com.leaplink.app.audio

import org.junit.Assert.*
import org.junit.Test

class MediaPlaybackReserveTest {
    @Test fun startThresholdRespectsRealCapacityAndLeavesOneWriteChunk() {
        assertEquals(19200, MediaPlaybackReserve.startBytes(19200, 32768, 4))
        assertEquals(30720, MediaPlaybackReserve.startBytes(96000, 32768, 4))
        assertEquals(2048, MediaPlaybackReserve.startBytes(19200, 3840, 4))
        assertEquals(4, MediaPlaybackReserve.startBytes(19200, 4, 4))
    }
    @Test fun onlyANewUnderrunWithLowReserveAndNoBacklogRebuffers() {
        assertTrue(MediaPlaybackReserve.shouldRecover(true, 0, 9599, 19200))
        assertFalse(MediaPlaybackReserve.shouldRecover(false, 0, 0, 19200))
        assertFalse(MediaPlaybackReserve.shouldRecover(true, 1416, 0, 19200))
        assertFalse(MediaPlaybackReserve.shouldRecover(true, 0, 9601, 19200))
    }
    @Test fun lateFirstShortBurstUsesIngressDeadlineRatherThanSlotCreationTime() {
        assertFalse(MediaPlaybackReserve.shortTailReady(1000, 0, 499))
        assertTrue(MediaPlaybackReserve.shortTailReady(1000, 0, 500))
        assertFalse(MediaPlaybackReserve.shortTailReady(0, 0, 1000))
        assertFalse(MediaPlaybackReserve.shortTailReady(1000, 500, 1000))
    }
    @Test fun playbackHeadWrapAndFlushKeepThePendingReserveAccurate() {
        val progress = PlaybackFrameProgress()
        assertEquals(0xfffffffeL, progress.sample(-2))
        assertEquals(0x100000003L, progress.sample(3))
        assertEquals(0x100000003L, progress.sample(2))
        progress.reset()
        assertEquals(10L, progress.sample(10))
    }

    @Test fun wirelessTargetCountsQueuedAndClaimedPcmInsteadOfShrinkingToTheNativeTrack() {
        val targetBytes = 48000 * 4 * 700 / 1000
        val smallNative = 48000L * 4 * 170 / 1000
        assertFalse(MediaPlaybackReserve.accumulatedReady(smallNative, smallNative, targetBytes))
        assertFalse(MediaPlaybackReserve.accumulatedReady(smallNative, targetBytes - 4L, targetBytes))
        assertTrue(MediaPlaybackReserve.accumulatedReady(smallNative, targetBytes.toLong(), targetBytes))
        assertFalse(MediaPlaybackReserve.accumulatedReady(0, targetBytes.toLong(), targetBytes))
    }

    @Test fun wirelessShortTailCanPlayWhenItsQueuedPcmIsWaitingForTheAccumulator() {
        assertFalse(MediaPlaybackReserve.accumulatedTailReady(4096, 499))
        assertTrue(MediaPlaybackReserve.accumulatedTailReady(4096, 500))
        assertFalse(MediaPlaybackReserve.accumulatedTailReady(0, 500))
    }
}
