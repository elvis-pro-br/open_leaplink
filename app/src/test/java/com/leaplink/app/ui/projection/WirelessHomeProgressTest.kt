package com.leaplink.app.ui.projection

import com.leaplink.app.session.SessionState
import com.leaplink.app.transport.usb.UsbConnectionState
import org.junit.Assert.*
import org.junit.Test

class WirelessHomeProgressTest {
    @Test fun wirelessHomeRemainsUntilActualVideoAndThenLeavesTheProjectionVisible() {
        assertEquals(UsbStartupStage.STARTING_SESSION, stage(SessionState.CONNECTING, false))
        assertEquals(UsbStartupStage.WAITING_VIDEO, stage(SessionState.STREAMING, false))
        assertEquals(UsbStartupStage.PROJECTING, stage(SessionState.STREAMING, true))
        assertFalse(UsbStartupProgress.overlayVisible(stage(SessionState.STREAMING, true)))
    }
    private fun stage(session: SessionState, video: Boolean) = UsbStartupProgress.stage(
        usb = UsbConnectionState.IDLE, session = session, projectionStarted = video,
        awaitingApproval = false, paused = false, wirelessTransport = true)
}
