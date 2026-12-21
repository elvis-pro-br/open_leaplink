package com.leaplink.app.transport.usb.carplay

import com.leaplink.app.session.SessionState
import com.leaplink.app.transport.usb.UsbConnectionState
import com.leaplink.app.transport.usb.carplay.CarPlayHandshake.Stage
import com.leaplink.app.ui.projection.UsbStartupProgress
import com.leaplink.app.ui.projection.UsbStartupStage
import org.junit.Assert.*
import org.junit.Test

/**
 * O CarPlay numa tela feita para o Android Auto: quem é dono da tela, que estado a
 * tela vê, e o tamanho de vídeo pedido ao iPhone.
 */
class CarPlayUiStateTest {
    @Test fun reconnectingReleasesInputWhileKeepingTheRecoveryOverlayAndSurface() {
        val state = CarPlaySessionState.Active(7000, CarPlayMediaProgress.RECONNECTING)
        assertFalse(CarPlayUiState.isProjecting(state))
        assertTrue(CarPlayUiState.ownsScreen(state))
        assertEquals(SessionState.CONNECTED, CarPlayUiState.sessionState(SessionState.IDLE, state))
        assertEquals("Tentando reconectar…", CarPlayUiState.homeStatus(state))
    }

    @Test fun carPlayOwnsTheScreenOnlyWhileStartingOrActive() {
        assertTrue(CarPlayUiState.ownsScreen(CarPlaySessionState.Starting))
        assertTrue(CarPlayUiState.ownsScreen(CarPlaySessionState.Active(7000)))
        assertFalse(CarPlayUiState.ownsScreen(CarPlaySessionState.Idle))
        assertFalse(CarPlayUiState.ownsScreen(CarPlaySessionState.Stopped))
        assertFalse(CarPlayUiState.ownsScreen(CarPlaySessionState.Failed(Stage.NCM_LINK_UP, "IOException")))
        assertFalse(CarPlayUiState.ownsScreen(CarPlaySessionState.AwaitingVpnConsent))
    }

    /** "Controle montado" não é "projetando": só o primeiro quadro desenhado vira STREAMING. */
    @Test fun streamingMeansAFrameOnScreen() {
        val aa = SessionState.IDLE
        assertEquals(SessionState.CONNECTING, CarPlayUiState.sessionState(aa, CarPlaySessionState.Starting))
        assertEquals(SessionState.CONNECTED, CarPlayUiState.sessionState(aa, CarPlaySessionState.Active(7000)))
        assertEquals(
            SessionState.CONNECTED,
            CarPlayUiState.sessionState(aa, CarPlaySessionState.Active(7000, CarPlayMediaProgress.MEDIA_NEGOTIATED)),
        )
        assertEquals(
            SessionState.STREAMING,
            CarPlayUiState.sessionState(aa, CarPlaySessionState.Active(7000, CarPlayMediaProgress.PROJECTING)),
        )
    }

    @Test fun withoutCarPlayTheScreenFollowsAndroidAuto() {
        for (aa in SessionState.entries) {
            assertEquals(aa, CarPlayUiState.sessionState(aa, CarPlaySessionState.Idle))
            assertEquals(aa, CarPlayUiState.sessionState(aa, CarPlaySessionState.Stopped))
        }
    }

