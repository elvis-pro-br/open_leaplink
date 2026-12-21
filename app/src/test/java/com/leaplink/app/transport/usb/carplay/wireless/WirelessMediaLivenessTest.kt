package com.leaplink.app.transport.usb.carplay.wireless

import org.junit.Assert.*
import org.junit.Test

class WirelessMediaLivenessTest {
    private var now = 0L
    private val policy = WirelessMediaLiveness { now * 1_000_000L }

    @Test fun bufferedPlaybackKeepsProjectionAliveWithoutInventingNetworkPackets() {
        policy.firstFrameRendered()
        for (at in 1_000L..20_000L step 1_000L) {
            now = at
            policy.bufferedPlayback()
            assertEquals(WirelessMediaLiveness.State.PROJECTING, policy.poll())
        }
        now = 21_500
        assertEquals(WirelessMediaLiveness.State.RECONNECTING, policy.poll())
        now = 24_500
        assertEquals(WirelessMediaLiveness.State.EXPIRED, policy.poll())
        policy.bufferedPlayback()
        assertEquals(WirelessMediaLiveness.State.EXPIRED, policy.poll())
    }

    @Test fun initialConnectionHasNoActiveMediaDeadline() {
        now = 90_000
        policy.receivedMedia()
        assertEquals(WirelessMediaLiveness.State.STARTING, policy.poll())
    }
    @Test fun lossUses1500Plus3000FromLastMedia() {
        policy.firstFrameRendered()
        now = 1499
        assertEquals(WirelessMediaLiveness.State.PROJECTING, policy.poll())
        now = 1500
        assertEquals(WirelessMediaLiveness.State.RECONNECTING, policy.poll())
        now = 4499
        assertEquals(WirelessMediaLiveness.State.RECONNECTING, policy.poll())
        now = 4500
        assertEquals(WirelessMediaLiveness.State.EXPIRED, policy.poll())
    }
    @Test fun mediaDuringGraceRecoversAndStartsANewDeadline() {
        policy.firstFrameRendered()
        now = 2000
        assertEquals(WirelessMediaLiveness.State.RECONNECTING, policy.poll())
        policy.receivedMedia()
        assertEquals(WirelessMediaLiveness.State.PROJECTING, policy.poll())
        now = 6499
        assertEquals(WirelessMediaLiveness.State.RECONNECTING, policy.poll())
        now = 6500
        assertEquals(WirelessMediaLiveness.State.EXPIRED, policy.poll())
    }
    @Test fun repeatedFirstRenderAndControlDoNotMaskLoss() {
        policy.firstFrameRendered()
        now = 4400
        policy.firstFrameRendered()
        now = 4500
        assertEquals(WirelessMediaLiveness.State.EXPIRED, policy.poll())
        policy.receivedMedia()
        assertEquals(WirelessMediaLiveness.State.EXPIRED, policy.poll())
    }
    @Test fun orderlyCloseReleasesProjectionImmediatelyWithoutExtendingDeadline() {
        policy.firstFrameRendered()
        now = 1000
        policy.transportClosed()
        assertEquals(WirelessMediaLiveness.State.RECONNECTING, policy.poll())
        now = 4500
        assertEquals(WirelessMediaLiveness.State.EXPIRED, policy.poll())
    }
    @Test fun mediaArrivingAfterExpiryCannotResurrectBeforeTheNextPoll() {
        policy.firstFrameRendered()
        now = 4510
        policy.receivedMedia()
        assertEquals(WirelessMediaLiveness.State.EXPIRED, policy.poll())
    }
    @Test fun decodingQueuedPacketsDoesNotMoveTheirIngressClock() {
        policy.firstFrameRendered()
        now = 400
        policy.receivedMedia(100_000_000L)
        now = 1600
        assertEquals(WirelessMediaLiveness.State.RECONNECTING, policy.poll())
        policy.transportClosed()
        policy.receivedMedia(50_000_000L)
        assertEquals(WirelessMediaLiveness.State.RECONNECTING, policy.poll())
        now = 4600
        assertEquals(WirelessMediaLiveness.State.EXPIRED, policy.poll())
    }
}
