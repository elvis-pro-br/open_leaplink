package com.leaplink.app.input

import com.leaplink.app.session.SessionState
import com.leaplink.app.transport.usb.carplay.CarPlaySessionState
import com.leaplink.app.transport.usb.carplay.CarPlayUiState

/** Connection/bootstrap is not projection and must not take native wheel controls. */
internal object ProjectionInputPolicy {
    /**
     * [externalStreaming]: um motor externo (o Carlinkit) com imagem na tela.
     * Sem ele aqui, o volante ficava parado com o dongle projetando: os
     * toques chegavam com `active=false` e nunca iam ao dongle.
     */
    fun isActive(
        androidAuto: SessionState,
        carPlay: CarPlaySessionState,
        externalStreaming: Boolean = false,
    ): Boolean = externalStreaming ||
        CarPlayUiState.sessionState(androidAuto, carPlay) == SessionState.STREAMING
}
