// Portado em parte do núcleo shared do DiPlay/xcertplay (GPL-3.0).
// Origem: airplay/CarPlayClusterDisplay.kt; ver docs/PORTING-CARPLAY.md.
package com.leaplink.app.transport.usb.carplay.airplay

/**
 * A segunda tela do CarPlay (`altScreen`, fluxo de vídeo 111), por enquanto **só como
 * sondagem**: a central a declara no `/info`, o iPhone desenha o mapa do painel nela e
 * o LeapLink só mede o que chega — nada vai para a tela.
 *
 * É o passo 1 de `docs/CARPLAY-PAINEL-MANOBRAS.md`: saber se o iPhone abre esse vídeo
 * no C10, com que tamanho, codec e taxa, antes de decodificar quadros (passo 2) e de
 * levar o cartão de manobra ao painel (passo 3).
 *
 * Tamanho como no DiPlay: 83% do painel de 1920×720 do C10 (1600×600, altura múltipla
 * de 8); o iPhone desenha e quem mostra escala. Sem entrada (`primaryInputDevice` 0).
 */
object CarPlayClusterProbe {
    /** O mapa do painel, um dos `altScreenURLs` que o iPhone oferece. */
    const val MAP_URL = "maps:/car/instrumentcluster/map"

    /** O cartão de manobra pronto, desenhado pelo iPhone. */
    const val TURN_CARD_URL = "maps:/car/instrumentcluster/instructioncard"

    /** As telas do painel do C10 (displays 1 e 2 do Android). */
    private const val PANEL_WIDTH = 1920
    private const val PANEL_HEIGHT = 720
    private const val SCALE_PERCENT = 83
    private const val WIDTH_PHYSICAL_MM = 292 // painel de 12,3" 8:3; o Apple Maps ignora aqui
    private const val FPS = 30

    fun config(initialUrl: String = MAP_URL): AirPlayDisplayConfig {
        val height = roundTo8(PANEL_HEIGHT * SCALE_PERCENT / 100.0)
        val width = roundTo8(height * PANEL_WIDTH.toDouble() / PANEL_HEIGHT)
        // Margens iguais (8%): sem a medida do painel do C10, o carro fica no centro.
        val inset = AirPlayInsets(
            top = height * 8 / 100, bottom = height * 8 / 100,
            left = width * 8 / 100, right = width * 8 / 100,
        )
        return AirPlayDisplayConfig(
            widthPixels = width,
            heightPixels = height,
            widthPhysicalMm = WIDTH_PHYSICAL_MM,
            heightPhysicalMm = Math.round(WIDTH_PHYSICAL_MM * height.toDouble() / width).toInt(),
            fps = FPS,
            primaryInputDevice = 0,
            features = 0,
            initialUrl = initialUrl,
            safeArea = inset,
            safeAreaDrawOutside = true,
        )
    }

    /**
     * "Mapa no painel do motorista": a área do mapa do painel do C10 é o quadrado da
     * direita do display 2 (720×720, como a TextureView da navegação Neusoft). A margem
     * de cima fica para o cartão de manobra nativo e a de baixo para a faixa de status
     * do painel (foto de 20/10); o iPhone desenha o mapa por baixo delas, mas mantém
     * seus elementos fora.
     */
    fun mapConfig(initialUrl: String = MAP_URL): AirPlayDisplayConfig = AirPlayDisplayConfig(
        widthPixels = MAP_SIZE,
        heightPixels = MAP_SIZE,
        widthPhysicalMm = MAP_PHYSICAL_MM,
        heightPhysicalMm = MAP_PHYSICAL_MM,
        fps = FPS,
        primaryInputDevice = 0,
        features = 0,
        initialUrl = initialUrl,
        safeArea = AirPlayInsets(top = MAP_TOP_INSET, bottom = MAP_BOTTOM_INSET),
        safeAreaDrawOutside = true,
    )

    /** Lado do quadrado do mapa no painel, em pixels. */
    const val MAP_SIZE = 720
    private const val MAP_PHYSICAL_MM = WIDTH_PHYSICAL_MM * MAP_SIZE / PANEL_WIDTH
    private const val MAP_TOP_INSET = 144
    private const val MAP_BOTTOM_INSET = 72

    private fun roundTo8(value: Double): Int = (Math.round(value / 8) * 8).toInt().coerceAtLeast(8)

    /**
     * Conta o que chega pela segunda tela e devolve uma linha de log a cada
     * [REPORT_EVERY_NANOS]: quadros, quadros-chave, kbit/s e o maior intervalo.
     */
    class Meter(private val nowNanos: () -> Long = System::nanoTime) {
        private var windowStart = nowNanos()
        private var frames = 0
        private var bytes = 0L
        private var maxGapNanos = 0L
        private var lastFrameNanos = 0L
        var totalFrames = 0L
            private set

        fun onFrame(size: Int): String? {
            val now = nowNanos()
            if (lastFrameNanos != 0L) maxGapNanos = maxOf(maxGapNanos, now - lastFrameNanos)
            lastFrameNanos = now
            frames++
            totalFrames++
            bytes += size
            val elapsed = now - windowStart
            if (elapsed < REPORT_EVERY_NANOS) return null
            val seconds = elapsed / 1e9
            val line = "carplay cluster probe window=${(seconds * 1000).toLong()}ms frames=$frames " +
                "fps=${"%.1f".format(frames / seconds)} kbps=${(bytes * 8 / 1000 / seconds).toLong()} " +
                "maxGapMs=${maxGapNanos / 1_000_000} total=$totalFrames"
            windowStart = now
            frames = 0
            bytes = 0
            maxGapNanos = 0
            return line
        }

        companion object {
            const val REPORT_EVERY_NANOS = 10_000_000_000L
        }
    }
}
