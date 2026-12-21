package com.leaplink.app.devices

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Onde as fontes de aparelhos externos se registram para a tela inicial achar.
 *
 * A tela lê [sources] e não sabe quem está por trás de cada uma — o dongle
 * Carlinkit se registra ao subir o app (ver `OalApplication`). Sem nenhuma
 * fonte, a lista fica como sempre foi.
 */
object ExternalDeviceRegistry {

    private val _sources = MutableStateFlow<List<ExternalDeviceSource>>(emptyList())
    val sources: StateFlow<List<ExternalDeviceSource>> = _sources.asStateFlow()

    @Synchronized
    fun register(source: ExternalDeviceSource) {
        if (source !in _sources.value) _sources.value = _sources.value + source
    }
}
