package com.leaplink.app.video

import android.content.Context
import android.hardware.display.DisplayManager
import android.view.Display
import android.view.WindowManager

/**
 * Tamanho da tela PRINCIPAL da central (display 0), onde a projeção roda.
 *
 * Não use `currentWindowMetrics`/`maximumWindowMetrics` do contexto da
 * aplicação: a configuração dele segue a última janela configurada, e com o
 * painel do motorista aberto (ClusterHost, display 2, 1920x720) passa a medir
 * o painel. Aqui o display é escolhido explicitamente.
 */
object MainDisplay {
    fun size(context: Context): Pair<Int, Int>? = runCatching {
        val display = context.getSystemService(DisplayManager::class.java)
            .getDisplay(Display.DEFAULT_DISPLAY) ?: return@runCatching null
        val b = context.createDisplayContext(display)
            .getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        if (b.width() > 0 && b.height() > 0) b.width() to b.height() else null
    }.getOrNull()
}
