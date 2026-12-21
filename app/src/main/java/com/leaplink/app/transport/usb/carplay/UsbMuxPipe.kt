package com.leaplink.app.transport.usb.carplay

import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbRequest
import android.os.Build
import java.nio.ByteBuffer

/**
 * O pipe bulk full-duplex do USBMUX, bloqueante.
 *
 * Transporta **bytes**, não quadros: quem desenquadra é [UsbMuxFrameBuffer], e
 * quem fala USBMUX é [UsbMuxHost]. Esta classe não parseia nada.
 *
 * `read` devolver `null` significa **só** que o timeout passou — não que a
 * sessão morreu. A distinção importa: no USBMUX é normal ficar sem byte por
 * muito tempo, e tratar timeout como falha derrubaria sessões sadias. Falha de
 * verdade vira [CarPlayUsbException] e fica **grudada** no pipe
 * ([failure]/`checkOpenLocked`): depois da primeira, toda operação relança a
 * mesma causa em vez de inventar uma nova mais adiante.
 *
 * ## Um request só, persistente (28/10/2026)
 *
 * Até a 0.4.1 cada leitura criava um `UsbRequest` e um buffer direto de 64 KB novos
 * (no C10, ~2 por segundo: o "UsbRequestJNI init/close" do logcat), e a escrita era
 * `bulkTransfer`, que segura a coleta de lixo do app inteiro enquanto espera (ver
 * [UsbCompletionHub]). Agora há um request de leitura e um de escrita, com buffers
 * diretos reaproveitados, e o único `requestWait` da conexão é o do coletor.
 *
 * Leitura que expira **continua enfileirada** (como no [NcmUsbBridge]): a próxima
 * chamada espera a mesma conclusão, no mesmo buffer, então nenhum byte se perde nem
 * sai deslocado — o problema que o antigo cancelar-e-drenar resolvia deixa de existir.
 *
 * Todas as operações têm de rodar fora da thread principal.
 *
 * Portado do xcertplay, onde se chama `Iap2UsbSession`
 * (`transport/IphoneUsbHost.kt`, GPL-3.0). Renomeado aqui porque o nome
 * original engana — o próprio comentário do upstream diz que a classe não
 * parseia iAP2. Ver `docs/PORTING-CARPLAY.md`.
 */
