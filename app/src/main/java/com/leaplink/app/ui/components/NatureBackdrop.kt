package com.leaplink.app.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import com.leaplink.app.ui.theme.LeapBackdrop
import com.leaplink.app.ui.theme.LeapTheme
import kotlin.math.PI
import kotlin.math.sin

/**
 * Procedural "nature" backdrop: a layered valley at dusk/dawn drawn entirely
 * from gradients and two hill silhouettes. No bitmap — nothing to decode, no
 * memory held for a full-screen image, pixel-sharp at any head-unit resolution,
 * and it recolors for free when the theme flips day/night.
 *
 * Parada (o padrão), é um único [Canvas] sem estado de animação: o Compose desenha
 * uma vez e só redesenha num redimensionamento ou troca de tema.
 *
 * Place it as the *bottom* layer of a screen; stack glass panels on top.
 *
 * [animated]: as duas colinas ondulam devagar, como uma onda passando (tela
 * principal e configurações). O fundo sai da tela quando a projeção começa, então a animação para
 * sozinha e não disputa a GPU com o vídeo. Limitada a 30 quadros por segundo: o
 * movimento é lento demais para a diferença aparecer.
 */
@Composable
fun NatureBackdrop(modifier: Modifier = Modifier, animated: Boolean = false) {
    val c = LeapTheme.backdrop
    var seconds by remember { mutableFloatStateOf(0f) }
    if (animated) {
        LaunchedEffect(Unit) {
            val start = withFrameNanos { it }
            var last = 0L
            while (true) {
                withFrameNanos { now ->
                    if (now - last >= FRAME_NS) {
                        last = now
                        seconds = (now - start) / 1e9f
                    }
                }
            }
        }
    }
    Box(modifier = modifier.fillMaxSize()) {
        // Ler [seconds] só dentro do desenho: muda o quadro sem recompor a tela.
        Canvas(Modifier.fillMaxSize()) { drawNature(c, if (animated) seconds else 0f) }
    }
}

private const val FRAME_NS = 33_000_000L

/** Ciclo de cada onda, em segundos: a do fundo mais lenta, a da frente um pouco mais rápida. */
// 20% mais rápidas que 13 s e 10 s (23/10/2026).
private const val FAR_PERIOD_S = 13f / 1.2f
private const val NEAR_PERIOD_S = 10f / 1.2f

/**
 * Deslocamento vertical de um ponto da onda: fase que corre da esquerda para a direita.
 * A amplitude cresce nos primeiros 3 s, para a curva sair da forma parada sem salto
 * (com t = 0, a forma é exatamente a original).
 */
private fun wave(t: Float, periodS: Float, x: Float, amplitude: Float): Float =
    amplitude * (t / 3f).coerceAtMost(1f) * sin(2f * PI.toFloat() * (t / periodS - x))

private fun DrawScope.drawNature(c: LeapBackdrop, t: Float) {
    val w = size.width
    val h = size.height

    // Sky: vertical wash from deep top to a brighter horizon band.
    drawRect(
        brush = Brush.verticalGradient(
            0f to c.skyTop,
            0.55f to c.skyMid,
            1f to c.horizon,
        ),
    )

    // Aurora / sun-haze bloom off the upper-right — the light source.
    drawRect(
        brush = Brush.radialGradient(
            colors = listOf(c.glow.copy(alpha = 0.55f), c.glow.copy(alpha = 0f)),
            center = Offset(w * 0.78f, h * 0.20f),
            radius = maxOf(w, h) * 0.62f,
        ),
    )

    // Far ridge — low, soft, a flat gradient so it reads as distance/haze.
    // As duas ondas: a do fundo mais lenta e baixa, a da frente um pouco mais rápida.
    val farA = h * 0.0225f // 25% mais alta que 0,018
    val far = Path().apply {
        moveTo(0f, h * 0.70f + wave(t, FAR_PERIOD_S, 0f, farA))
        cubicTo(
            w * 0.25f, h * 0.63f + wave(t, FAR_PERIOD_S, 0.25f, farA),
            w * 0.55f, h * 0.73f + wave(t, FAR_PERIOD_S, 0.55f, farA),
            w, h * 0.66f + wave(t, FAR_PERIOD_S, 1f, farA),
        )
        lineTo(w, h); lineTo(0f, h); close()
    }
    drawPath(
        far,
        brush = Brush.verticalGradient(
            listOf(c.hillFar, c.hillMid),
            startY = h * 0.60f, endY = h,
        ),
    )

    // Near ridge — taller, darker, anchors the foreground.
    val nearA = h * 0.0275f // 25% mais alta que 0,022
    val near = Path().apply {
        moveTo(0f, h * 0.84f + wave(t, NEAR_PERIOD_S, 0f, nearA))
        cubicTo(
            w * 0.30f, h * 0.76f + wave(t, NEAR_PERIOD_S, 0.30f, nearA),
            w * 0.68f, h * 0.90f + wave(t, NEAR_PERIOD_S, 0.68f, nearA),
            w, h * 0.80f + wave(t, NEAR_PERIOD_S, 1f, nearA),
        )
        lineTo(w, h); lineTo(0f, h); close()
    }
    drawPath(
        near,
        brush = Brush.verticalGradient(
            listOf(c.hillMid, c.hillNear),
            startY = h * 0.76f, endY = h,
        ),
    )

    // Corner vignette to seat glass panels and keep edges calm.
    drawRect(
        brush = Brush.radialGradient(
            colors = listOf(c.vignette.copy(alpha = 0f), c.vignette.copy(alpha = 0.34f)),
            center = Offset(w * 0.5f, h * 0.42f),
            radius = maxOf(w, h) * 0.80f,
        ),
    )
}
