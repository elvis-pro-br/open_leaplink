package com.leaplink.app.diagnostics

/**
 * Números ao vivo para o bloco "Qualidade" do painel do motorista.
 *
 * Quem já mede para o log publica aqui o último valor (campos voláteis, sem
 * fila nem fluxo); a tela do painel lê uma vez por segundo enquanto está visível.
 * Nada é calculado só para a tela.
 */
object LiveQuality {
    /** Nível do acumulador da música (fila + AudioTrack), em ms; `-1` sem medida. */
    @Volatile var mediaLevelMs: Int = -1
        private set
    /** Acúmulos de novo (cortes) da música desde o início do processo. */
    @Volatile var mediaRebuffers: Long = 0L
        private set
    /** Música descartada para não acumular atraso, em ms, desde o início do processo. */
    @Volatile var mediaDropMs: Long = 0L
        private set
    @Volatile var mediaAtMs: Long = 0L
        private set

    /** CarPlay: chegada até a entrada no decoder + decodificação (p50), em ms. */
    @Volatile var carPlayDelayMs: Int = -1
        private set
    /** CarPlay: toque até o próximo quadro recebido (p50), em ms; `-1` sem toque na janela. */
    @Volatile var carPlayTouchMs: Int = -1
        private set
    @Volatile var carPlayAtMs: Long = 0L
        private set

    /** Hotspot do LeapLink no ar: "2,4 GHz · canal 1"; `null` sem ele. */
    @Volatile var hotspot: String? = null

    /** Um segundo da música ([com.leaplink.app.audio.AudioFlowWindow]). */
    fun media(levelMs: Int, rebuffered: Boolean, dropMs: Int) {
        mediaLevelMs = levelMs
        if (rebuffered) mediaRebuffers++
        mediaDropMs += dropMs
        mediaAtMs = System.currentTimeMillis()
    }

    /** Uma janela de 5 s do vídeo do CarPlay ([com.leaplink.app.video.CarPlayVideoMetrics]). */
    fun carPlay(delayMs: Int, touchMs: Int) {
        carPlayDelayMs = delayMs
        if (touchMs >= 0) carPlayTouchMs = touchMs
        carPlayAtMs = System.currentTimeMillis()
    }
}