class UsbMuxPipe internal constructor(
    private val connection: UsbDeviceConnection,
    private val outEndpoint: UsbEndpoint,
    private val inEndpoint: UsbEndpoint,
    private val onDiagnostic: (String) -> Unit = {},
) : UsbMuxBytePipe {

    private val stateLock = Any()
    private val readLock = Any()
    private val writeLock = Any()
    private var closed = false
    private var failure: CarPlayUsbException? = null
    private var readRequest: UsbRequest? = null
    private val readBuffer = ByteBuffer.allocateDirect(USBMUX_READ_CHUNK_BYTES)
    /** Leitura enfileirada ainda não colhida (guardada por `readLock`). */
    private var readCompletion: UsbCompletionHub.Completion? = null
    private val readQueuePolicy = UsbReadQueuePolicy()
    private val hub = UsbCompletionHub.forConnection(connection, "carplay-usbmux-reaper") {
        runCatching { onDiagnostic(it) }
    }
    private val bulkOut = UsbBulkOut(connection, outEndpoint, hub)
    private val trace = UsbIoTrace("usbmux")

    override fun write(data: ByteArray, timeoutMillis: Int) = synchronized(writeLock) {
        checkOpen()
        require(timeoutMillis > 0) { "timeoutMillis tem de ser positivo" }
        if (data.isEmpty()) return@synchronized
        val startNs = System.nanoTime()
        val transferred = try {
            bulkOut.write(data, 0, data.size, timeoutMillis)
        } catch (error: CarPlayUsbException) {
            trace.failure("escrita", error)
            throw failPipe("escrita USBMUX falhou: ${error.message}", error)
        }
        trace.write(data.size, transferred, System.nanoTime() - startNs)
        if (transferred != data.size) {
            throw CarPlayUsbException.DeviceUnavailable(
                "escrita USBMUX transferiu $transferred de ${data.size} bytes",
            )
        }
    }

    /** `null` apenas quando nenhuma conclusão chega antes de [timeoutMillis]. */
    override fun read(timeoutMillis: Long): ByteArray? = synchronized(readLock) {
        checkOpen()
        require(timeoutMillis > 0) { "timeoutMillis tem de ser positivo" }
        val startNs = System.nanoTime()
        try {
            if (readCompletion == null) queueRead(timeoutMillis)
            val completion = checkNotNull(readCompletion)
            if (!completion.await(timeoutMillis)) return@synchronized null
            readCompletion = null
            if (completion.failed) throw failPipe("Android não devolveu a leitura USBMUX (${hub.failure})")
            // Fechado no meio da espera: a conclusão é o cancelamento, não dado.
            checkOpen()
            readBuffer.flip()
            return@synchronized ByteArray(readBuffer.remaining()).also {
                readBuffer.get(it)
                trace.read(it.size, System.nanoTime() - startNs)
            }
        } catch (error: CarPlayUsbException) {
            trace.failure("leitura", error)
            throw error
        } catch (error: RuntimeException) {
            throw failPipe("leitura USBMUX falhou", error).also { trace.failure("leitura", it) }
        }
    }

    /** Chamar com `readLock`. Cria o request na primeira vez e o enfileira no buffer limpo. */
    private fun queueRead(timeoutMillis: Long) {
        val queueResult = synchronized(stateLock) {
            checkOpenLocked()
            val request = readRequest ?: UsbRequest().also {
                if (!it.initialize(connection, inEndpoint)) {
                    it.close()
                    throw CarPlayUsbException.DeviceUnavailable(
                        "Android não inicializou a leitura USBMUX (${requestDiagnostics(timeoutMillis)})",
                    )
                }
                readRequest = it
            }
            readBuffer.clear()
            readQueuePolicy.queue(readBuffer, ::checkOpenLocked) { buffer ->
                hub.submit(request) { request.queue(buffer) }?.also { readCompletion = it } != null
            }
        }
        if (!queueResult.queued) {
            throw CarPlayUsbException.DeviceUnavailable(
                "Android não enfileirou a leitura USBMUX " +
                    "(${requestDiagnostics(timeoutMillis)} " +
                    "firstBytes=${queueResult.firstBytes} " +
                    "fallbackBytes=${queueResult.fallbackBytes ?: "not_attempted"})",
            )
        }
        // A política memoriza o teto aceito, então isto sai uma vez por pipe.
        if (queueResult.fallbackBytes != null) {
            runCatching {
                onDiagnostic(
                    "USBMUX read queue compatibility fallback api=${Build.VERSION.SDK_INT} " +
                        "endpoint=${describeUsbEndpoint(inEndpoint)} " +
                        "firstBytes=${queueResult.firstBytes} " +
                        "fallbackBytes=${queueResult.fallbackBytes}",
                )
            }
        }
    }

    override fun close() {
        val request = synchronized(stateLock) {
            if (closed) return
            closed = true
            readRequest
        }
        runCatching { request?.cancel() }
        // O coletor para antes da conexão: ninguém fica em requestWait numa conexão fechada.
        hub.close()
        runCatching { synchronized(writeLock) { bulkOut.close() } }
        connection.close()
        runCatching { request?.close() }
    }

    private fun checkOpen() {
        synchronized(stateLock) { checkOpenLocked() }
    }

    private fun checkOpenLocked() {
        failure?.let { throw it }
        if (closed) throw CarPlayUsbException.DeviceUnavailable("a sessão USBMUX está fechada")
    }

    /** Gruda a falha no pipe: a primeira causa é a que todo mundo vê depois. */
    private fun failPipe(
        message: String,
        cause: Throwable? = null,
    ): CarPlayUsbException.DeviceUnavailable {
        val error = CarPlayUsbException.DeviceUnavailable(message, cause)
        synchronized(stateLock) {
            if (failure == null) failure = error
        }
        return error
    }

    private fun requestDiagnostics(timeoutMillis: Long): String = buildString {
        append("api=").append(Build.VERSION.SDK_INT)
        append(" endpoint=").append(describeUsbEndpoint(inEndpoint))
        append(" timeoutMs=").append(timeoutMillis)
    }

    private companion object {
        const val USBMUX_READ_CHUNK_BYTES = 65_536
    }
}
