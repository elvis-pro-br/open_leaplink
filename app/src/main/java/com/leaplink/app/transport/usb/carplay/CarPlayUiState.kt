package com.leaplink.app.transport.usb.carplay

import com.leaplink.app.session.SessionState

/**
 * Como o estado do CarPlay aparece numa tela feita para o Android Auto.
 *
 * Separado em JVM puro para teste. A regra é uma só: o CarPlay **é dono da tela**
 * enquanto monta ou está montado; fora disso, quem manda é o Android Auto.
 */
object CarPlayUiState {

    fun ownsScreen(carPlay: CarPlaySessionState): Boolean =
        carPlay is CarPlaySessionState.Starting || carPlay is CarPlaySessionState.Active

    fun isProjecting(carPlay: CarPlaySessionState): Boolean =
        carPlay is CarPlaySessionState.Active && carPlay.media == CarPlayMediaProgress.PROJECTING

    /**
     * O [SessionState] que a tela usa.
     *
     * - montando → `CONNECTING`;
     * - controle de pé, mídia ainda a caminho → `CONNECTED` (é o que pendura a
     *   Surface no decoder: o primeiro quadro precisa ter onde aparecer);
     * - primeiro quadro desenhado → `STREAMING`.
     */
    fun sessionState(androidAuto: SessionState, carPlay: CarPlaySessionState): SessionState = when (carPlay) {
        CarPlaySessionState.Starting -> SessionState.CONNECTING
        is CarPlaySessionState.Active ->
            if (isProjecting(carPlay)) SessionState.STREAMING else SessionState.CONNECTED
        else -> androidAuto
    }

    /** A linha da tela inicial USB enquanto o CarPlay monta; `null` quando não é com ele. */
    fun homeStatus(carPlay: CarPlaySessionState): String? = when (carPlay) {
        CarPlaySessionState.Starting -> "Conectando ao iPhone…"
        CarPlaySessionState.AwaitingVpnConsent -> "Autorize a conexão do CarPlay na tela da central"
        is CarPlaySessionState.Active -> when (carPlay.media) {
            CarPlayMediaProgress.CONTROL_ONLY -> "Aguardando o iPhone abrir o CarPlay…"
            CarPlayMediaProgress.AIRPLAY_PAIRED, CarPlayMediaProgress.MEDIA_NEGOTIATED -> "Abrindo o CarPlay…"
            CarPlayMediaProgress.PROJECTING -> null
            CarPlayMediaProgress.RECONNECTING -> "Tentando reconectar…"
        }
        is CarPlaySessionState.Failed -> "O CarPlay não conectou (${carPlay.stage.name.lowercase()})"
        else -> null
    }
}
