package com.leaplink.app.diagnostics

/**
 * Perda da projeção em janela deslizante, a mesma conta do bloco "Qualidade" do painel do
 * motorista e do balão do Wi-Fi da central: quadros de vídeo descartados sobre recebidos nos
 * últimos [windowSeconds], e música descartada ([LiveQuality.mediaDropMs]) sobre o tempo da
 * janela. Quem chama põe uma amostra por segundo e guarda a instância; nada é medido aqui.
 */
class LinkLossWindow(private val windowSeconds: Int = 10, private val keepSeconds: Int = 60) {
    private class Sample(val received: Long, val dropped: Long, val audioDropMs: Long, val rebuffers: Long)

    private val history = ArrayDeque<Sample>()

    /** Uma amostra (contadores acumulados). Contadores do vídeo que voltaram (decoder novo) recomeçam a janela. */
    fun add(
        framesReceived: Long,
        framesDropped: Long,
        audioDropMs: Long = LiveQuality.mediaDropMs,
        rebuffers: Long = LiveQuality.mediaRebuffers,
    ) {
        val last = history.lastOrNull()
        if (last != null && (framesReceived < last.received || framesDropped < last.dropped)) history.clear()
        history.addLast(Sample(framesReceived, framesDropped, audioDropMs, rebuffers))
        while (history.size > keepSeconds + 1) history.removeFirst()
    }

    fun clear() = history.clear()

    /** A janela inteira já foi amostrada; antes disso a porcentagem oscila demais para decidir algo. */
    val full: Boolean get() = history.size > windowSeconds

    private fun windowStartIndex() = maxOf(0, history.size - 1 - windowSeconds)

    /** Vídeo: descartados sobre recebidos na janela, em %. */
    fun videoDropPct(): Float {
        if (history.size < 2) return 0f
        val a = history[windowStartIndex()]
        val b = history.last()
        val received = b.received - a.received
        return if (received > 0) (b.dropped - a.dropped) * 100f / received else 0f
    }

    /** Música: tempo descartado sobre o tempo da janela, em %. */
    fun audioDropPct(): Float {
        if (history.size < 2) return 0f
        val start = windowStartIndex()
        val elapsedMs = (history.size - 1 - start) * 1000L
        val dropped = history.last().audioDropMs - history[start].audioDropMs
        return if (elapsedMs > 0) (dropped * 100f / elapsedMs).coerceAtMost(100f) else 0f
    }

    /** A perda da conexão: a pior das duas. */
    fun lossPct(): Float = maxOf(videoDropPct(), audioDropPct())

    /** Cortes da música (acúmulos de novo) no histórico guardado, até [keepSeconds]. */
    fun rebuffersKept(): Int =
        if (history.size < 2) 0 else (history.last().rebuffers - history.first().rebuffers).toInt()
}
