package com.leaplink.app.video

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * A densidade que a central anunciou ao celular na conexão de agora, para as
 * informações da conexão no painel do motorista.
 *
 * No Android Auto com negociação automática cada resolução anunciada leva a sua
 * densidade, com a mesma largura em dp ([layoutWidthDp]); a da resolução que o
 * celular escolheu sai de [dpiFor].
 */
object ProjectionDensity {
    data class Announced(val dpi: Int, val layoutWidthDp: Int = 0)

    private val announcedMutable = MutableStateFlow<Announced?>(null)
    val announced: StateFlow<Announced?> = announcedMutable.asStateFlow()

    fun publish(dpi: Int, layoutWidthDp: Int = 0) {
        if (dpi > 0) announcedMutable.value = Announced(dpi, layoutWidthDp.coerceAtLeast(0))
    }

    fun dpiFor(announced: Announced?, videoWidth: Int): Int? {
        val value = announced ?: return null
        return if (value.layoutWidthDp > 0 && videoWidth > 0) videoWidth * 160 / value.layoutWidthDp else value.dpi
    }
}