    /** A tela inicial USB não fica dizendo "conecte o cabo" com o CarPlay montando. */
    @Test fun theUsbHomeShowsTheCarPlayStageUntilTheFirstFrame() {
        fun stage(carPlay: CarPlaySessionState) = UsbStartupProgress.stage(
            usb = UsbConnectionState.AWAITING_USER_SELECTION,
            session = SessionState.IDLE,
            projectionStarted = false,
            awaitingApproval = false,
            paused = false,
            carPlay = carPlay,
        )
        assertEquals(UsbStartupStage.CARPLAY_STARTING, stage(CarPlaySessionState.Starting))
        assertEquals(UsbStartupStage.CARPLAY_STARTING, stage(CarPlaySessionState.AwaitingVpnConsent))
        assertEquals(UsbStartupStage.CARPLAY_STARTING, stage(CarPlaySessionState.Active(7000)))
        assertEquals(
            UsbStartupStage.PROJECTING,
            stage(CarPlaySessionState.Active(7000, CarPlayMediaProgress.PROJECTING)),
        )
        assertFalse(UsbStartupProgress.overlayVisible(stage(CarPlaySessionState.Active(7000, CarPlayMediaProgress.PROJECTING))))
        assertEquals(
            "Autorize a conexão do CarPlay na tela da central",
            UsbStartupProgress.status(
                UsbStartupStage.CARPLAY_STARTING,
                UsbConnectionState.AWAITING_USER_SELECTION,
                deviceAttached = true,
                deviceName = null,
                carPlay = CarPlaySessionState.AwaitingVpnConsent,
            ),
        )
    }

    /** O AirPlay aceita qualquer tamanho: pede-se o próprio quadro, dentro dos limites do túnel. */
    @Test fun theVideoSizeIsTheFrameItselfWithinTheTunnelLimits() {
        assertEquals(1920 to 720, CarPlayAccessory.videoSizeFor(1920, 720))
        // Painel maior que o teto: escala mantendo a proporção.
        val (w, h) = CarPlayAccessory.videoSizeFor(2914, 1134)
        assertTrue(w <= 2560 && h <= 1440)
        assertEquals(2914.0 / 1134.0, w.toDouble() / h, 0.01)
        // Dimensões pares, para o H.264.
        assertEquals(0, CarPlayAccessory.videoSizeFor(1281, 721).first % 2)
        assertEquals(0, CarPlayAccessory.videoSizeFor(1281, 721).second % 2)
        // Quadro ainda não medido.
        assertEquals(1280 to 720, CarPlayAccessory.videoSizeFor(0, 0))
    }

    @Test fun thePhysicalWidthComesFromThePanelDensity() {
        // 1920 px a 160 dpi = 12 pol = 304,8 mm.
        assertEquals(305, CarPlayAccessory.physicalMm(1920, 160))
        assertNull(CarPlayAccessory.physicalMm(1920, 0))
        val config = CarPlayAccessory.airPlayConfig(1920, 720, panelDpi = 160)
        assertEquals(305, config.main.widthPhysicalMm)
        assertEquals(114, config.main.heightPhysicalMm)
        assertNull(CarPlayAccessory.airPlayConfig(1920, 720).main.widthPhysicalMm)
    }

    /** Mesmo mapa do upstream: play e pause físicos alternam; voz abre a Siri. */
    @Test fun steeringKeysMapToCarPlayPressesLikeTheUpstream() {
        assertEquals(CarPlayKeys.Action.Media(CarPlayKeys.NEXT), CarPlayKeys.actionFor(android.view.KeyEvent.KEYCODE_MEDIA_NEXT))
        assertEquals(CarPlayKeys.Action.Media(CarPlayKeys.PREVIOUS), CarPlayKeys.actionFor(android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS))
        assertEquals(CarPlayKeys.Action.Media(CarPlayKeys.PLAY_PAUSE), CarPlayKeys.actionFor(android.view.KeyEvent.KEYCODE_MEDIA_PLAY))
        assertEquals(CarPlayKeys.Action.Media(CarPlayKeys.PLAY_PAUSE), CarPlayKeys.actionFor(android.view.KeyEvent.KEYCODE_MEDIA_PAUSE))
        assertEquals(CarPlayKeys.Action.Siri, CarPlayKeys.actionFor(android.view.KeyEvent.KEYCODE_VOICE_ASSIST))
        // A F7 do volante GM, como o AA já trata.
        assertEquals(CarPlayKeys.Action.Media(CarPlayKeys.NEXT), CarPlayKeys.actionFor(android.view.KeyEvent.KEYCODE_F7))
        // Volume é do sistema, não do CarPlay.
        assertNull(CarPlayKeys.actionFor(android.view.KeyEvent.KEYCODE_VOLUME_UP))
    }
}
