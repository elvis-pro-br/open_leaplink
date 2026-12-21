package com.leaplink.app.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.math.atan2
import kotlin.math.cbrt
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.sin

/**
 * Cor principal escolhida pelo usuário, para o app acompanhar a luz ambiente
 * do carro.
 *
 * Não é uma paleta nova: as cores verdes do tema (Material, vidro e fundo)
 * giram de matiz no espaço OKLCH, que é perceptual. A luminosidade de cada
 * uma fica como foi desenhada, e por isso o contraste de texto sobre fundo
 * continua o mesmo de dia e de noite, para qualquer cor. Cores de status
 * (ok, aviso, erro) e o tom areia secundário não giram: têm significado.
 *
 * @param hue matiz OKLCH de destino, em graus (0–360).
 * @param chroma escala da saturação: 1 é a do verde original, perto de 0 é
 *   quase cinza. A barra grava 1, menos no trecho branco da ponta esquerda.
 */
@Immutable
data class ThemeAccent(val hue: Float, val chroma: Float = 1f) {
    companion object {
        /** Matiz OKLCH do verde original (Emerald400, #35D0A5): ~169°. */
        val BASE_HUE: Float = Oklch.of(Color(0xFF35D0A5)).h
    }
}

/**
 * Cor sendo arrastada na barra, antes de soltar. O app inteiro já se pinta
 * com ela (a MainActivity a prefere à salva), e só ao soltar ela vai para as
 * preferências: gravar no DataStore a cada quadro do arraste seria caro à
 * toa.
 */
object ThemeAccentPreview {
    val accent = MutableStateFlow<ThemeAccent?>(null)
}

/** A mesma cor com o matiz girado de [ThemeAccent.BASE_HUE] para [accent]. */
fun Color.retint(accent: ThemeAccent?): Color {
    if (accent == null) return this
    val c = Oklch.of(this)
    return Oklch(c.l, c.c * accent.chroma, c.h + accent.hue - ThemeAccent.BASE_HUE).toColor(alpha)
}

/** Gira as cores da identidade; status, areia (tertiary) e scrim ficam. */
fun ColorScheme.retint(accent: ThemeAccent?): ColorScheme {
    if (accent == null) return this
    fun Color.r() = retint(accent)
    return copy(
        primary = primary.r(),
        onPrimary = onPrimary.r(),
        primaryContainer = primaryContainer.r(),
        onPrimaryContainer = onPrimaryContainer.r(),
        inversePrimary = inversePrimary.r(),
        secondary = secondary.r(),
        onSecondary = onSecondary.r(),
        secondaryContainer = secondaryContainer.r(),
        onSecondaryContainer = onSecondaryContainer.r(),
        background = background.r(),
        onBackground = onBackground.r(),
        surface = surface.r(),
        onSurface = onSurface.r(),
        surfaceVariant = surfaceVariant.r(),
        onSurfaceVariant = onSurfaceVariant.r(),
        surfaceTint = surfaceTint.r(),
        inverseSurface = inverseSurface.r(),
        inverseOnSurface = inverseOnSurface.r(),
        outline = outline.r(),
        outlineVariant = outlineVariant.r(),
        surfaceBright = surfaceBright.r(),
        surfaceDim = surfaceDim.r(),
        surfaceContainer = surfaceContainer.r(),
        surfaceContainerHigh = surfaceContainerHigh.r(),
        surfaceContainerHighest = surfaceContainerHighest.r(),
        surfaceContainerLow = surfaceContainerLow.r(),
        surfaceContainerLowest = surfaceContainerLowest.r(),
    )
}

fun LeapGlass.retint(accent: ThemeAccent?): LeapGlass {
    if (accent == null) return this
    fun Color.r() = retint(accent)
    return LeapGlass(
        panel = panel.r(),
        panelSoft = panelSoft.r(),
        pill = pill.r(),
        border = border.r(),
        borderStrong = borderStrong.r(),
        highlight = highlight.r(),
        scrim = scrim.r(),
    )
}

fun LeapBackdrop.retint(accent: ThemeAccent?): LeapBackdrop {
    if (accent == null) return this
    fun Color.r() = retint(accent)
    return LeapBackdrop(
        skyTop = skyTop.r(),
        skyMid = skyMid.r(),
        horizon = horizon.r(),
        glow = glow.r(),
        hillFar = hillFar.r(),
        hillMid = hillMid.r(),
        hillNear = hillNear.r(),
        vignette = vignette.r(),
    )
}

/**
 * OKLCH (Björn Ottosson, 2020): luminosidade [l] 0–1, croma [c], matiz [h]
 * em graus. Fora do sRGB, [toColor] reduz o croma até caber, mantendo
 * luminosidade e matiz.
 */
internal data class Oklch(val l: Float, val c: Float, val h: Float) {

    fun toColor(alpha: Float = 1f): Color {
        if (rgb(c).inGamut()) return rgb(c).toColor(alpha)
        var lo = 0f
        var hi = c
        repeat(20) {
            val mid = (lo + hi) / 2
            if (rgb(mid).inGamut()) lo = mid else hi = mid
        }
        return rgb(lo).toColor(alpha)
    }

    /** sRGB linear para o croma [chroma]. */
    private fun rgb(chroma: Float): FloatArray {
        val rad = Math.toRadians(h.toDouble())
        val a = chroma * cos(rad).toFloat()
        val b = chroma * sin(rad).toFloat()
        val l3 = (l + 0.3963377774f * a + 0.2158037573f * b).pow(3)
        val m3 = (l - 0.1055613458f * a - 0.0638541728f * b).pow(3)
        val s3 = (l - 0.0894841775f * a - 1.2914855480f * b).pow(3)
        return floatArrayOf(
            4.0767416621f * l3 - 3.3077115913f * m3 + 0.2309699292f * s3,
            -1.2684380046f * l3 + 2.6097574011f * m3 - 0.3413193965f * s3,
            -0.0041960863f * l3 - 0.7034186147f * m3 + 1.7076147010f * s3,
        )
    }

    private fun FloatArray.inGamut() = all { it in -1e-4f..1.0001f }

    private fun FloatArray.toColor(alpha: Float) = Color(
        red = gamma(this[0]), green = gamma(this[1]), blue = gamma(this[2]), alpha = alpha,
    )

    companion object {
        fun of(color: Color): Oklch {
            val r = linear(color.red)
            val g = linear(color.green)
            val b = linear(color.blue)
            val l = cbrt(0.4122214708f * r + 0.5363325363f * g + 0.0514459929f * b)
            val m = cbrt(0.2119034982f * r + 0.6806995451f * g + 0.1073969566f * b)
            val s = cbrt(0.0883024619f * r + 0.2817188376f * g + 0.6299787005f * b)
            val lightness = 0.2104542553f * l + 0.7936177850f * m - 0.0040720468f * s
            val a = 1.9779984951f * l - 2.4285922050f * m + 0.4505937099f * s
            val bb = 0.0259040371f * l + 0.7827717662f * m - 0.8086757660f * s
            val hue = Math.toDegrees(atan2(bb, a).toDouble()).toFloat()
            return Oklch(lightness, hypot(a, bb), (hue + 360f) % 360f)
        }

        private fun linear(c: Float) =
            if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).pow(2.4f)

        private fun gamma(c: Float): Float {
            val v = c.coerceIn(0f, 1f)
            return if (v <= 0.0031308f) 12.92f * v else 1.055f * v.pow(1f / 2.4f) - 0.055f
        }
    }
}
