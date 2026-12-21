package com.leaplink.app.transport.usb.carplay

import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbRequest
import com.leaplink.app.diagnostics.OalLog
import java.io.Closeable
import java.nio.ByteBuffer
import java.util.IdentityHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * O **único** que chama `requestWait` numa conexão USB: uma thread colhe toda conclusão e acorda
 * quem enfileirou aquele request.
 *
 * ## Por que existe (28/10/2026)
 *
 * Dois chamadores de `requestWait` na mesma conexão colhem a conclusão um do outro (ver o
 * contrato da antiga `UsbRequestQueue`). Por isso as escritas e o endpoint de status ficavam
 * no `bulkTransfer` — e o `bulkTransfer` prende o `byte[]` numa seção crítica do JNI
 * (`GetPrimitiveArrayCritical`) durante toda a espera. Com a seção aberta a ART não faz o
 * *thread flip* da coleta de lixo, e quem precisa de memória para junto: no C10 (Thiago,
 * 0.4.1e, cabo) quatro travadas de ~430 ms (`ThreadFlipBegin blocked`,
 * `IncrementDisableThreadFlip blocked`) caíram em cortes de áudio, com áudio e vídeo parados.
 * Com um coletor por conexão, leitura, escrita e status são todos `UsbRequest` com buffer
 * direto, e nenhuma espera fica dentro de seção crítica.
 *
 * Regra de uso: registre com [submit] (registra **antes** de enfileirar, porque a conclusão
 * pode chegar antes de `queue` voltar) e espere a [Completion]. Request que expirou continua
 * na fila do kernel; quem o reaproveitar espera a mesma [Completion] ou o cancela e espera a
 * conclusão do cancelamento antes de mexer no buffer.
 *
 * [reap] é o `requestWait(timeout)` da conexão (injetável para teste): lança
 * [TimeoutException] quando nada concluiu, e `null` é conexão falhada.
 */
