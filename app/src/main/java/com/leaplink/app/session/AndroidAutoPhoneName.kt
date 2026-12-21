package com.leaplink.app.session

import com.leaplink.app.data.PhoneModelNames
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * O nome que o celular do Android Auto deu de si na descoberta de serviços
 * ("samsung SM-A546E" vira "Galaxy A54 5G"), com a hora em que chegou.
 *
 * No cabo o [com.leaplink.app.transport.usb.UsbConnectionManager] já guarda o
 * modelo; sem fio era o único lugar com o nome do aparelho. Quem lê confere a
 * hora para não mostrar o nome de uma sessão anterior.
 */
object AndroidAutoPhoneName {

    data class Reported(val name: String, val atMs: Long)

    private val _reported = MutableStateFlow<Reported?>(null)
    val reported: StateFlow<Reported?> = _reported.asStateFlow()

    fun report(deviceName: String, nowMs: Long = System.currentTimeMillis()) {
        val name = PhoneModelNames.modelLabel(deviceName, null) ?: return
        _reported.value = Reported(name, nowMs)
    }
}
