package com.leaplink.app.ui.projection

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Quando mostrar o balão do Wi-Fi da central: projeção sem fio, Wi-Fi da central ligado e
 * perda de [LOSS_THRESHOLD_PCT] ou mais na janela de [com.leaplink.app.diagnostics.LinkLossWindow]
 * (a mesma conta do painel do motorista). Com o Wi-Fi ligado a LeapOS busca redes a cada 10 s,
 * e cada busca pode parar o rádio — áudio e vídeo juntos (Felipe, 0.4.1e, 27/10/2026: 62 buscas
 * em 10 min, três delas com tudo parado).
 *
 * Fica enquanto a conexão estiver degradada e some depois de [STABLE_MS] seguidos abaixo do
 * limite (a janela é de 10 s, então ~40 s depois da última perda), quando o Wi-Fi é desligado
 * ou a projeção sem fio acaba. Um toque o fecha e segura [COOLDOWN_MS] antes de poder voltar.
 */
internal class WifiScanWarning {
    private var shown = false
    private var stableSinceMs = 0L
    private var dismissedAtMs = 0L
    /** Por que sumiu da última vez, para o log. */
    var lastHideReason = ""
        private set

    /** Uma vez por segundo; devolve se o balão deve estar à mostra. */
    fun update(nowMs: Long, wireless: Boolean, wifiOn: Boolean, windowFull: Boolean, lossPct: Float): Boolean {
        if (!wireless) {
            if (shown) hide("projeção sem fio terminou")
            dismissedAtMs = 0L
            return false
        }
        if (!wifiOn) {
            if (shown) hide("Wi-Fi desligado")
            return false
        }
        val degraded = windowFull && lossPct >= LOSS_THRESHOLD_PCT
        if (shown) {
            if (degraded) {
                stableSinceMs = 0L
                return true
            }
            if (stableSinceMs == 0L) stableSinceMs = nowMs
            if (nowMs - stableSinceMs < STABLE_MS) return true
            hide("${STABLE_MS / 1000} s estável")
            return false
        }
        val cooling = dismissedAtMs != 0L && nowMs - dismissedAtMs < COOLDOWN_MS
        if (degraded && !cooling) {
            shown = true
            stableSinceMs = 0L
            return true
        }
        return false
    }

    /** Toque no balão. */
    fun dismiss(nowMs: Long) {
        if (!shown) return
        hide("toque")
        dismissedAtMs = nowMs
    }

    private fun hide(reason: String) {
        shown = false
        stableSinceMs = 0L
        lastHideReason = reason
    }

    companion object {
        const val LOSS_THRESHOLD_PCT = 3f
        const val STABLE_MS = 30_000L
        const val COOLDOWN_MS = 5 * 60_000L
    }
}

internal const val WIFI_SCAN_MESSAGE =
    "A busca constante de redes sem fio do LeapOS está degradando o fluxo de áudio e vídeo. " +
        "Para melhor experiência e estabilidade, desligue a conexão Wi-Fi."

/**
 * Centro do ícone de Wi-Fi na barra superior da LeapOS, em fração da largura do painel.
 * Medido numa foto do C10 com o Wi-Fi ligado (Ed, 26/10/2026): ~684 px de 2560, depois de
 * avatar, bateria, cadeado, sino e Bluetooth. A LeapOS não expõe a posição; recalibrar
 * se a barra mudar.
 */
internal const val LEAPOS_WIFI_ICON_X_FRACTION = 0.267f

/**
 * O balão: fundo do app com 30% de transparência, letra e contorno na cor dos ícones da
 * barra da LeapOS (brancos de noite, escuros de dia) e na fonte do sistema, com a ponta
 * no ícone de Wi-Fi. [statusBarBottomPx] é onde a barra termina (0 em tela cheia: a ponta
 * encosta no topo).
 */
@Composable
internal fun WifiScanBalloon(visible: Boolean, statusBarBottomPx: Int, onDismiss: () -> Unit) {
    val background = MaterialTheme.colorScheme.background
    val night = background.luminance() < 0.5f
    val systemInk = if (night) Color.White else Color(0xDE000000)
    val density = LocalDensity.current
    AnimatedVisibility(visible = visible, enter = fadeIn(), exit = fadeOut()) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val panelWidthPx = with(density) { maxWidth.toPx() }
            val anchorX = panelWidthPx * LEAPOS_WIFI_ICON_X_FRACTION
            val margin = with(density) { 16.dp.toPx() }
            val tailInset = with(density) { 56.dp.toPx() }
            // O balão começa um pouco à esquerda do ícone; a ponta fica sempre sobre ele.
            val left = (anchorX - tailInset).coerceAtLeast(margin)
            val tailX = anchorX - left
            val shape = remember(tailX) { BalloonShape(tailXPx = tailX) }
            Text(
                text = WIFI_SCAN_MESSAGE,
                color = systemInk,
                fontFamily = FontFamily.Default,
                fontSize = 20.sp,
                lineHeight = 27.sp,
                modifier = Modifier
                    .offset { IntOffset(left.toInt(), statusBarBottomPx + 4.dp.roundToPx()) }
                    .widthIn(max = 560.dp)
                    .background(background.copy(alpha = 0.7f), shape)
                    .border(1.5.dp, systemInk, shape)
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onDismiss)
                    .padding(start = 20.dp, end = 20.dp, top = BalloonShape.TAIL_HEIGHT + 14.dp, bottom = 14.dp),
            )
        }
    }
}

/** Retângulo arredondado com a ponta para cima em [tailXPx] (a partir da borda esquerda). */
private class BalloonShape(private val tailXPx: Float) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val tailH = with(density) { TAIL_HEIGHT.toPx() }
        val tailHalf = with(density) { 12.dp.toPx() }
        val r = with(density) { 14.dp.toPx() }
        val top = tailH
        val x = tailXPx.coerceIn(r + tailHalf, size.width - r - tailHalf)
        val path = Path().apply {
            moveTo(r, top)
            lineTo(x - tailHalf, top)
            lineTo(x, 0f)
            lineTo(x + tailHalf, top)
            lineTo(size.width - r, top)
            quadraticTo(size.width, top, size.width, top + r)
            lineTo(size.width, size.height - r)
            quadraticTo(size.width, size.height, size.width - r, size.height)
            lineTo(r, size.height)
            quadraticTo(0f, size.height, 0f, size.height - r)
            lineTo(0f, top + r)
            quadraticTo(0f, top, r, top)
            close()
        }
        return Outline.Generic(path)
    }

    companion object {
        val TAIL_HEIGHT = 12.dp
    }
}