internal class UsbCompletionHub<R : Any>(
    private val name: String,
    private val reap: (timeoutMillis: Long) -> R?,
    private val onDiagnostic: (String) -> Unit = {},
) : Closeable {

    /** A conclusão de um request enfileirado. [failed]: a conexão caiu, o request não volta. */
    class Completion internal constructor() {
        private val latch = CountDownLatch(1)
        @Volatile var failed = false
            private set
        val isDone: Boolean get() = latch.count == 0L
        /** `true` quando concluiu (ou falhou) dentro do prazo. */
        fun await(timeoutMillis: Long): Boolean = latch.await(timeoutMillis.coerceAtLeast(0), TimeUnit.MILLISECONDS)
        internal fun finish(failed: Boolean) {
            this.failed = failed
            latch.countDown()
        }
    }

    private val pending = IdentityHashMap<R, Completion>()
    @Volatile private var running = true
    @Volatile var failure: String? = null
        private set
    private val thread = Thread(::run, name).apply {
        isDaemon = true
        // Acordar quem espera USB é o caminho de todo áudio e vídeo por cabo.
        priority = Thread.MAX_PRIORITY
        start()
    }

    /**
     * Registra [request] e chama [queue] (o `request.queue(buffer)`). `null` quando o Android
     * recusou o enfileiramento — o registro é desfeito e o buffer está intacto.
     */
    fun submit(request: R, queue: () -> Boolean): Completion? {
        val completion = Completion()
        synchronized(pending) {
            failure?.let { completion.finish(failed = true); return completion }
            check(pending.put(request, completion) == null) { "request USB já está enfileirado" }
        }
        val queued = try {
            queue()
        } catch (error: RuntimeException) {
            synchronized(pending) { pending.remove(request) }
            throw error
        }
        if (!queued) {
            synchronized(pending) { pending.remove(request) }
            return null
        }
        return completion
    }

    private fun run() {
        while (running) {
            val completed = try {
                reap(REAP_SLICE_MILLIS)
            } catch (_: TimeoutException) {
                continue
            } catch (error: RuntimeException) {
                if (running) failAll("requestWait falhou: ${error.message}")
                return
            }
            if (completed == null) {
                if (!running) return
                // Sem nada enfileirado o Android pode devolver null sem que a conexão tenha caído.
                if (synchronized(pending) { pending.isEmpty() }) {
                    try { Thread.sleep(IDLE_NULL_BACKOFF_MILLIS) } catch (_: InterruptedException) { return }
                    continue
                }
                failAll("Android não devolveu o request USB")
                return
            }
            val owner = synchronized(pending) { pending.remove(completed) }
            if (owner == null) runCatching { onDiagnostic("usb: conclusão sem dono descartada") }
            else owner.finish(failed = false)
        }
    }

    private fun failAll(reason: String) {
        val waiters = synchronized(pending) {
            if (failure == null) failure = reason
            pending.values.toList().also { pending.clear() }
        }
        // Na falha do cabo da 0.4.1h não havia rastro disto (29/10/2026); fechar sem ninguém esperando não conta.
        if (waiters.isNotEmpty() || reason != CLOSED_REASON) {
            runCatching { OalLog.w(TAG, "$name: falha geral ($reason); soltando ${waiters.size} espera(s)") }
        }
        waiters.forEach { it.finish(failed = true) }
    }

    /** Para o coletor e solta quem espera. Chamar antes de fechar a conexão. */
    override fun close() {
        running = false
        try {
            thread.join(REAP_SLICE_MILLIS + 250L)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        failAll(CLOSED_REASON)
    }

    companion object {
        /** Fatia do `requestWait`: é também o atraso máximo do [close]. */
        const val REAP_SLICE_MILLIS = 100L
        private const val TAG = "UsbCompletionHub"
        private const val CLOSED_REASON = "conexão USB fechada"
        private const val IDLE_NULL_BACKOFF_MILLIS = 2L

        fun forConnection(connection: UsbDeviceConnection, name: String, onDiagnostic: (String) -> Unit = {}) =
            UsbCompletionHub<UsbRequest>(name, { connection.requestWait(it) }, onDiagnostic)
    }
}

/**
 * Bulk OUT por `UsbRequest` persistente e buffer direto reaproveitado, no lugar do
 * `bulkTransfer` (ver [UsbCompletionHub]). Escritas maiores que [maxChunkBytes] saem em
 * pedaços múltiplos do pacote USB, o que no fio dá a mesma sequência de pacotes.
 *
 * Não é thread-safe: o dono serializa as escritas (os dois usuários já têm `writeLock`).
 */
internal class UsbBulkOut(
    private val connection: UsbDeviceConnection,
    private val endpoint: UsbEndpoint,
    private val hub: UsbCompletionHub<UsbRequest>,
    private val maxChunkBytes: Int = DEFAULT_CHUNK_BYTES,
) : Closeable {
    private var request: UsbRequest? = null
    private var buffer: ByteBuffer = ByteBuffer.allocateDirect(INITIAL_BUFFER_BYTES)

    /**
     * Escreve [length] bytes de [data] em até [timeoutMillis]. Devolve os bytes entregues, ou
     * `-1` se o aparelho não aceitou a tempo (o que sobrou foi cancelado, como no timeout do
     * `bulkTransfer`). Falha da conexão vira [CarPlayUsbException].
     */
    fun write(data: ByteArray, offset: Int, length: Int, timeoutMillis: Int): Int {
        if (length == 0) return 0
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000L
        var written = 0
        while (written < length) {
            val chunk = minOf(maxChunkBytes, length - written)
            val remainingMillis = (deadline - System.nanoTime()) / 1_000_000L
            if (remainingMillis <= 0) return -1
            val sent = writeOnce(data, offset + written, chunk, remainingMillis)
            if (sent != chunk) return -1
            written += sent
        }
        return written
    }

    private fun writeOnce(data: ByteArray, offset: Int, length: Int, timeoutMillis: Long): Int {
        val current = request ?: UsbRequest().also {
            if (!it.initialize(connection, endpoint)) {
                it.close()
                throw CarPlayUsbException.DeviceUnavailable("Android não inicializou a escrita USB")
            }
            request = it
        }
        if (buffer.capacity() < length) buffer = ByteBuffer.allocateDirect(maxOf(length, buffer.capacity() * 2))
        buffer.clear()
        buffer.put(data, offset, length)
        buffer.flip()
        val completion = hub.submit(current) { current.queue(buffer) }
            ?: throw CarPlayUsbException.DeviceUnavailable("Android não enfileirou a escrita USB ($length bytes)")
        if (!completion.await(timeoutMillis)) {
            // NAK até o prazo: cancela e só volta depois que o kernel soltou o buffer.
            current.cancel()
            if (!completion.await(CANCEL_DRAIN_MILLIS)) {
                throw CarPlayUsbException.DeviceUnavailable("timeout drenando escrita USB cancelada")
            }
            if (completion.failed) throw CarPlayUsbException.DeviceUnavailable(hub.failure ?: "escrita USB falhou")
            return if (buffer.position() == length) length else -1
        }
        if (completion.failed) throw CarPlayUsbException.DeviceUnavailable(hub.failure ?: "escrita USB falhou")
        return buffer.position()
    }

    override fun close() {
        runCatching { request?.cancel() }
        runCatching { request?.close() }
        request = null
    }

    companion object {
        /** O teto de compatibilidade das leituras ([UsbReadQueuePolicy]) vale também para escrita. */
        const val DEFAULT_CHUNK_BYTES = UsbReadQueuePolicy.COMPATIBILITY_BYTES
        private const val INITIAL_BUFFER_BYTES = 4096
        private const val CANCEL_DRAIN_MILLIS = 1_000L
    }
}
