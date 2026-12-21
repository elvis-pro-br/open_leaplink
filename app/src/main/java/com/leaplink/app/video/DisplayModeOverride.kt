package com.leaplink.app.video

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine

/**
 * Modo de tela **só desta transmissão**, por cima do "Tela cheia" das
 * configurações — é o que o toque triplo com três dedos alterna.
 *
 * Combinado com o dono: o gesto troca a área da projeção na hora (tela cheia ↔
 * quadro com as barras) e **não** grava nada; a próxima transmissão começa de
 * novo pelo que está nas configurações. Quem zera é o ProjectionViewModel, ao
 * começar uma transmissão (AA em STREAMING ou CarPlay dono da tela).
 */
object DisplayModeOverride {
    private val _mode = MutableStateFlow<String?>(null)

    /** `null` = sem sobreposição, vale o modo salvo. */
    val mode: StateFlow<String?> = _mode.asStateFlow()

    fun set(mode: String) {
        _mode.value = mode
    }

    fun clear() {
        _mode.value = null
    }

    /** O modo em vigor: a sobreposição, se houver, senão o salvo. */
    fun effective(saved: Flow<String>): Flow<String> =
        combine(saved, _mode) { savedMode, temporary -> temporary ?: savedMode }
}
