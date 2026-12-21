package com.leaplink.app.ui.projection

import com.leaplink.app.protocol.ProtocolKind
import com.leaplink.app.transport.usb.UsbDeviceCandidate

/**
 * A linha de identidade da tela inicial: **quem projeta** e **o gadget
 * conectado**.
 *
 * A main é app único — ela não escolhe protocolo, informa. A escolha mora em
 * Configurações. Esta linha responde de relance as duas perguntas que a tela
 * inicial precisa responder antes de qualquer lista: por qual protocolo esta
 * central projeta, e o que está no cabo agora.
 *
 * Separado do Compose para ser testado como texto.
 */
internal object ProjectionIdentityText {

    /**
     * O nome do aparelho a mostrar, a partir do que está no barramento.
     *
     * Um só aparelho: o nome dele. Vários: o primeiro da lista, que já vem
     * ordenada com o provável celular no topo, mais a contagem do resto —
     * listar três nomes numa linha de painel de carro não se lê em
     * movimento, e a lista completa está logo abaixo.
     */
    fun gadgetName(devices: List<UsbDeviceCandidate>): String = when {
        devices.isEmpty() -> ""
        devices.size == 1 -> devices.first().friendlyName
        else -> "${devices.first().friendlyName} +${devices.size - 1}"
    }

    /**
     * "Android Auto · Galaxy A54 5G", ou só "Android Auto" com o cabo vazio.
     *
     * Sem aparelho não há reticências nem "nenhum dispositivo": a linha de
     * status abaixo já diz para conectar o cabo, e repetir a ausência em duas
     * linhas seguidas só gasta altura.
     */
    fun line(projecting: ProtocolKind, gadgetName: String): String =
        if (gadgetName.isBlank()) projecting.label
        else "${projecting.label} · $gadgetName"
}
