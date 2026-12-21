package com.leaplink.app.cluster.panel

import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb

/**
 * Gabarito da área útil do quadrado do painel (opção de teste na aba Painel).
 *
 * O painel desenha sombras por cima do topo, da base e da esquerda do quadrado. Para medir
 * o que sobra, o gabarito pinta retângulos concêntricos a cada [STEP_DP] dp da borda, cada
 * um numerado nos quatro lados com a distância até ela: na foto, o primeiro número
 * legível de cada lado é a margem livre daquele lado. Uma régua com marcas a cada 10 dp
 * corre pelas quatro bordas, e o tracejado branco é a área que as telas usam hoje
 * (120 dp à esquerda, 40 à direita, 120 em cima e 80 embaixo).
 */
@Composable
internal fun PanelCalibration(modifier: Modifier = Modifier) {
    val background = MaterialTheme.colorScheme.background
    val foreground = MaterialTheme.colorScheme.onBackground
    Canvas(modifier.fillMaxSize()) {
        drawRect(background)
        val dp = density
        val label = Paint().apply {
            isAntiAlias = true
            textSize = 14 * dp
            isFakeBoldText = true
            textAlign = Paint.Align.CENTER
        }

        // Retângulos concêntricos, numerados nos quatro lados.
        var inset = STEP_DP
        var index = 0
        while (inset * dp * 2 < size.minDimension) {
            val color = PALETTE[index % PALETTE.size]
            val px = inset * dp
            drawRect(
                color = color,
                topLeft = Offset(px, px),
                size = Size(size.width - 2 * px, size.height - 2 * px),
                style = Stroke(width = 2 * dp),
            )
            label.color = color.toArgb()
            val text = "$inset"
            val cx = size.width / 2
            val cy = size.height / 2
            // Cada lado leva o número deslocado, para os vizinhos não se sobreporem.
            val shift = (index % 3 - 1) * 60 * dp
            drawContext.canvas.nativeCanvas.apply {
                drawText(text, cx + shift, px - 4 * dp, label) // topo
                drawText(text, cx + shift, size.height - px + 16 * dp, label) // base
                drawText(text, px - 14 * dp, cy + shift + 5 * dp, label) // esquerda
                drawText(text, size.width - px + 14 * dp, cy + shift + 5 * dp, label) // direita
            }
            inset += STEP_DP
            index++
        }

        // Régua nas quatro bordas: marca a cada 10 dp, mais longa a cada 50.
        val tick = foreground
        var mark = 0
        while (mark * dp <= size.maxDimension) {
            val length = (if (mark % 50 == 0) 14 else 7) * dp
            val p = mark * dp
            if (p <= size.width) {
                drawLine(tick, Offset(p, 0f), Offset(p, length), 1.5f * dp)
                drawLine(tick, Offset(p, size.height), Offset(p, size.height - length), 1.5f * dp)
            }
            if (p <= size.height) {
                drawLine(tick, Offset(0f, p), Offset(length, p), 1.5f * dp)
                drawLine(tick, Offset(size.width, p), Offset(size.width - length, p), 1.5f * dp)
            }
            mark += 10
        }

        // A área que as telas do LeapLink usam hoje, para comparar com a medida.
        drawRect(
            color = foreground,
            topLeft = Offset(CURRENT_START_DP * dp, CURRENT_TOP_DP * dp),
            size = Size(
                size.width - (CURRENT_START_DP + CURRENT_END_DP) * dp,
                size.height - (CURRENT_TOP_DP + CURRENT_BOTTOM_DP) * dp,
            ),
            style = Stroke(width = 3 * dp, pathEffect = PathEffect.dashPathEffect(floatArrayOf(14 * dp, 10 * dp))),
        )

        // Centro e tamanho do quadrado.
        val center = Offset(size.width / 2, size.height / 2)
        drawLine(foreground, center - Offset(30 * dp, 0f), center + Offset(30 * dp, 0f), 2 * dp)
        drawLine(foreground, center - Offset(0f, 30 * dp), center + Offset(0f, 30 * dp), 2 * dp)
        label.color = foreground.toArgb()
        label.textSize = 18 * dp
        drawContext.canvas.nativeCanvas.drawText(
            "Gabarito ${(size.width / dp).toInt()}×${(size.height / dp).toInt()} dp " +
                "(${size.width.toInt()}×${size.height.toInt()} px)",
            center.x, center.y + 60 * dp, label,
        )
    }
}

private const val STEP_DP = 20
private const val CURRENT_START_DP = 120
private const val CURRENT_END_DP = 40
private const val CURRENT_TOP_DP = 120
private const val CURRENT_BOTTOM_DP = 80

/** Cores bem distintas entre si, legíveis de dia e de noite. */
private val PALETTE = listOf(
    Color(0xFFE53935), Color(0xFF43A047), Color(0xFF1E88E5), Color(0xFFFDD835), Color(0xFFD81B60), Color(0xFF00ACC1),
)
