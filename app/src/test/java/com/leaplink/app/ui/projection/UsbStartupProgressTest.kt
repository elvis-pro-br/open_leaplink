package com.leaplink.app.ui.projection

import com.leaplink.app.session.SessionState
import com.leaplink.app.transport.usb.UsbConnectionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** As etapas da tela de conexão USB até a primeira imagem. By fmuniz. */
class UsbStartupProgressTest {

    private fun stage(
        usb: UsbConnectionState = UsbConnectionState.CONNECTED,
        session: SessionState = SessionState.IDLE,
        started: Boolean = false,
        approval: Boolean = false,
        paused: Boolean = false,
    ) = UsbStartupProgress.stage(usb, session, started, approval, paused)

    @Test fun `the cable steps keep the existing usb stages`() {
        assertEquals(UsbStartupStage.IDLE, stage(usb = UsbConnectionState.IDLE))
        assertEquals(
            UsbStartupStage.IDLE,
            stage(usb = UsbConnectionState.AWAITING_USER_SELECTION),
        )
        assertEquals(
            UsbStartupStage.USB_CONNECTING,
            stage(usb = UsbConnectionState.SWITCHING_TO_ACCESSORY),
        )
    }

    @Test fun `a ready cable is not yet a projection`() {
        // O defeito: a tela sumia aqui, com o Android Auto ainda negociando.
        assertEquals(UsbStartupStage.STARTING_SESSION, stage(session = SessionState.IDLE))
        assertEquals(UsbStartupStage.STARTING_SESSION, stage(session = SessionState.CONNECTING))
        assertTrue(UsbStartupProgress.overlayVisible(stage(session = SessionState.CONNECTING)))
    }

    @Test fun `an open session waits for the first frame`() {
        assertEquals(UsbStartupStage.WAITING_VIDEO, stage(session = SessionState.CONNECTED))
        assertEquals(UsbStartupStage.WAITING_VIDEO, stage(session = SessionState.STREAMING))
    }

    @Test fun `the first frame hides the screen`() {
        val s = stage(session = SessionState.STREAMING, started = true)
        assertEquals(UsbStartupStage.PROJECTING, s)
        assertFalse(UsbStartupProgress.overlayVisible(s))
    }

    @Test fun `a streaming picture is shown whatever the cable state says`() {
        // Teste100: o cabo ficou em ACCESSORY_DETECTED com a sessão no ar e a imagem
        // chegando; a tela inicial cobriu o vídeo.
        val s = stage(usb = UsbConnectionState.ACCESSORY_DETECTED, session = SessionState.STREAMING, started = true)
        assertEquals(UsbStartupStage.PROJECTING, s)
        assertFalse(UsbStartupProgress.overlayVisible(s))
        // Sem imagem ainda, o estado do cabo continua valendo.
        assertEquals(
            UsbStartupStage.USB_CONNECTING,
            stage(usb = UsbConnectionState.ACCESSORY_DETECTED, session = SessionState.STREAMING),
        )
    }

    @Test fun `phone approval wins over a started projection`() {
        // A aprovacao chega depois de um ou dois quadros: a imagem "comecou",
        // mas esta parada esperando o usuario.
        assertEquals(
            UsbStartupStage.AWAITING_APPROVAL,
            stage(session = SessionState.STREAMING, started = true, approval = true),
        )
    }

    @Test fun `a paused projection has its own screen`() {
        assertEquals(UsbStartupStage.PROJECTING, stage(session = SessionState.STREAMING, paused = true))
    }

    @Test fun `only connecting stages lock the device list`() {
        assertFalse(UsbStartupProgress.inProgress(UsbStartupStage.IDLE))
        assertTrue(UsbStartupProgress.inProgress(UsbStartupStage.USB_CONNECTING))
        assertTrue(UsbStartupProgress.inProgress(UsbStartupStage.STARTING_SESSION))
        assertTrue(UsbStartupProgress.inProgress(UsbStartupStage.WAITING_VIDEO))
        assertTrue(UsbStartupProgress.inProgress(UsbStartupStage.AWAITING_APPROVAL))
        assertFalse(UsbStartupProgress.inProgress(UsbStartupStage.PROJECTING))
    }

    @Test fun `slow notice after the threshold but never while waiting for approval`() {
        val limit = UsbStartupProgress.SLOW_AFTER_MS
        assertFalse(UsbStartupProgress.isSlow(UsbStartupStage.STARTING_SESSION, limit - 1))
        assertTrue(UsbStartupProgress.isSlow(UsbStartupStage.STARTING_SESSION, limit))
        assertTrue(UsbStartupProgress.isSlow(UsbStartupStage.WAITING_VIDEO, limit * 2))
        assertFalse(UsbStartupProgress.isSlow(UsbStartupStage.AWAITING_APPROVAL, limit * 2))
        assertFalse(UsbStartupProgress.isSlow(UsbStartupStage.IDLE, limit * 2))
    }

    @Test fun `each stage says what is happening`() {
        val usb = UsbConnectionState.CONNECTED
        assertEquals(
            "Iniciando o Android Auto…",
            UsbStartupProgress.status(UsbStartupStage.STARTING_SESSION, usb, true, null),
        )
        assertEquals(
            "Aguardando a imagem do celular…",
            UsbStartupProgress.status(UsbStartupStage.WAITING_VIDEO, usb, true, null),
        )
        assertEquals(
            "Aprove no Galaxy A54 para continuar",
            UsbStartupProgress.status(UsbStartupStage.AWAITING_APPROVAL, usb, true, "Galaxy A54"),
        )
        assertEquals(
            "Aprove no celular para continuar",
            UsbStartupProgress.status(UsbStartupStage.AWAITING_APPROVAL, usb, true, " "),
        )
        assertEquals(
            "Conectando ao celular…",
            UsbStartupProgress.status(
                UsbStartupStage.USB_CONNECTING, UsbConnectionState.CONNECTING, true, null,
            ),
        )
    }

    @Test fun `elapsed time shows only once the wait is noticeable`() {
        assertNull(UsbStartupProgress.detail(UsbStartupStage.STARTING_SESSION, 4_999))
        assertEquals("12 s", UsbStartupProgress.detail(UsbStartupStage.WAITING_VIDEO, 12_400))
        assertNull(UsbStartupProgress.detail(UsbStartupStage.IDLE, 60_000))
    }
}
