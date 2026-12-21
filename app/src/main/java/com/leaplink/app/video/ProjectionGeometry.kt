package com.leaplink.app.video

import com.leaplink.app.protocol.ProtocolKind

/**
 * O que cabe dentro do quadro de projeção, por protocolo.
 *
 * [ProjectionFrame] decide o retângulo; esta é a outra metade: dado o quadro
 * e o tamanho do frame decodificado, onde a imagem útil fica e como ela é
 * escalada. É aqui que moram as peculiaridades de cada protocolo.
 *
 * ## Android Auto
 *
 * O frame do codec é **maior** que a imagem útil. O Android Auto aceita
 * `width_margin`/`height_margin` na negociação e desenha a UI no canto
 * superior esquerdo, deixando as faixas de margem pintadas à direita e
 * embaixo. Medido em Pixel e em Samsung: o telefone ignora
 * `UiConfig.margins` e alinha no topo. Então:
 *
 * - interior = codec − margem ([MarginAutoCalc] escolhe a margem para o
 *   interior ficar com a proporção do quadro);
 * - âncora no canto superior esquerdo, **não** centralizado — centralizar
 *   cortaria o topo da UI e mostraria a faixa de margem de baixo;
 * - escala de **cobertura** (`max`): a superfície é inflada além do quadro
 *   para o interior encher o quadro, e os pixels de margem transbordam e são
 *   recortados.
 *
 * ## CarPlay e Carlinkit
 *
 * Não existe margem. O iPhone (direto) e o adaptador entregam exatamente a
 * resolução que a central pediu, e a imagem útil é o frame inteiro. A
 * peculiaridade é oposta à do AA: **recortar é destrutivo**. O CarPlay põe o
 * dock numa borda e o Carlinkit desenha a própria barra; cobrir e recortar
 * comeria justamente esses controles. Então:
 *
 * - interior = o frame inteiro;
 * - âncora centralizada;
 * - escala de **ajuste** (`min`): a imagem inteira aparece, com barra preta
 *   onde a proporção não casa.
 *
 * Quando o pedido de resolução for honrado — e é para ser, já que é a
 * central que pede — a proporção casa e não sobra barra nenhuma; o `min`
 * existe para o caso de o adaptador fixar um modo próprio, que é o
 * comportamento conhecido deles.
 *
 * ## Android Auto pelo dongle Carlinkit
 *
 * A exceção do Carlinkit: com um celular Android, o dongle não entrega o
 * tamanho pedido, e sim um dos três níveis do Android Auto (800×480,
 * 1280×720, 1920×1080), com o conteúdo na proporção da tela e **faixas pretas
 * embutidas** dos dois lados do eixo que sobra. É uma margem, como a do AA
 * nativo, mas centralizada. Então ([centeredInner]):
 *
 * - interior = o conteúdo que a central pediu ao dongle;
 * - âncora centralizada;
 * - escala de **cobertura**: as faixas transbordam o quadro dos dois lados e
 *   são recortadas — o que o carlink_native faz esticando a superfície.
 */
object ProjectionGeometry {

    /** Onde a imagem útil é ancorada dentro do frame decodificado. */
    enum class Anchor {
        /** Canto superior esquerdo. Android Auto, por causa das margens. */
        TOP_LEFT,

        /** Centralizado. CarPlay e Carlinkit. */
        CENTER,
    }

    /** Como a imagem útil é escalada para o quadro. */
    enum class Fit {
        /** `max` — cobre o quadro; o que sobra transborda e é recortado. */
        COVER,

        /** `min` — cabe inteira no quadro; o que falta vira barra preta. */
        CONTAIN,
    }

    /**
     * O que o `ProjectionScreen` precisa para dimensionar a superfície e
     * mapear o toque.
     *
     * @param innerWidth largura da imagem útil, em pixels do frame.
     * @param innerHeight altura da imagem útil, em pixels do frame.
     * @param widthMargin margem horizontal do frame (0 fora do Android Auto).
     * @param heightMargin margem vertical do frame (0 fora do Android Auto).
     * @param surfaceWidth largura a dar à superfície, em pixels do painel.
     * @param surfaceHeight altura a dar à superfície, em pixels do painel.
     * @param offsetX deslocamento da superfície dentro do quadro.
     * @param offsetY idem.
     */
    data class Layout(
        val innerWidth: Int,
        val innerHeight: Int,
        val widthMargin: Int,
        val heightMargin: Int,
        val surfaceWidth: Int,
        val surfaceHeight: Int,
        val offsetX: Int,
        val offsetY: Int,
        val anchor: Anchor,
        val fit: Fit,
    ) {
        /** True quando ainda não há dados suficientes para dimensionar. */
        val isEmpty: Boolean get() = surfaceWidth <= 0 || surfaceHeight <= 0
    }

