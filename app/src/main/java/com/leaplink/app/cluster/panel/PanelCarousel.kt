package com.leaplink.app.cluster.panel

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Troca manual da tela do painel do motorista: o duplo clique no botão do centro do
 * volante ([com.leaplink.app.input.LeapOsWheelBridge]) passa para a próxima tela do
 * carrossel. Com o carrossel ligado, só adianta a troca (o intervalo recomeça); com ele
 * desligado, a tela escolhida fica fixa.
 */
object PanelCarousel {
    private val nextMutable = MutableStateFlow(0L)
    /** Conta os pedidos de próxima tela; o painel avança a cada aumento. */
    val nextRequests: StateFlow<Long> = nextMutable.asStateFlow()

    fun next() {
        nextMutable.value = nextMutable.value + 1
    }
}
