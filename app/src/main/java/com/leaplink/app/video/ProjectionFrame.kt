package com.leaplink.app.video

/**
 * O **quadro de projeção**: a região do painel onde qualquer protocolo
 * desenha.
 *
 * Um só para os três (Android Auto, CarPlay, Carlinkit). O quadro é a mesma
 * conta para todos — padding do modo de tela, barras do sistema e recortes do
 * painel. O que varia por protocolo é **o que cabe dentro** do quadro, e isso
 * é [ProjectionGeometry]; aqui só se decide o retângulo.
 *
 * A separação importa porque até a 0.3.6 esta conta vivia solta dentro do
 * `ProjectionScreen`, misturada com a regra de margem do Android Auto. Ligar
 * CarPlay ou Carlinkit sobre aquilo significaria copiar a conta com a regra do
 * AA dentro — que é justamente a parte que não serve para eles.
 */
object ProjectionFrame {

    /** Reservas por borda, em pixels do painel. */
    data class Insets(
        val top: Int = 0,
        val bottom: Int = 0,
        val left: Int = 0,
        val right: Int = 0,
    ) {
        val vertical: Int get() = top + bottom
        val horizontal: Int get() = left + right
    }

    /**
     * Modos de tela guardados nas preferências (ver MainActivity.applyDisplayMode).
     *
     * A tela de configurações oferece só dois — "Tela cheia" ligado
     * ([MODE_FULLSCREEN_IMMERSIVE]) ou desligado ([MODE_SYSTEM_UI_VISIBLE]) —
     * porque o enquadramento tem de ser o mesmo para todos os protocolos, com
     * o mínimo de ajuste. Os dois intermediários continuam tratados aqui e na
     * MainActivity: um valor já gravado por uma versão de teste com o seletor
     * de quatro modos ainda produz um quadro coerente.
     */
    const val MODE_SYSTEM_UI_VISIBLE = "system_ui_visible"
    const val MODE_STATUS_BAR_HIDDEN = "status_bar_hidden"
    const val MODE_NAV_BAR_HIDDEN = "nav_bar_hidden"
    const val MODE_FULLSCREEN_IMMERSIVE = "fullscreen_immersive"

    /**
     * Reservas do quadro.
     *
     * As barras chegam medidas **ignorando a visibilidade** (o espaço que a
     * barra ocupa quando está à mostra): o CarSystemUI do AAOS nem sempre
     * atualiza os insets ao esconder uma barra, e o quadro tem de depender só
     * do modo escolhido, não do meio de uma animação.
     *
     * Cada modo reserva exatamente as barras que deixa visíveis — o mesmo
     * critério do AutoPlay:
     * - [MODE_SYSTEM_UI_VISIBLE]: as duas barras e o recorte do painel.
     * - [MODE_STATUS_BAR_HIDDEN]: só a barra de navegação.
     * - [MODE_NAV_BAR_HIDDEN]: só a barra de status.
     * - [MODE_FULLSCREEN_IMMERSIVE]: nada; a projeção ocupa o painel inteiro.
     *
     * Nos modos que escondem barra a projeção avança sobre o recorte, porque
     * a janela é aberta com `LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS`.
     *
     * Vale para os três protocolos sem exceção — é o pedaço de painel que
     * sobra, e isso não depende de quem está do outro lado do cabo.
     *
     * By fmuniz.
     */
    fun insets(
        displayMode: String,
        statusBars: Insets,
        navigationBars: Insets,
        displayCutout: Insets,
    ): Insets = when (displayMode) {
        MODE_SYSTEM_UI_VISIBLE -> max(statusBars, navigationBars, displayCutout)
        MODE_STATUS_BAR_HIDDEN -> navigationBars
        MODE_NAV_BAR_HIDDEN -> statusBars
        else -> Insets()
    }

    private fun max(vararg all: Insets): Insets = Insets(
        top = all.maxOf { it.top },
        bottom = all.maxOf { it.bottom },
        left = all.maxOf { it.left },
        right = all.maxOf { it.right },
    )

    /**
     * O quadro em pixels, já descontadas as reservas.
     *
     * Nunca devolve zero ou negativo com um painel válido: reservas somadas
     * maiores que o painel deixariam a projeção sem área e sem forma de o
     * usuário voltar atrás olhando a tela.
     */
    fun rect(panelWidthPx: Int, panelHeightPx: Int, insets: Insets): Pair<Int, Int> {
        if (panelWidthPx <= 0 || panelHeightPx <= 0) return 0 to 0
        val w = (panelWidthPx - insets.horizontal).coerceAtLeast(1)
        val h = (panelHeightPx - insets.vertical).coerceAtLeast(1)
        return w to h
    }
}
