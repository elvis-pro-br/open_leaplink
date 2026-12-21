package com.leaplink.app.transport.usb.carplay

import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbRequest
import android.os.Build
import java.nio.ByteBuffer
import java.util.concurrent.TimeoutException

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
 * ## O cuidado com o request cancelado
 *
 * Quando a leitura expira, o `UsbRequest` ainda está na fila do kernel. Se a
 * gente simplesmente o abandonasse, a **próxima** leitura colheria a conclusão
 * da leitura antiga e os bytes sairiam deslocados — corrupção que apareceria
 * como erro de protocolo muito longe daqui. Por isso [drainCancelledRead]
 * cancela **e espera a conclusão** antes de devolver `null`, e a checagem
 * `completed !== request` existe para pegar exatamente esse embaralhamento.
 *
 * Todas as operações têm de rodar fora da thread principal.
 *
 * ## Por que voltou (29/10/2026)
 *
 * É o [UsbMuxPipe] da 0.4.1g, sem mudança de comportamento, usado só no "modo de
 * compatibilidade do AirPlay com fio" ([CarPlayUsbCompat]). Ganhou apenas o [UsbIoTrace].
 * Não misturar com o [UsbCompletionHub]: aqui o único `requestWait` da conexão é o da
 * [UsbRequestQueue].
 */
class LegacyUsbMuxPipe internal constructor(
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
    private var pendingRead: UsbRequest? = null
    private val readQueuePolicy = UsbReadQueuePolicy()
    private val requests = UsbRequestQueue(connection)
    private val trace = UsbIoTrace("usbmux")

    override fun write(data: ByteArray, timeoutMillis: Int) = synchronized(writeLock) {
        checkOpen()
        require(timeoutMillis > 0) { "timeoutMillis tem de ser positivo" }
        if (data.isEmpty()) return@synchronized
        val startNs = System.nanoTime()
        val transferred = connection.bulkTransfer(outEndpoint, data, data.size, timeoutMillis)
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
        val request = UsbRequest()
        val startNs = System.nanoTime()
        var initialized = false
        try {
            if (!request.initialize(connection, inEndpoint)) {
                throw CarPlayUsbException.DeviceUnavailable(
                    "Android não inicializou a leitura USBMUX (${requestDiagnostics(timeoutMillis)})",
                )
            }
            initialized = true
            val buffer = ByteBuffer.allocateDirect(USBMUX_READ_CHUNK_BYTES)
            val queueResult = synchronized(stateLock) {
                checkOpenLocked()
                pendingRead = request
                readQueuePolicy.queue(buffer, ::checkOpenLocked) { requests.queue(request, it) }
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
            val completed = try {
                requests.await(timeoutMillis)
            } catch (_: TimeoutException) {
                drainCancelledRead(request)
                return@synchronized null
            }
            if (completed == null) {
                throw failPipe("Android não devolveu a leitura USBMUX")
            }
            if (completed !== request) {
                throw failPipe("Android concluiu um request USB inesperado")
            }
            return@synchronized ByteArray(buffer.position()).also {
                buffer.flip()
                buffer.get(it)
                trace.read(it.size, System.nanoTime() - startNs)
            }
        } catch (error: CarPlayUsbException) {
            trace.failure("leitura", error)
            throw error
        } catch (error: RuntimeException) {
            throw failPipe("leitura USBMUX falhou", error).also { trace.failure("leitura", it) }
        } finally {
            synchronized(stateLock) {
                if (pendingRead === request) pendingRead = null
            }
            if (initialized) request.cancel()
            request.close()
        }
    }

    override fun close() {
        val requestToCancel = synchronized(stateLock) {
            if (closed) return
            closed = true
            pendingRead
        }
        requestToCancel?.cancel()
        requests.close()
        connection.close()
    }

    private fun checkOpen() {
        synchronized(stateLock) { checkOpenLocked() }
    }

    private fun checkOpenLocked() {
        failure?.let { throw it }
        if (closed) throw CarPlayUsbException.DeviceUnavailable("a sessão USBMUX está fechada")
    }

    /**
     * Cancela a leitura expirada **e colhe a conclusão dela**.
     *
     * Sem isto, a leitura seguinte colheria esta e os bytes sairiam deslocados.
     * Ver o KDoc da classe.
     */
    private fun drainCancelledRead(request: UsbRequest) {
        if (!request.cancel()) {
            throw failPipe("Android não cancelou a leitura USBMUX expirada")
        }
        val completed = try {
            requests.await(CANCEL_DRAIN_TIMEOUT_MILLIS)
        } catch (_: TimeoutException) {
            throw failPipe("timeout drenando a leitura USBMUX cancelada")
        }
        if (completed !== request) {
            throw failPipe("Android não drenou a leitura USBMUX cancelada")
        }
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
        const val CANCEL_DRAIN_TIMEOUT_MILLIS = 1_000L
    }
}
