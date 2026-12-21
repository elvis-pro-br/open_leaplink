package com.leaplink.app.carlinkit.session

import com.leaplink.app.carlinkit.protocol.CarlinkitMessage
import com.leaplink.app.carlinkit.protocol.Command

/**
 * O último aviso do dongle sobre a busca do celular, para a tela de conexão.
 *
 * O dongle narra a conexão sem fio por comandos (procurando, Bluetooth
 * conectado, encontrado, Wi-Fi conectado) e por fases; os apps do fabricante e
 * o carlink_native mostram esses avisos na tela principal. Aqui eles só
 * enriquecem o texto — quem decide a etapa continua sendo [CarlinkitState].
 */
enum class CarlinkitAdapterEvent {
    SEARCHING,
    PAIRING,
    BLUETOOTH_CONNECTED,
    FOUND,
    WIFI_CONNECTED,
    NOT_FOUND,
    CONNECT_FAILED,
    BLUETOOTH_DISCONNECTED,
    PHONE_CONNECTING,
    REJECTED,
    PHONE_LEFT,
    ;

    companion object {
        /**
         * O aviso depois de [message], partindo de [current]. O dongle também
         * manda `WIFI_CONNECTED` na própria inicialização, sem celular nenhum;
         * por isso ele só vale depois de o celular aparecer na busca.
         */
        fun next(current: CarlinkitAdapterEvent?, message: CarlinkitMessage): CarlinkitAdapterEvent? {
            val event = from(message) ?: return current
            if (event == WIFI_CONNECTED && current !in PHONE_SEEN) return current
            return event
        }

        private val PHONE_SEEN = setOf(PAIRING, BLUETOOTH_CONNECTED, FOUND)

        /**
         * O aviso que [message] traz, ou `null` quando ela não muda o que a
         * tela diz. `WIFI_DISCONNECTED` fica de fora: só quer dizer que o
         * hotspot do dongle está vazio e chega o tempo todo.
         */
        fun from(message: CarlinkitMessage): CarlinkitAdapterEvent? = when (message) {
            is CarlinkitMessage.CommandMessage -> when (message.command) {
                Command.SCANNING_DEVICE -> SEARCHING
                Command.BT_PAIR_START -> PAIRING
                Command.BT_CONNECTED -> BLUETOOTH_CONNECTED
                Command.DEVICE_FOUND -> FOUND
                Command.WIFI_CONNECTED -> WIFI_CONNECTED
                Command.DEVICE_NOT_FOUND -> NOT_FOUND
                Command.CONNECT_DEVICE_FAILED -> CONNECT_FAILED
                Command.BT_DISCONNECTED -> BLUETOOTH_DISCONNECTED
                else -> null
            }
            is CarlinkitMessage.Phase -> when (message.phase) {
                7 -> PHONE_CONNECTING
                13 -> REJECTED
                else -> null
            }
            is CarlinkitMessage.Unplugged -> PHONE_LEFT
            else -> null
        }
    }
}
