package com.leaplink.app.carlinkit

import com.leaplink.app.carlinkit.protocol.PhoneType
import com.leaplink.app.carlinkit.session.CarlinkitAdapterEvent
import com.leaplink.app.carlinkit.session.CarlinkitState

/** Os textos da tela inicial enquanto o dongle conecta. */
internal object CarlinkitStatus {

    /** Sem imagem depois disso, a tela oferece reconectar. */
    const val SLOW_AFTER_MS = 30_000L

    private const val WAITING_DETAIL = "O celular pareado com o AutoKit conecta sozinho, sem fio."

    /**
     * Título e detalhe da etapa. Esperando o celular, o último aviso do dongle
     * ([event]) diz em que ponto a busca está; com o celular conectando, só a
     * recusa da negociação muda o texto.
     */
    fun text(state: CarlinkitState, event: CarlinkitAdapterEvent? = null): Pair<String, String?> = when (state) {
        CarlinkitState.Idle -> "AutoKit" to "Preparando a conexão…"
        is CarlinkitState.Starting -> state.status to null
        CarlinkitState.WaitingPhone -> event?.let(::eventText) ?: ("Aguardando o celular…" to WAITING_DETAIL)
        is CarlinkitState.PhoneConnected -> if (event == CarlinkitAdapterEvent.REJECTED) {
            eventText(event)
        } else {
            "Conectando ${state.name ?: "o celular"}…" to protocolLabel(state.phone)
        }
        is CarlinkitState.Streaming -> protocolLabel(state.phone) to null
        is CarlinkitState.Blocked -> "O AutoKit está esperando" to "A projeção está com ${holderLabel(state.holder)}."
        is CarlinkitState.Failed -> state.reason to "Tentando de novo…"
    }

    /**
     * A conexão está demorando. Vale nas etapas em que algo deveria estar
     * acontecendo — não esperando o celular, que pode nem estar no carro.
     */
    fun isSlow(state: CarlinkitState, elapsedMs: Long): Boolean =
        elapsedMs >= SLOW_AFTER_MS && (state is CarlinkitState.Starting || state is CarlinkitState.PhoneConnected ||
            state is CarlinkitState.Failed)

    /** Os avisos do dongle, como os apps do fabricante mostram na tela principal. */
    fun eventText(event: CarlinkitAdapterEvent): Pair<String, String?> = when (event) {
        CarlinkitAdapterEvent.SEARCHING -> "Procurando o celular…" to "Deixe o Bluetooth e o Wi-Fi do celular ligados."
        CarlinkitAdapterEvent.PAIRING -> "Pareando por Bluetooth…" to "Confirme o pareamento no celular."
        CarlinkitAdapterEvent.BLUETOOTH_CONNECTED -> "Celular conectado por Bluetooth" to "Conectando ao Wi-Fi do AutoKit…"
        CarlinkitAdapterEvent.FOUND -> "Celular encontrado" to "Conectando ao Wi-Fi do AutoKit…"
        CarlinkitAdapterEvent.WIFI_CONNECTED -> "Celular conectado ao Wi-Fi do AutoKit" to "Iniciando a projeção…"
        CarlinkitAdapterEvent.NOT_FOUND ->
            "Celular não encontrado" to "Confira se o Bluetooth e o Wi-Fi do celular estão ligados. O AutoKit continua procurando."
        CarlinkitAdapterEvent.CONNECT_FAILED -> "Não foi possível conectar o celular" to "O AutoKit vai tentar de novo."
        CarlinkitAdapterEvent.BLUETOOTH_DISCONNECTED -> "O Bluetooth do celular desconectou" to WAITING_DETAIL
        CarlinkitAdapterEvent.PHONE_CONNECTING -> "Celular conectando…" to "Iniciando a projeção…"
        CarlinkitAdapterEvent.REJECTED ->
            "O celular recusou a conexão" to "Desconecte o celular do AutoKit e conecte de novo."
        CarlinkitAdapterEvent.PHONE_LEFT -> "Celular desconectado" to "Aguardando o celular voltar…"
    }

    private fun protocolLabel(phone: PhoneType): String =
        if (phone.isCarPlay) "CarPlay" else if (phone == PhoneType.ANDROID_AUTO) "Android Auto" else "Projeção"

    private fun holderLabel(holder: String): String = when (holder) {
        "ANDROID_AUTO" -> "o Android Auto"
        "CARPLAY" -> "o CarPlay"
        else -> "outro aparelho"
    }
}
