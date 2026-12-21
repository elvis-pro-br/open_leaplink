package com.leaplink.app.media

/**
 * Quando a música vai ao painel da central: na hora e, se algo mudar logo em
 * seguida, de novo [WINDOW_MS] depois, com o que tiver chegado.
 *
 * O celular manda a música aos pedaços (Carlinkit: título, artista e capa em
 * pacotes separados) ou repetida com capas diferentes em menos de 0,5 s (Android
 * Auto, carro 16/10 14:37). Publicar cada pedaço fazia o painel piscar; esperar
 * tudo chegar deixava a troca lenta. Assim a primeira informação aparece na hora
 * e o resto entra numa atualização só, ao fim da janela.
 *
 * Os prazos são absolutos: o que chega durante a janela não a adia.
 */
class PanelThrottle(private val clock: () -> Long, private val windowMs: Long = WINDOW_MS) {
    private var windowEnd = Long.MIN_VALUE

    /** Chegou algo novo: publicar daqui a quanto (0 = já, abrindo a janela). */
    @Synchronized fun delayFor(): Long {
        val now = clock()
        if (now >= windowEnd) {
            windowEnd = now + windowMs
            return 0L
        }
        return windowEnd - now
    }

    @Synchronized fun reset() {
        windowEnd = Long.MIN_VALUE
    }

    companion object {
        const val WINDOW_MS = 600L
    }
}
