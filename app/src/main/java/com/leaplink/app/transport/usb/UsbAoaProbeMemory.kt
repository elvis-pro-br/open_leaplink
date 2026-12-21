package com.leaplink.app.transport.usb

/**
 * O que o barramento já respondeu ao GET_PROTOCOL do AOA, por VID:PID.
 *
 * Pedido do teste de 08/10/2026: a lista de dispositivos deve mostrar só quem
 * responde ao LeapLink, nunca o resto do barramento da central. Uma pergunta
 * AOA respondida com -1 é a prova de que aquele hardware não é um celular —
 * daí em diante ele some da lista e da conexão automática, inclusive depois
 * de reiniciar o app.
 *
 * A chave é VID:PID e não o caminho em /dev/bus/usb, que muda a cada plugada.
 * Um VID:PID que já respondeu AOA uma vez nunca é marcado como mudo: o
 * celular que acabou de trocar para acessório deixa por instantes o handle
 * antigo no barramento, e esse handle responde -1 (visto no emulador em
 * 08/10/2026 com o Galaxy A54). Sem essa trava, o próprio celular do usuário
 * entraria na lista negra.
 */
internal data class UsbAoaProbeMemory(
    val responders: Set<String> = emptySet(),
    val nonResponders: Set<String> = emptySet(),
) {
    fun respondsAoa(vendorId: Int, productId: Int): Boolean = key(vendorId, productId) in responders

    fun isKnownSilent(vendorId: Int, productId: Int): Boolean = key(vendorId, productId) in nonResponders

    /** Respondeu AOA: passa a ser candidato confiável e sai da lista de mudos. */
    fun withResponder(vendorId: Int, productId: Int): UsbAoaProbeMemory {
        val k = key(vendorId, productId)
        return copy(responders = responders + k, nonResponders = nonResponders - k)
    }

    /** GET_PROTOCOL < 1. Ignorado se esse VID:PID já respondeu alguma vez. */
    fun withNonResponder(vendorId: Int, productId: Int): UsbAoaProbeMemory {
        val k = key(vendorId, productId)
        if (k in responders) return this
        return copy(nonResponders = nonResponders + k)
    }

    companion object {
        fun key(vendorId: Int, productId: Int): String = "%04X:%04X".format(vendorId, productId)

        fun parse(serialized: String): Set<String> =
            serialized.split(',').map { it.trim().uppercase() }
                .filter { Regex("[0-9A-F]{4}:[0-9A-F]{4}").matches(it) }
                .toSet()

        fun serialize(keys: Set<String>): String = keys.sorted().joinToString(",")
    }
}
