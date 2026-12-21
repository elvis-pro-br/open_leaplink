package com.leaplink.app.transport.usb.carplay

import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbRequest
import java.io.Closeable
import java.nio.ByteBuffer
import java.util.concurrent.TimeoutException

/**
 * Enfileira e colhe leituras assíncronas de uma [UsbDeviceConnection].
 *
 * É uma costura fina de propósito. Ela existe por duas razões, nenhuma delas
 * "abstrair o Android":
 *
 * 1. **Registrar o contrato.** Quem usa esta fila tem de ser o **único** a
 *    chamar `requestWait` naquela conexão, e tem de **cancelar** os requests
 *    pendentes antes de [close]. Dois chamadores de `requestWait` na mesma
 *    conexão colhem a conclusão um do outro, e o sintoma aparece como leitura
 *    que some.
 * 2. **Manter os call sites iguais aos do upstream**, para o porte do
 *    `Iap2UsbMuxHost` ser legível contra o original.
 *
 * ## O que ficou de fora do porte, e por quê
 *
 * O xcertplay carrega aqui um caminho inteiro para **Android 7.x** (API 25):
 * `queue(ByteBuffer, Int)` com uma thread auxiliar (`UsbCompletionReaper`) que
 * transforma o `requestWait()` bloqueante em conclusões com timeout, porque
 * `queue(ByteBuffer)` e `requestWait(timeout)` só existem da API 26 em diante.
 * O DiPlay precisa disso: ele suporta centrais a partir do Android 7.1.
 *
 * O LeapLink tem **`minSdk = 30`**. Aquele caminho é código morto aqui — ~100
 * linhas de concorrência com thread, fila e estado de falha que nunca
 * executariam e que ninguém poderia testar no alvo. Foi deixado fora
 * conscientemente, não por descuido. Se um dia o minSdk baixar de 26, é em
 * `transport/UsbRequestQueue.kt` do xcertplay que o caminho está.
 */
internal class UsbRequestQueue(
    private val connection: UsbDeviceConnection,
) : Closeable {

    /**
     * Enfileira [buffer] da posição ao limite; a leitura concluída avança a
     * posição. Devolve `false` quando o Android recusa o enfileiramento — ver
     * [UsbReadQueuePolicy], que é quem decide o que fazer com a recusa.
     */
    fun queue(request: UsbRequest, buffer: ByteBuffer): Boolean = request.queue(buffer)

    /**
     * O próximo request concluído, ou `null` quando o Android reporta conexão
     * falhada.
     *
     * @throws TimeoutException se nenhum concluir em [timeoutMillis].
     */
    @Throws(TimeoutException::class)
    fun await(timeoutMillis: Long): UsbRequest? {
        require(timeoutMillis > 0) { "timeoutMillis tem de ser positivo" }
        return connection.requestWait(timeoutMillis)
    }

    /**
     * Nada a liberar: sem a thread auxiliar do caminho legado, esta fila não
     * tem recurso próprio. Mantido para o chamador fechar simetricamente, e
     * para o dia em que voltar a ter.
     */
    override fun close() = Unit
}
