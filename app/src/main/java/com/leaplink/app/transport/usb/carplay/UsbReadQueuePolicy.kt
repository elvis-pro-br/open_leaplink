package com.leaplink.app.transport.usb.carplay

import java.nio.ByteBuffer

/**
 * O que aconteceu numa tentativa de enfileirar leitura.
 *
 * [fallbackBytes] só vem preenchido quando a primeira tentativa foi recusada e
 * a política repetiu com o tamanho de compatibilidade — é o dado que, no log do
 * carro, distingue "a central não aceita buffer grande" de "o pipe morreu".
 */
internal data class UsbReadQueueResult(
    val queued: Boolean,
    val firstBytes: Int,
    val fallbackBytes: Int? = null,
)

/**
 * Enfileira leitura USB encolhendo o buffer **só quando o aparelho recusa**.
 *
 * Importante não ler isto como "limite de tamanho da API 28": não é. O
 * `UsbRequest.queue(ByteBuffer)` do Android aceita qualquer tamanho e, quando
 * devolve `false`, garante que o buffer ficou intacto. O que se observa em campo
 * é que **alguns controladores recusam** o enfileiramento de buffer grande, sem
 * dizer por quê. Então a política é uma hipótese de compatibilidade, verificada
 * em tempo de execução: tenta o tamanho pedido; se foi recusado e dava mais que
 * [COMPATIBILITY_BYTES], tenta uma vez com esse tamanho; se aí funcionou,
 * **memoriza** e passa a pedir sempre esse teto.
 *
 * A guarda do meio é o que torna isto seguro: se a chamada recusada **mexeu** no
 * estado do buffer, nós abortamos em vez de repetir. Repetir sobre um buffer em
 * estado ambíguo entregaria bytes deslocados ao desenquadrador, e o sintoma
 * apareceria como corrupção de protocolo muito longe daqui.
 *
 * Chame sob o lock de estado do pipe — inclusive a publicação, o enfileiramento
 * e a checagem de pipe aberto ([checkOpen]).
 *
 * Portado do xcertplay (`transport/UsbReadQueuePolicy.kt`, GPL-3.0).
 */
internal class UsbReadQueuePolicy {

    private var successfulLimit: Int? = null

    fun queue(
        buffer: ByteBuffer,
        checkOpen: () -> Unit,
        submit: (ByteBuffer) -> Boolean,
    ): UsbReadQueueResult {
        require(buffer.isDirect && !buffer.isReadOnly) {
            "leitura USB exige buffer direto e gravável"
        }
        checkOpen()
        val position = buffer.position()
        val originalLimit = buffer.limit()
        val firstBytes = minOf(buffer.remaining(), successfulLimit ?: buffer.remaining())
        buffer.limit(position + firstBytes)
        if (submit(buffer)) return UsbReadQueueResult(true, firstBytes)

        // O AOSP garante buffer intacto numa recusa explícita. Se mudou, a
        // chamada não foi uma recusa limpa — não repetir sobre estado ambíguo.
        check(buffer.position() == position && buffer.limit() == position + firstBytes) {
            "o enfileiramento USB recusado alterou o estado do buffer"
        }
        if (firstBytes <= COMPATIBILITY_BYTES) {
            buffer.limit(originalLimit)
            return UsbReadQueueResult(false, firstBytes)
        }
        checkOpen()
        buffer.limit(position + COMPATIBILITY_BYTES)
        val queued = submit(buffer)
        if (queued) successfulLimit = COMPATIBILITY_BYTES else buffer.limit(originalLimit)
        return UsbReadQueueResult(queued, firstBytes, COMPATIBILITY_BYTES)
    }

    internal companion object {
        /** Teto de compatibilidade da segunda tentativa. */
        const val COMPATIBILITY_BYTES = 16 * 1024
    }
}