    val EMPTY = Layout(0, 0, 0, 0, 0, 0, 0, 0, Anchor.TOP_LEFT, Fit.COVER)

    fun anchorFor(protocol: ProtocolKind): Anchor = when (protocol) {
        ProtocolKind.ANDROID_AUTO -> Anchor.TOP_LEFT
        ProtocolKind.CARPLAY, ProtocolKind.CARLINKIT -> Anchor.CENTER
    }

    fun fitFor(protocol: ProtocolKind): Fit = when (protocol) {
        ProtocolKind.ANDROID_AUTO -> Fit.COVER
        ProtocolKind.CARPLAY, ProtocolKind.CARLINKIT -> Fit.CONTAIN
    }

    /**
     * Margem do frame para [protocol].
     *
     * Só o Android Auto tem margem. Para os outros é sempre `0 to 0`, e não
     * por não estar implementado: é que o frame deles não tem faixa de
     * margem nenhuma para descontar.
     *
     * @param autoMargins quando false, usa [userWidthMargin]/[userHeightMargin]
     *        literalmente — é o escape manual das configurações, e `0` ali
     *        significa "sem margem, o frame inteiro enche o quadro".
     */
    fun margins(
        protocol: ProtocolKind,
        frameWidth: Int,
        frameHeight: Int,
        rectWidth: Int,
        rectHeight: Int,
        autoMargins: Boolean,
        userWidthMargin: Int,
        userHeightMargin: Int,
    ): Pair<Int, Int> {
        if (protocol != ProtocolKind.ANDROID_AUTO) return 0 to 0
        return if (autoMargins) {
            MarginAutoCalc.compute(frameWidth, frameHeight, rectWidth, rectHeight)
        } else {
            userWidthMargin.coerceAtLeast(0) to userHeightMargin.coerceAtLeast(0)
        }
    }

    /**
     * A conta inteira.
     *
     * @param frameWidth o frame decodificado, como ele vem.
     * @param frameHeight idem.
     * @param rectWidth o quadro, de [ProjectionFrame.rect].
     * @param rectHeight idem.
     */
    fun layout(
        protocol: ProtocolKind,
        frameWidth: Int,
        frameHeight: Int,
        rectWidth: Int,
        rectHeight: Int,
        autoMargins: Boolean = true,
        userWidthMargin: Int = 0,
        userHeightMargin: Int = 0,
        centeredInner: Pair<Int, Int>? = null,
        marginReference: Pair<Int, Int>? = null,
    ): Layout {
        if (frameWidth <= 0 || frameHeight <= 0 || rectWidth <= 0 || rectHeight <= 0) {
            return EMPTY
        }
        if (centeredInner != null) {
            return centeredCover(frameWidth, frameHeight, centeredInner, rectWidth, rectHeight)
        }
        val anchor = anchorFor(protocol)
        val fit = fitFor(protocol)
        // A margem automática segue o retângulo para o qual o vídeo foi
        // negociado: o painel inteiro quando [marginReference] vem (Android
        // Auto desde 15/10/2026), senão o próprio quadro.
        val (refW, refH) = marginReference?.takeIf { it.first > 0 && it.second > 0 } ?: (rectWidth to rectHeight)
        val (wm, hm) = margins(
            protocol, frameWidth, frameHeight, refW, refH,
            autoMargins, userWidthMargin, userHeightMargin,
        )
        // A margem nunca pode comer o frame todo: um valor manual exagerado
        // deixaria o interior em 1 px e a escala explodiria.
        val innerW = (frameWidth - wm).coerceIn(1, frameWidth)
        val innerH = (frameHeight - hm).coerceIn(1, frameHeight)

        val scaleX = rectWidth.toDouble() / innerW
        val scaleY = rectHeight.toDouble() / innerH
        val scale = when (fit) {
            Fit.COVER -> maxOf(scaleX, scaleY)
            Fit.CONTAIN -> minOf(scaleX, scaleY)
        }
        // A superfície recebe o frame **inteiro** escalado, não só o
        // interior: é o frame que o decodificador desenha. No AA a parte de
        // margem transborda o quadro e é recortada; no CONTAIN não há
        // margem, então superfície e interior coincidem.
        val surfaceW = (frameWidth * scale).toInt().coerceAtLeast(1)
        val surfaceH = (frameHeight * scale).toInt().coerceAtLeast(1)

        val (offX, offY) = when (anchor) {
            // Topo-esquerda: o interior começa no (0,0) do frame, que é onde
            // o quadro começa. Nada a deslocar.
            Anchor.TOP_LEFT -> 0 to 0
            // Centralizado: o que sobra do quadro vai metade para cada lado.
            Anchor.CENTER -> ((rectWidth - surfaceW) / 2) to ((rectHeight - surfaceH) / 2)
        }

        return Layout(
            innerWidth = innerW,
            innerHeight = innerH,
            widthMargin = wm,
            heightMargin = hm,
            surfaceWidth = surfaceW,
            surfaceHeight = surfaceH,
            offsetX = offX,
            offsetY = offY,
            anchor = anchor,
            fit = fit,
        )
    }

