package com.leaplink.app.input

import com.leaplink.app.session.SessionState
import com.leaplink.app.transport.usb.carplay.CarPlayHandshake
import com.leaplink.app.transport.usb.carplay.CarPlayMediaProgress
import com.leaplink.app.transport.usb.carplay.CarPlaySessionState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProjectionInputPolicyTest {
    @Test fun `AA owns keys only while streaming`() {
        for (state in SessionState.entries) {
            val active = ProjectionInputPolicy.isActive(state, CarPlaySessionState.Idle)
            if (state == SessionState.STREAMING) assertTrue(active) else assertFalse(active)
        }
    }

    @Test fun `CP bootstrap and negotiated control never take native keys`() {
        val bootstrap = listOf(CarPlaySessionState.Starting) +
            CarPlayMediaProgress.entries.filter { it != CarPlayMediaProgress.PROJECTING }
                .map { CarPlaySessionState.Active(7000, it) }
        for (cp in bootstrap) {
            for (aa in SessionState.entries) assertFalse(ProjectionInputPolicy.isActive(aa, cp))
        }
    }

    @Test fun `CP rendered projection owns keys even with AA idle`() {
        val cp = CarPlaySessionState.Active(7000, CarPlayMediaProgress.PROJECTING)
        assertTrue(ProjectionInputPolicy.isActive(SessionState.IDLE, cp))
    }

    @Test fun `CP stopped blocked failed or waiting for permission releases keys`() {
        for (cp in listOf(
            CarPlaySessionState.Stopped,
            CarPlaySessionState.Blocked("Wi-Fi desligado"),
            CarPlaySessionState.Failed(CarPlayHandshake.Stage.NCM_LINK_UP, "IOException"),
            CarPlaySessionState.AwaitingVpnConsent,
        )) assertFalse(ProjectionInputPolicy.isActive(SessionState.IDLE, cp))
    }

    @Test fun `disconnect and a new incomplete session do not retain previous ownership`() {
        val connected = CarPlaySessionState.Active(7000, CarPlayMediaProgress.PROJECTING)
        assertTrue(ProjectionInputPolicy.isActive(SessionState.IDLE, connected))
        assertFalse(ProjectionInputPolicy.isActive(SessionState.IDLE, CarPlaySessionState.Stopped))
        assertFalse(ProjectionInputPolicy.isActive(SessionState.IDLE, CarPlaySessionState.Starting))
        assertFalse(ProjectionInputPolicy.isActive(SessionState.IDLE, CarPlaySessionState.Active(7001)))
        assertTrue(ProjectionInputPolicy.isActive(SessionState.IDLE, connected.copy(airPlayPort = 7001)))
    }

    @Test fun `an external engine streaming takes the wheel too`() {
        assertTrue(ProjectionInputPolicy.isActive(SessionState.IDLE, CarPlaySessionState.Idle, externalStreaming = true))
        assertFalse(ProjectionInputPolicy.isActive(SessionState.IDLE, CarPlaySessionState.Idle, externalStreaming = false))
    }
}
