package com.leaplink.app.ui.projection

import com.leaplink.app.transport.usb.UsbConnectionState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Textos da tela inicial USB; separados para teste sem Compose. */
internal object UsbHomeText {

    fun isConnecting(state: UsbConnectionState): Boolean = when (state) {
        UsbConnectionState.DEVICE_DETECTED,
        UsbConnectionState.PERMISSION_REQUESTED,
        UsbConnectionState.SWITCHING_TO_ACCESSORY,
        UsbConnectionState.ACCESSORY_DETECTED,
        UsbConnectionState.CONNECTING -> true
        else -> false
    }

    fun statusFor(state: UsbConnectionState, deviceAttached: Boolean): String = when (state) {
        UsbConnectionState.PERMISSION_REQUESTED -> "Autorize o acesso USB na tela"
        UsbConnectionState.DEVICE_DETECTED,
        UsbConnectionState.SWITCHING_TO_ACCESSORY,
        UsbConnectionState.ACCESSORY_DETECTED,
        UsbConnectionState.CONNECTING -> "Conectando ao celular…"
        UsbConnectionState.CONNECTED -> "Conectado"
        UsbConnectionState.AWAITING_USER_SELECTION ->
            if (deviceAttached) "Dispositivo USB detectado" else "Conecte o celular no cabo USB"
        UsbConnectionState.IDLE -> "Conecte o celular no cabo USB"
    }

    fun lastUsed(epochMs: Long, locale: Locale = Locale.forLanguageTag("pt-BR")): String {
        if (epochMs <= 0L) return "Já conectado"
        val formatted = SimpleDateFormat("dd/MM/yyyy HH:mm", locale).format(Date(epochMs))
        return "Última conexão: $formatted"
    }

    /**
     * Título da lista de aparelhos no cabo.
     *
     * Com [connectableCount] em zero, nada ali projeta — a lista informa, não
     * convida a tocar, e um "toque no seu" seria uma instrução que não leva a
     * nada. Esse é o caso de um iPhone ou um adaptador sozinho no cabo.
     */
    fun pickTitle(connectableCount: Int, autoConnectEnabled: Boolean): String = when {
        connectableCount == 0 -> "No cabo agora"
        !autoConnectEnabled -> "Toque para projetar"
        else -> "Vários aparelhos no cabo — toque no seu"
    }

    /**
     * Terceira linha de um aparelho memorizado: protocolo e última conexão.
     *
     * Os três protocolos dividem uma lista só, ordenada pela última conexão.
     * Sem o protocolo na linha, duas memórias de nomes parecidos ficam
     * indistinguíveis — e é justamente por onde cada uma projetou que decide
     * qual o usuário quer.
     */
    fun memoryDetail(
        protocol: com.leaplink.app.protocol.ProtocolKind,
        epochMs: Long,
        locale: Locale = Locale.forLanguageTag("pt-BR"),
    ): String = "${protocol.label} · ${lastUsed(epochMs, locale)}"

    /**
     * Segunda linha de um aparelho de outra fonte (o dongle): o selo, por onde
     * ele projeta e quando — ou, com a fonte fora do cabo, o que fazer.
     */
    fun externalDetail(
        device: com.leaplink.app.devices.ExternalDevice,
        locale: Locale = Locale.forLanguageTag("pt-BR"),
    ): String {
        val usage = device.lastConnectedMs?.let { memoryDetail(device.projects, it, locale) }
            ?: device.projects.label
        val reach = if (device.online) "" else " · conecte o ${device.via.label} no cabo"
        return "${device.badge} · $usage$reach"
    }
}
