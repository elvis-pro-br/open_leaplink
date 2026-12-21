package com.leaplink.app.transport.usb.carplay

/**
 * Espera do primeiro quadro do CarPlay sem fio depois de o AirPlay negociar a mídia.
 *
 * Antes era um prazo fixo de [limitMs] contado sempre. Com o LeapLink em segundo plano
 * não há tela para desenhar, o primeiro quadro nunca aparece e a conexão era derrubada
 * mesmo com o vídeo chegando: no C10 (27/10/2026, teste107) seis quedas seguidas, uma a
 * cada ~70 s, enquanto outro app estava na central. Agora o tempo sem quadro só conta com
 * a tela à vista; em segundo plano a conexão só cai se a mídia parar de chegar pelo mesmo
 * prazo (aí o enlace morreu de verdade).
 */
internal class CarPlayFirstFrameWatch(private val limitMs: Long, startedAtMs: Long) {
    enum class Verdict { WAITING, NO_FRAME_ON_SCREEN, NO_MEDIA }

    private var visibleWaitMs = 0L
    private var lastTickMs = startedAtMs
    private var lastMediaMs = startedAtMs

    /** Chegou um pacote de mídia (áudio ou vídeo) desta sessão. */
    @Synchronized fun onMedia(nowMs: Long) {
        lastMediaMs = maxOf(lastMediaMs, nowMs)
    }

    /** O tempo passou até [nowMs]; [visible] diz se a tela do LeapLink esteve à vista. */
    @Synchronized fun tick(nowMs: Long, visible: Boolean): Verdict {
        val elapsed = (nowMs - lastTickMs).coerceAtLeast(0L)
        lastTickMs = nowMs
        if (visible) visibleWaitMs += elapsed
        return when {
            visibleWaitMs >= limitMs -> Verdict.NO_FRAME_ON_SCREEN
            nowMs - lastMediaMs >= limitMs -> Verdict.NO_MEDIA
            else -> Verdict.WAITING
        }
    }

    /** O tempo já esperado com a tela à vista, para o log. */
    @get:Synchronized val visibleWaitedMs: Long get() = visibleWaitMs
}
