package com.leaplink.app.video

/**
 * Tamanho da interface do Android Auto, em cinco passos fixos.
 *
 * O auto-DPI herdado do GM ([AutoDpiPolicy]) deriva a densidade do
 * `panelDensityDpi` que a central reporta. Na LeapOS do C10 isso cai para
 * ~130 ppp e o Android Auto desenha ícones e texto pequenos demais para ler
 * de relance — medido em campo em 07/10/2026. Em vez de corrigir a medição
 * por modelo de central, o usuário escolhe o tamanho direto, e o valor
 * escolhido vai inteiro para a negociação (ver `SessionManager`, ramo manual).
 *
 * Densidade maior = cada dp ocupa mais pixels = interface maior. A faixa
 * 180–300 cobre o que foi validado em campo no C10; 240 é o centro e o
 * padrão.
 */
enum class UiScaleLevel(
    /** Posição na escala, de -2 a +2. 0 é o padrão. */
    val step: Int,
    /** Densidade em ppp enviada ao celular na negociação de vídeo. */
    val dpi: Int,
    val label: String,
) {
    MUITO_PEQUENO(-2, 120, "Muito pequeno"),
    PEQUENO(-1, 180, "Pequeno"),
    MEDIO(0, 240, "Médio"),
    GRANDE(1, 300, "Grande"),
    MUITO_GRANDE(2, 360, "Muito grande"),
    ;

    /** "Médio · 240 ppp" — rótulo único para a linha de configuração. */
    val summary: String get() = "$label · $dpi ppp"

    companion object {
        val DEFAULT: UiScaleLevel = MEDIO

        /** Densidade padrão, usada como `DEFAULT_AA_DPI`. */
        const val DEFAULT_DPI: Int = 240

        val ordered: List<UiScaleLevel> = entries.sortedBy { it.step }

        fun fromStep(step: Int): UiScaleLevel =
            entries.firstOrNull { it.step == step } ?: DEFAULT

        /**
         * Nível correspondente a uma densidade salva.
         *
         * Instalações antigas guardaram valores fora da escala (o padrão
         * anterior era 160, e o auto-DPI gravava o que tivesse medido), então
         * qualquer valor é aceito e resolvido para o passo mais próximo em vez
         * de cair no padrão silenciosamente.
         */
        fun fromDpi(dpi: Int): UiScaleLevel =
            if (dpi <= 0) DEFAULT
            else ordered.minBy { kotlin.math.abs(it.dpi - dpi) }
    }
}
