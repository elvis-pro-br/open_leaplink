package com.leaplink.app.transport.usb.carplay

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * O ícone do LeapLink na tela inicial do CarPlay ([CarPlayOemIcon]): o iPhone manda
 * `requestUI` e a central abre as configurações por cima da projeção, como o ícone de
 * saída pelo adaptador ([com.leaplink.app.session.ExternalProjectionState.hostUiRequest]).
 * Antes o pedido só ia para o log (C10, 23/10/2026: cinco toques, nenhuma ação).
 */
object CarPlayHostUi {
    private val requestsMutable = MutableStateFlow(0L)
    /** Conta os pedidos; a tela abre as configurações a cada aumento. */
    val requests: StateFlow<Long> = requestsMutable.asStateFlow()

    /** Um comando do iPhone; devolve `true` se era o pedido da interface da central. */
    fun onPhoneCommand(type: String): Boolean {
        if (!type.equals("requestUI", ignoreCase = true)) return false
        requestsMutable.value = requestsMutable.value + 1
        return true
    }
}
