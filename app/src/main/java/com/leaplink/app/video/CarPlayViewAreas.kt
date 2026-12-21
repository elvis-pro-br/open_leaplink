package com.leaplink.app.video

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * As duas áreas do CarPlay: com as barras da central visíveis e em tela cheia.
 *
 * O iPhone recebe o vídeo do **painel inteiro** e duas `viewAreas` no `/info`: a
 * primeira é o pedaço entre as barras, a segunda o painel todo. O gesto de tela cheia
 * troca de uma para a outra com `updateViewArea`, sem reconectar — o vídeo continua do
 * mesmo tamanho e o iPhone só redesenha a UI dentro da área nova (fora dela fica preto,
 * escondido atrás das barras). Antes o vídeo era pedido no tamanho do quadro do
 * momento, e alternar a tela cheia só mostrava faixas (teste de campo de 15/10/2026).
 *
 * [ProjectionScreen][com.leaplink.app.ui.projection.ProjectionScreen] informa o painel e
 * as barras ([reportPanel]); o controlador do CarPlay monta o plano ao conectar
 * ([plan]) e o publica em [active] enquanto a sessão vive.
 */
object CarPlayViewAreas {
    /** Liga o recurso. false volta ao vídeo do tamanho do quadro. */
    const val ENABLED = true

    const val AREA_WITH_BARS = 0
    const val AREA_FULLSCREEN = 1

    /** Uma área em pixels do vídeo. */
    data class Area(val originX: Int, val originY: Int, val width: Int, val height: Int)

    /**
     * O plano de uma sessão: o vídeo pedido, as duas áreas e o painel de onde saíram.
     * [barTop]..[barRight] são as barras em pixels do painel, para a tela posicionar a
     * imagem do painel inteiro por trás delas.
     */
    data class Plan(
        val videoWidth: Int,
        val videoHeight: Int,
        val panelWidth: Int,
        val panelHeight: Int,
        val barTop: Int,
        val barBottom: Int,
        val barLeft: Int,
        val barRight: Int,
        val areas: List<Area>,
        val initialArea: Int,
    )

    @Volatile private var panel: IntArray? = null

    private val _active = MutableStateFlow<Plan?>(null)
    /** O plano da sessão viva, ou null quando o CarPlay usa o vídeo do tamanho do quadro. */
    val active: StateFlow<Plan?> = _active.asStateFlow()

    /** O painel inteiro e as barras do modo com barras, em pixels do painel. */
    fun reportPanel(width: Int, height: Int, top: Int, bottom: Int, left: Int, right: Int) {
        if (width <= 0 || height <= 0) return
        panel = intArrayOf(width, height, top.coerceAtLeast(0), bottom.coerceAtLeast(0),
            left.coerceAtLeast(0), right.coerceAtLeast(0))
    }

    /**
     * O plano para um vídeo de [videoWidth]×[videoHeight] pedido para o painel, ou null
     * sem painel medido ou sem barra nenhuma (aí uma área só basta).
     */
    fun plan(videoWidth: Int, videoHeight: Int, fullscreen: Boolean): Plan? {
        if (!ENABLED) return null
        val p = panel ?: return null
        val pw = p[0]; val ph = p[1]; val top = p[2]; val bottom = p[3]; val left = p[4]; val right = p[5]
        if (top + bottom + left + right == 0 || videoWidth <= 0 || videoHeight <= 0) return null
        val sx = videoWidth.toDouble() / pw
        val sy = videoHeight.toDouble() / ph
        // Pares: o iPhone desenha em pixels inteiros e o H.264 trabalha em blocos.
        fun even(v: Double) = Math.round(v).toInt() and 1.inv()
        val ox = even(left * sx)
        val oy = even(top * sy)
        val w = (videoWidth - ox - even(right * sx)).coerceAtLeast(2)
        val h = (videoHeight - oy - even(bottom * sy)).coerceAtLeast(2)
        return Plan(
            videoWidth, videoHeight, pw, ph, top, bottom, left, right,
            areas = listOf(Area(ox, oy, w, h), Area(0, 0, videoWidth, videoHeight)),
            initialArea = if (fullscreen) AREA_FULLSCREEN else AREA_WITH_BARS,
        )
    }

    /** A sessão subiu com [plan] (ou sem plano). */
    fun activate(plan: Plan?) { _active.value = plan }

    /** O painel medido, para pedir o vídeo do tamanho dele. */
    fun panelSize(): Pair<Int, Int>? = panel?.let { it[0] to it[1] }
}
