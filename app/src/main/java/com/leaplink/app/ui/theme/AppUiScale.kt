package com.leaplink.app.ui.theme

/**
 * Tamanho das telas do próprio LeapLink — separado de
 * [com.leaplink.app.video.UiScaleLevel], que descreve a tela ao celular e foi
 * validado em 240 no carro.
 *
 * Dimensionado para o painel do C10: 14,5" e 2560×1440, cerca de 203 ppp,
 * lido a uns 70 cm — mais que o dobro da distância de um celular. A LeapOS
 * reporta densidade baixa e o Material desenhava tudo minúsculo no vidro
 * (teste de 07/10/2026). Com o padrão de 320 ppp (×2), o texto de corpo de
 * 21 sp sai com ~42 px ≈ 5,3 mm e o alvo de toque mínimo (64 dp) com ~16 mm,
 * ainda sobrando 1280×720 dp de área útil.
 *
 * O valor vai direto para o `LocalDensity` do Compose (ver `MainActivity`);
 * não mexe na Configuration, então a geometria da projeção continua lendo a
 * densidade real do painel.
 */
enum class AppUiScale(
    /** Posição na escala, de -2 a +2. */
    val step: Int,
    val dpi: Int,
    val label: String,
) {
    MUITO_PEQUENO(-2, 220, "Muito pequeno"),
    PEQUENO(-1, 270, "Pequeno"),
    MEDIO(0, 320, "Médio"),
    GRANDE(1, 380, "Grande"),
    MUITO_GRANDE(2, 440, "Muito grande"),
    ;

    val summary: String get() = "$label · $dpi ppp"

    companion object {
        // Padrão de 220 ppp desde 20/10 (pedido do usuário: as telas ficavam grandes demais).
        val DEFAULT: AppUiScale = MUITO_PEQUENO
        const val DEFAULT_DPI: Int = 220

        val ordered: List<AppUiScale> = entries.sortedBy { it.step }

        /** Passo mais próximo de uma densidade salva (inclusive as da 0.3.5, de 120 a 360). */
        fun fromDpi(dpi: Int): AppUiScale =
            if (dpi <= 0) DEFAULT else ordered.minBy { kotlin.math.abs(it.dpi - dpi) }
    }
}
