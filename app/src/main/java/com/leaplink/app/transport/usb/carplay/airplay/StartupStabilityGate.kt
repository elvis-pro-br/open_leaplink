package com.leaplink.app.transport.usb.carplay.airplay

/**
 * Portão de estabilidade do começo da projeção sem fio (pedido do dono, 23/10/2026).
 *
 * No C10 (23/10, 0.4.0k) o Wi-Fi Direct engasgou nos primeiros 20 s: o vídeo ficou até
 * 4,4 s parado, a música perdeu rajadas de 18 e 54 pacotes e depois foi cortada para
 * caber no teto. Aqui, do primeiro pacote em diante, o fluxo é medido e descartado até
 * passar [STABLE_MS] sem perda; só então é entregue — e o áudio acumula o alvo
 * normal antes de tocar. Uma vez liberado, fica liberado até o fim da sessão: o portão
 * é da projeção, não de cada fluxo. Nenhum tamanho de buffer muda.
 *
 * Perda é um pacote que faltou na sequência RTP ou um intervalo de chegada de
 * [stallMs] ou mais. Se a rede nunca firmar, [MAX_WAIT_MS] libera assim mesmo, para
 * a projeção não ficar muda ou sem imagem.
 */
class StartupStabilityGate(
    private val label: String,
    private val stallMs: Long,
    private val onDiagnostic: (String) -> Unit,
    private val nowNanos: () -> Long = System::nanoTime,
) {
    private var started = false
    private var startNanos = 0L
    private var lastNanos = 0L
    private var stableSinceNanos = 0L
    private var nextSequence = -1
    private var losses = 0
    private var discarded = 0

    @Volatile var released = false
        private set

    /**
     * Um pacote chegou em [arrivalNanos]; [sequence] é o RTP, ou `null` num fluxo sem
     * sequência (o vídeo vem por TCP). `true`: entregar este e todos os seguintes.
     * `false`: descartar.
     */
    @Synchronized fun admit(arrivalNanos: Long = nowNanos(), sequence: Int? = null): Boolean {
        if (released) return true
        if (!started) {
            started = true
            startNanos = arrivalNanos
            stableSinceNanos = arrivalNanos
            onDiagnostic("Startup gate $label medindo: libera com ${STABLE_MS} ms sem perda (teto ${MAX_WAIT_MS} ms)")
        } else {
            val stalled = arrivalNanos - lastNanos >= stallMs * 1_000_000L
            val gap = sequence != null && nextSequence >= 0 && sequence != nextSequence
            if (stalled || gap) {
                stableSinceNanos = arrivalNanos
                losses++
            }
        }
        lastNanos = arrivalNanos
        if (sequence != null) nextSequence = (sequence + 1) and 0xffff
        val stable = arrivalNanos - stableSinceNanos >= STABLE_MS * 1_000_000L
        val timedOut = arrivalNanos - startNanos >= MAX_WAIT_MS * 1_000_000L
        if (!stable && !timedOut) {
            discarded++
            return false
        }
        released = true
        onDiagnostic("Startup gate $label liberado motivo=${if (stable) "estavel" else "teto"} " +
            "esperaMs=${(arrivalNanos - startNanos) / 1_000_000} perdas=$losses descartados=$discarded")
        return true
    }

    companion object {
        const val STABLE_MS = 1_500L
        /** Abaixo do prazo do primeiro quadro (45 s) e do que alguém espera olhando a tela. */
        const val MAX_WAIT_MS = 8_000L
        /** A música chega a cada ~21 ms; no trecho bom do 23/10 o maior intervalo foi 673 ms. */
        const val AUDIO_STALL_MS = 1_000L
        /** O vídeo só vem quando a tela muda; no trecho bom do 23/10 o maior intervalo foi 840 ms. */
        const val VIDEO_STALL_MS = 1_200L
    }
}
