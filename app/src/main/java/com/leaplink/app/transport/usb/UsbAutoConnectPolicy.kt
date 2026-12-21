package com.leaplink.app.transport.usb


/** Automatic cable selection uses the current USB descriptors/AOA response, never phone history. */
internal object UsbAutoConnectPolicy {

    sealed interface Decision {
        /** Conectar a este dispositivo agora. [reason] vai para o log. */
        data class Connect(val deviceName: String, val reason: String) : Decision
        /** Nada a fazer: sem candidatos, ou conexão automática desligada. */
        data object Wait : Decision
        /** Dois ou mais celulares que já responderam AOA — mostrar a lista. */
        data object AskUser : Decision
        /** Só perguntar GET_PROTOCOL, sem trocar para acessório. */
        data class Probe(val deviceName: String) : Decision
    }

    fun decide(
        candidates: List<UsbDeviceCandidate>,
        autoConnectEnabled: Boolean,
    ): Decision {
        if (candidates.isEmpty()) return Decision.Wait

        // O celular já voltou em modo acessório: é a perna de volta da troca
        // AOA que nós mesmos disparamos, então não há o que perguntar.
        candidates.firstOrNull { it.isAccessoryMode }?.let {
            return Decision.Connect(it.deviceName, "modo acessório")
        }

        // A lista nunca mostra o que não respondeu ao AOA (pedido de
        // 08/10/2026). Achado um celular de verdade, a sondagem para.
        val responders = candidates.filter { it.respondsAoa }
        if (responders.isNotEmpty()) {
            if (!autoConnectEnabled) return Decision.Wait
            return if (responders.size == 1) {
                Decision.Connect(responders.first().deviceName, "único que responde AOA")
            } else Decision.AskUser
        }

        // Ninguém provado ainda: sonda um por vez, na ordem dos prováveis —
        // fabricante de celular conhecido, depois cara de celular, depois o
        // resto. Quem responder -1 vira mudo e some; o próximo tique tenta o
        // seguinte. Um celular em "somente carga" falha a heurística mas
        // continua na fila: o handshake AOA é só endpoint 0.
        val next = candidates.sortedWith(
            compareByDescending<UsbDeviceCandidate> { it.isPhoneVendor }
                .thenByDescending { it.isLikelyPhone },
        ).first()
        // Com a conexão automática ligada, sondar e trocar são o mesmo passo.
        // Desligada, só se pergunta GET_PROTOCOL: o aparelho aparece na lista
        // e espera o toque.
        return if (autoConnectEnabled) Decision.Connect(next.deviceName, "sondando AOA")
               else Decision.Probe(next.deviceName)
    }
}
