package com.leaplink.app.transport.usb.carplay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.AdaptiveIconDrawable
import com.leaplink.app.R
import com.leaplink.app.diagnostics.OalLog
import com.leaplink.app.transport.usb.carplay.airplay.AirPlayIcon
import java.io.ByteArrayOutputStream

/**
 * O ícone "voltar para a central" na tela inicial do CarPlay: o do LeapLink.
 *
 * Sem `oemIcons` no `/info` o iPhone ainda desenha o atalho, mas como uma caixa vazia e
 * sem nome (C10, 22/10/2026). As imagens saem do ícone do app, quadradas e sem a máscara
 * do Android — o iOS aplica a dele.
 */
object CarPlayOemIcon {
    private const val TAG = "CarPlayOemIcon"

    /** Os tamanhos que as centrais costumam mandar: 2x e 3x do ícone de 60 pt, e o grande. */
    private val SIZES = listOf(120, 180, 256)

    @Volatile private var cached: List<AirPlayIcon>? = null

    fun icons(context: Context): List<AirPlayIcon> = cached ?: runCatching { render(context) }
        .onFailure { OalLog.w(TAG, "ícone do CarPlay não gerado: ${it.javaClass.simpleName}: ${it.message}") }
        .getOrDefault(emptyList())
        .also { if (it.isNotEmpty()) cached = it }

    private fun render(context: Context): List<AirPlayIcon> {
        val drawable = context.applicationContext.getDrawable(R.mipmap.ic_launcher) ?: return emptyList()
        return SIZES.map { size ->
            val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            if (drawable is AdaptiveIconDrawable) {
                // As camadas adaptativas têm 108 dp e a parte visível é o miolo de 72 dp:
                // desenha 1,5x maior e centralizado, como o launcher recorta.
                val bleed = size / 4
                listOfNotNull(drawable.background, drawable.foreground).forEach { layer ->
                    layer.setBounds(-bleed, -bleed, size + bleed, size + bleed)
                    layer.draw(canvas)
                }
            } else {
                drawable.setBounds(0, 0, size, size)
                drawable.draw(canvas)
            }
            val png = ByteArrayOutputStream().use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                out.toByteArray()
            }
            bitmap.recycle()
            AirPlayIcon(size, size, png)
        }
    }
}
