package com.leaplink.app.ui.projection

import com.leaplink.app.session.SessionState
import com.leaplink.app.transport.usb.UsbConnectionState

/**
 * Em que ponto está o caminho entre o cabo e a primeira imagem.
 *
 * Até a 0.3.7 a tela inicial USB sumia quando o **cabo** ficava pronto
 * (`UsbConnectionState.CONNECTED`), mas o Android Auto ainda tinha de
 * negociar a sessão e mandar o primeiro quadro. Nesse intervalo o modo USB
 * não mostrava aviso nenhum — o `ConnectionHud` é desligado no USB — e o app
 * parecia travado. Agora a tela fica até a imagem aparecer, dizendo a etapa.
 *
 * By fmuniz.
 */
internal enum class UsbStartupStage {
    /** Nada em andamento: esperando o cabo ou a escolha do usuário. */
    IDLE,
    /** Cabo: permissão, troca para modo acessório, abertura dos endpoints. */
    USB_CONNECTING,
    /** Cabo pronto; o Android Auto negocia a sessão (criptografia, serviços). */
    STARTING_SESSION,
    /** Sessão aberta; esperando o primeiro quadro de vídeo. */
    WAITING_VIDEO,
    /** O celular mandou um quadro e parou: espera o usuário aprovar algo nele. */
    AWAITING_APPROVAL,
    /** O CarPlay monta (ou espera a autorização de VPN): quem fala é ele. */
    CARPLAY_STARTING,
    /** Imagem na tela, ou projeção pausada (que tem aviso próprio). */
    PROJECTING,
}

/** Regras da tela inicial USB durante a conexão; separadas para teste sem Compose. */
internal object UsbStartupProgress {

    /** Sem imagem depois disso, a tela oferece reconectar. */
    const val SLOW_AFTER_MS = 30_000L

    /** Abaixo disso o tempo decorrido não aparece: só ruído numa conexão normal. */
    const val SHOW_ELAPSED_AFTER_MS = 5_000L

    /**
     * @param projectionStarted já chegou quadro do decodificador desta
     *   sessão — ver `ProjectionViewModel.projectionStarted`.
     */
    fun stage(
        usb: UsbConnectionState,
        session: SessionState,
        projectionStarted: Boolean,
        awaitingApproval: Boolean,
        paused: Boolean,
        wirelessTransport: Boolean = false,
        carPlay: com.leaplink.app.transport.usb.carplay.CarPlaySessionState =
            com.leaplink.app.transport.usb.carplay.CarPlaySessionState.Idle,
    ): UsbStartupStage = when {
        // O CarPlay não passa pelo estado do cabo do AA (não há modo acessório):
        // enquanto ele monta, a etapa é dele, e a imagem conta pelo primeiro quadro
        // desenhado que ele mesmo relata.
        carPlay is com.leaplink.app.transport.usb.carplay.CarPlaySessionState.Active &&
            carPlay.media == com.leaplink.app.transport.usb.carplay.CarPlayMediaProgress.PROJECTING ->
            UsbStartupStage.PROJECTING
        com.leaplink.app.transport.usb.carplay.CarPlayUiState.ownsScreen(carPlay) ||
            carPlay == com.leaplink.app.transport.usb.carplay.CarPlaySessionState.AwaitingVpnConsent ->
            UsbStartupStage.CARPLAY_STARTING
        paused -> UsbStartupStage.PROJECTING
        wirelessTransport && projectionStarted -> UsbStartupStage.PROJECTING
        wirelessTransport && (session == SessionState.CONNECTED || session == SessionState.STREAMING) -> UsbStartupStage.WAITING_VIDEO
        wirelessTransport && session == SessionState.CONNECTING -> UsbStartupStage.STARTING_SESSION
        // A imagem já chega: o estado do cabo não esconde o vídeo. No C10 (24/10/2026,
        // teste100) duas trocas AOA em paralelo deixaram o cabo em ACCESSORY_DETECTED
        // com a sessão no ar, e a tela inicial ficou por cima: som sem imagem.
        session == SessionState.STREAMING && projectionStarted && !awaitingApproval -> UsbStartupStage.PROJECTING
        usb != UsbConnectionState.CONNECTED ->
            if (UsbHomeText.isConnecting(usb)) UsbStartupStage.USB_CONNECTING
            else UsbStartupStage.IDLE
        // Antes de projectionStarted: a aprovação chega depois de um ou dois
        // quadros, quando a imagem já "começou" mas está parada.
        awaitingApproval -> UsbStartupStage.AWAITING_APPROVAL
        projectionStarted -> UsbStartupStage.PROJECTING
        session == SessionState.CONNECTED || session == SessionState.STREAMING ->
            UsbStartupStage.WAITING_VIDEO
        else -> UsbStartupStage.STARTING_SESSION
    }

    fun overlayVisible(stage: UsbStartupStage): Boolean = stage != UsbStartupStage.PROJECTING

    /**
     * Conexão em andamento. Enquanto isso a lista de aparelhos não responde a
     * toque: tocar num aparelho reinicia a conexão e derrubaria a que está a
     * caminho.
     */
    fun inProgress(stage: UsbStartupStage): Boolean = when (stage) {
        UsbStartupStage.USB_CONNECTING,
        UsbStartupStage.STARTING_SESSION,
        UsbStartupStage.WAITING_VIDEO,
        UsbStartupStage.CARPLAY_STARTING,
        UsbStartupStage.AWAITING_APPROVAL -> true
        UsbStartupStage.IDLE,
        UsbStartupStage.PROJECTING -> false
    }

    /**
     * A conexão está demorando. Não vale para [UsbStartupStage.AWAITING_APPROVAL]:
     * ali quem demora é o usuário no celular, e reconectar não ajuda.
     */
    fun isSlow(stage: UsbStartupStage, elapsedMs: Long): Boolean =
        inProgress(stage) && stage != UsbStartupStage.AWAITING_APPROVAL &&
            elapsedMs >= SLOW_AFTER_MS

    fun status(
        stage: UsbStartupStage,
        usb: UsbConnectionState,
        deviceAttached: Boolean,
        deviceName: String?,
        carPlay: com.leaplink.app.transport.usb.carplay.CarPlaySessionState =
            com.leaplink.app.transport.usb.carplay.CarPlaySessionState.Idle,
    ): String = when (stage) {
        UsbStartupStage.CARPLAY_STARTING ->
            com.leaplink.app.transport.usb.carplay.CarPlayUiState.homeStatus(carPlay) ?: "Conectando ao CarPlay…"
        UsbStartupStage.IDLE,
        UsbStartupStage.USB_CONNECTING -> UsbHomeText.statusFor(usb, deviceAttached)
        UsbStartupStage.STARTING_SESSION -> "Iniciando o Android Auto…"
        UsbStartupStage.WAITING_VIDEO -> "Aguardando a imagem do celular…"
        UsbStartupStage.AWAITING_APPROVAL ->
            "Aprove no ${deviceName?.ifBlank { null } ?: "celular"} para continuar"
        UsbStartupStage.PROJECTING -> ""
    }

    /** Segunda linha da etapa, ou null quando não há o que acrescentar. */
    fun detail(stage: UsbStartupStage, elapsedMs: Long): String? = when {
        stage == UsbStartupStage.AWAITING_APPROVAL ->
            "O Android Auto do celular está esperando uma confirmação."
        inProgress(stage) && elapsedMs >= SHOW_ELAPSED_AFTER_MS -> "${elapsedMs / 1000} s"
        else -> null
    }
}
