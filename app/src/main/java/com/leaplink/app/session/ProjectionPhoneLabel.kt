package com.leaplink.app.session

import com.leaplink.app.protocol.ProtocolKind
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * O nome que o dono deu ao celular ("iPhone de Fernando", "A54 de Fernando") na
 * conexão de agora: o nome Bluetooth no sem fio e o `DeviceName` do lockdown no
 * CarPlay pelo cabo. Sem ele a projeção ativa só sabia "iPhone" ou o modelo.
 *
 * Quem lê confere o protocolo e o caminho, para não pôr o nome do sem fio numa
 * conexão pelo cabo (e vice-versa).
 */
object ProjectionPhoneLabel {

    data class Chosen(val name: String, val protocol: ProtocolKind, val wireless: Boolean)

    private val chosenMutable = MutableStateFlow<Chosen?>(null)
    val chosen: StateFlow<Chosen?> = chosenMutable.asStateFlow()

    fun publish(name: String?, protocol: ProtocolKind, wireless: Boolean) {
        val clean = name?.trim()?.takeIf { it.isNotEmpty() } ?: return
        chosenMutable.value = Chosen(clean, protocol, wireless)
    }

    /** O nome para esta projeção, ou `null` se o guardado é de outra. */
    fun nameFor(chosen: Chosen?, protocol: ProtocolKind, wireless: Boolean): String? =
        chosen?.takeIf { it.protocol == protocol && it.wireless == wireless }?.name
}