    /**
     * Frame com faixas embutidas dos dois lados (Android Auto pelo dongle): o
     * interior centralizado cobre o quadro e as faixas transbordam.
     */
    private fun centeredCover(
        frameWidth: Int,
        frameHeight: Int,
        inner: Pair<Int, Int>,
        rectWidth: Int,
        rectHeight: Int,
    ): Layout {
        val innerW = inner.first.coerceIn(1, frameWidth)
        val innerH = inner.second.coerceIn(1, frameHeight)
        val scale = maxOf(rectWidth.toDouble() / innerW, rectHeight.toDouble() / innerH)
        val surfaceW = (frameWidth * scale).toInt().coerceAtLeast(1)
        val surfaceH = (frameHeight * scale).toInt().coerceAtLeast(1)
        return Layout(
            innerWidth = innerW,
            innerHeight = innerH,
            widthMargin = frameWidth - innerW,
            heightMargin = frameHeight - innerH,
            surfaceWidth = surfaceW,
            surfaceHeight = surfaceH,
            offsetX = (rectWidth - surfaceW) / 2,
            offsetY = (rectHeight - surfaceH) / 2,
            anchor = Anchor.CENTER,
            fit = Fit.COVER,
        )
    }

    /**
     * A parte do interior que fica **fora** do quadro, em pixels do frame:
     * `[topo, baixo, esquerda, direita]`.
     *
     * Só existe no COVER ancorado no topo-esquerda (Android Auto): quando o
     * interior foi negociado para um retângulo maior que o quadro atual (o
     * painel inteiro, com as barras visíveis), o que transborda à direita e
     * embaixo não aparece. É isso que vai ao celular como `content_insets`,
     * para ele tirar a UI dali.
     */
    fun hiddenInsets(layout: Layout, frameWidth: Int, rectWidth: Int, rectHeight: Int): IntArray {
        if (layout.isEmpty || frameWidth <= 0 || layout.fit != Fit.COVER || layout.anchor != Anchor.TOP_LEFT) {
            return intArrayOf(0, 0, 0, 0)
        }
        val scale = layout.surfaceWidth.toDouble() / frameWidth
        val visibleW = Math.round(rectWidth / scale).toInt()
        val visibleH = Math.round(rectHeight / scale).toInt()
        return intArrayOf(
            0,
            (layout.innerHeight - visibleH).coerceAtLeast(0),
            0,
            (layout.innerWidth - visibleW).coerceAtLeast(0),
        )
    }

    /**
     * O retângulo do painel que recebe toque, dentro do quadro.
     *
     * No AA é o quadro inteiro: o interior foi escalado para cobri-lo, então
     * todo pixel do quadro corresponde a um pixel do interior. No CONTAIN a
     * imagem pode ser menor que o quadro, e as barras pretas **não** são
     * área tocável — um toque ali não tem para onde ir no espaço do
     * protocolo e, mapeado linearmente sobre o quadro, viraria um toque
     * errado na borda da UI.
     *
     * @return `[largura, altura, deslocamentoX, deslocamentoY]` do alvo de
     *         toque, em pixels do painel, relativo ao quadro.
     */
    fun touchTarget(layout: Layout, rectWidth: Int, rectHeight: Int): IntArray {
        if (layout.isEmpty || rectWidth <= 0 || rectHeight <= 0) {
            return intArrayOf(rectWidth.coerceAtLeast(0), rectHeight.coerceAtLeast(0), 0, 0)
        }
        return when (layout.fit) {
            Fit.COVER -> intArrayOf(rectWidth, rectHeight, 0, 0)
            Fit.CONTAIN -> {
                val w = layout.surfaceWidth.coerceAtMost(rectWidth)
                val h = layout.surfaceHeight.coerceAtMost(rectHeight)
                intArrayOf(w, h, (rectWidth - w) / 2, (rectHeight - h) / 2)
            }
        }
    }
}
