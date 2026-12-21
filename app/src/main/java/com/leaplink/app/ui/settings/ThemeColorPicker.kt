package com.leaplink.app.ui.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.max
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.leaplink.app.ui.theme.Oklch
import com.leaplink.app.ui.theme.ThemeAccent
import com.leaplink.app.ui.theme.ThemeAccentPreview
import kotlin.math.abs

/**
 * Cor principal do tema: uma barra no desenho da luz ambiente do C10.
 *
 * A barra pinta o app inteiro enquanto o dedo arrasta ([onPreview]) e só
 * grava ao soltar ([onSelect]), para o usuário comparar com a luz do carro
 * antes de decidir. O texto é fixo de propósito: um nome de cor que muda de
 * tamanho no meio do arraste empurrava a barra para baixo do dedo.
 *
 * @param saved a cor gravada; null é o verde original.
 */
@Composable
internal fun ThemeColorPicker(
    saved: ThemeAccent?,
    onPreview: (ThemeAccent) -> Unit,
    onSelect: (ThemeAccent?) -> Unit,
) {
    val preview by ThemeAccentPreview.accent.collectAsStateWithLifecycle()
    val current = preview ?: saved

    Column(
        Modifier.fillMaxWidth().padding(vertical = 12.dp).testTag("themeColorPicker"),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        SettingTitle("Cor do LeapLink", "Arraste a barra para combinar com a luz ambiente do carro.")
        Spacer(Modifier.height(16.dp))
        AmbientBar(
            position = AmbientScale.positionOf(current),
            onPreview = onPreview,
            onSelect = onSelect,
        )
    }
}

/**
 * Faixa com as cores da luz ambiente, na ordem e na força da tela do carro,
 * e um marcador quadrado com a cor escolhida. Toque ou arraste em qualquer
 * ponto.
 */
@Composable
private fun AmbientBar(
    position: Float,
    onPreview: (ThemeAccent) -> Unit,
    onSelect: (ThemeAccent?) -> Unit,
) {
    val stops = remember { (0..96).map { AmbientScale.colorAt(it / 96f) } }
    val previewNow by rememberUpdatedState(onPreview)
    val selectNow by rememberUpdatedState(onSelect)
    val thumbWidth = 72.dp
    BoxWithConstraints(
        Modifier
            .fillMaxWidth()
            .height(68.dp)
            .semantics { contentDescription = "Barra de cores" }
            .testTag("themeHueBar")
            .pointerInput(Unit) {
                // O centro do marcador anda de meia largura a meia largura:
                // as pontas da barra ficam alcançáveis sem o marcador sair dela.
                val half = thumbWidth.toPx() / 2
                fun positionAt(x: Float) = ((x - half) / (size.width - 2 * half)).coerceIn(0f, 1f)
                awaitEachGesture {
                    val down = awaitFirstDown()
                    // Consumir segura o gesto na barra: sem isso a rolagem
                    // da tela tomaria o arraste.
                    down.consume()
                    var picked = positionAt(down.position.x)
                    previewNow(AmbientScale.accentAt(picked))
                    while (true) {
                        val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) break
                        picked = positionAt(change.position.x)
                        previewNow(AmbientScale.accentAt(picked))
                        change.consume()
                    }
                    selectNow(AmbientScale.accentAt(picked))
                }
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        Canvas(Modifier.fillMaxWidth().height(48.dp)) {
            drawRoundRect(
                brush = Brush.horizontalGradient(stops),
                cornerRadius = CornerRadius(12.dp.toPx()),
            )
        }
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = AmbientScale.colorAt(position),
            border = BorderStroke(4.dp, Color.White),
            shadowElevation = 4.dp,
            modifier = Modifier
                .offset(x = max(0.dp, (maxWidth - thumbWidth) * position))
                .size(width = thumbWidth, height = 64.dp)
                // Contorno fino na beira da borda branca: no painel claro do
                // LeapLink o marcador branco (ponta esquerda) sumia no fundo.
                .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(14.dp)),
        ) { Box(Modifier.fillMaxSize()) }
    }
}

/**
 * A escala da luz ambiente do C10, da esquerda para a direita: branco, azul
 * claro, azul, violeta, magenta, rosa, vermelho, laranja, amarelo, verde e
 * verde-água. Cada ponto é a cor pura (saturação e brilho cheios), como na
 * tela do carro, e não a cor do tema já ajustada, que sai clara demais para
 * ler de relance.
 *
 * O app não usa essa cor crua: dela sai só o matiz OKLCH, que gira o tema
 * ([ThemeAccent]) mantendo o contraste desenhado. O trecho branco vira
 * croma: na ponta esquerda o LeapLink fica neutro, quase cinza.
 */
internal object AmbientScale {
    /** Até aqui a barra sai do branco e chega ao azul claro. */
    private const val WHITE_END = 0.13f

    /** Matiz HSV por posição, sem dar a volta: 530° é o verde-água (170°). */
    private val knots = listOf(
        WHITE_END to 195f, // azul claro
        0.29f to 240f, // azul
        0.38f to 275f, // violeta
        0.45f to 300f, // magenta
        0.52f to 330f, // rosa
        0.60f to 360f, // vermelho
        0.70f to 390f, // laranja
        0.79f to 420f, // amarelo
        0.88f to 480f, // verde
        1.00f to 530f, // verde-água
    )

    private fun hsvHue(position: Float): Float {
        if (position <= WHITE_END) return knots.first().second
        val (end, endHue) = knots.first { it.first >= position }
        val (start, startHue) = knots.last { it.first <= position }
        if (end == start) return startHue
        return startHue + (endHue - startHue) * (position - start) / (end - start)
    }

    /** Quadrática: o branco fica à mostra um trecho antes de virar azul, como no carro. */
    private fun saturation(position: Float): Float {
        val t = (position / WHITE_END).coerceIn(0f, 1f)
        return t * t
    }

    fun colorAt(position: Float): Color =
        Color.hsv(hsvHue(position) % 360f, saturation(position), 1f)

    fun accentAt(position: Float): ThemeAccent {
        val pure = Color.hsv(hsvHue(position) % 360f, 1f, 1f)
        return ThemeAccent(hue = Oklch.of(pure).h, chroma = saturation(position))
    }

    /** Matiz OKLCH de cada ponto da parte colorida, para achar a posição de volta. */
    private val samples: List<Pair<Float, Float>> = (0..512).map {
        val position = WHITE_END + (1f - WHITE_END) * it / 512f
        position to accentAt(position).hue
    }

    /**
     * Onde o marcador fica para uma cor gravada. Só o matiz e o croma são
     * gravados, então a posição sai da cor da barra de matiz mais próximo.
     * Null, o verde original, cai no verde-água da ponta direita.
     */
    fun positionOf(accent: ThemeAccent?): Float {
        val target = accent ?: ThemeAccent(ThemeAccent.BASE_HUE)
        if (target.chroma < 0.999f) return kotlin.math.sqrt(target.chroma.coerceIn(0f, 1f)) * WHITE_END
        return samples.minBy { (_, hue) ->
            val d = abs(hue - target.hue) % 360f
            if (d > 180f) 360f - d else d
        }.first
    }
}
