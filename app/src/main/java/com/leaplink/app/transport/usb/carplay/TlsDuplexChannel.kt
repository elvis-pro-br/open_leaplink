package com.leaplink.app.transport.usb.carplay

import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult

/**
 * Fluxo de bytes em claro, carregado por um `SSLEngine` cliente sobre outro
 * fluxo que ele passa a possuir.
 *
 * [open] **completa o handshake antes de retornar** — quem recebe o canal já o
 * recebe pronto. Em troca, tudo aqui bloqueia e tem de rodar em thread de
 * trabalho.
 *
 * ## Por que `SSLEngine` e não `SSLSocket`
 *
 * O transporte por baixo não é um socket: é o fluxo TCP lógico do USBMUX
 * ([UsbMuxTcpStream]). `SSLSocket` exige um `Socket` de verdade; o `SSLEngine` é
 * a única API do JCA que separa a criptografia do transporte. O preço é ter de
 * conduzir o handshake e os buffers à mão — é o que `wrap`/`unwrap` e a máquina
 * de estados abaixo fazem.
 *
 * ## As três proteções contra laço infinito
 *
 * Conduzir o engine à mão abre três formas de travar para sempre, e cada uma tem
 * um teto explícito:
 *
 * - **Sem progresso:** o engine devolve `OK` sem consumir nem produzir byte.
 *   [checkProgress] conta e aborta em [MAXIMUM_NO_PROGRESS_STEPS].
 * - **Pós-handshake que não converge:** `NEED_WRAP`/`NEED_TASK` em ciclo.
 *   [progressPostHandshake] aborta em [MAXIMUM_CONTROL_STEPS].
 * - **Buffer que cresce sem parar:** [grow] dobra até
 *   [MAXIMUM_TLS_BUFFER_BYTES] e então falha, em vez de pedir memória sem fim.
 *
 * Sem esses tetos, uma resposta malformada do outro lado viraria uma thread
 * presa em 100% de CPU dentro do carro — o pior modo de falha possível aqui.
 *
 * A falha fica **grudada** no canal ([failure]): depois da primeira, toda
 * operação relança a mesma causa, em vez de inventar uma nova mais adiante.
 *
 * Esta classe não manda `StartSession`/`StartService` e não persiste nada.
 *
 * Portado do xcertplay (`transport/TlsDuplexChannel.kt`, GPL-3.0).
 */
class TlsDuplexChannel private constructor(
    private val underlying: BlockingDuplexByteStream,
    private val engine: SSLEngine,
) : BlockingDuplexByteStream {

    private val stateLock = Any()
    private val engineLock = Any()
    private val readLock = Any()
    private val writeLock = Any()
    private val encryptedInput = ByteQueue()
    private val plaintextInput = ByteQueue()
    private var closed = false
    private var inboundEnded = false
    private var failure: CarPlayUsbException? = null

    override fun send(data: ByteArray) = synchronized(writeLock) {
        checkWritable()
        if (data.isEmpty()) return@synchronized
        try {
            val source = ByteBuffer.wrap(data)
            while (source.hasRemaining()) {
                val outcome = wrap(source)
                sendEncrypted(outcome.bytes)
                if (outcome.result.status == SSLEngineResult.Status.CLOSED) {
                    throw CarPlayUsbException.Protocol("fluxo TLS de saída fechou durante o envio")
                }
                if (progressPostHandshake(outcome.result.handshakeStatus)) {
                    throw CarPlayUsbException.Protocol(
                        "o envio TLS exige processamento pós-handshake de entrada",
                    )
                }
                if (outcome.result.bytesConsumed() == 0 && outcome.bytes.isEmpty()) {
                    throw CarPlayUsbException.Protocol("o envio TLS não progrediu")
                }
            }
        } catch (error: Exception) {
            throw fail(error)
        }
    }

    override fun recv(maxBytes: Int, timeoutMillis: Long): ByteArray? = synchronized(readLock) {
        require(maxBytes > 0) { "maxBytes tem de ser positivo" }
        require(timeoutMillis > 0) { "timeoutMillis tem de ser positivo" }
        try {
            receiveLocked(maxBytes, Deadline(timeoutMillis))
        } catch (error: Exception) {
            throw fail(error)
        }
    }

    override fun close() {
        val shouldClose = synchronized(stateLock) {
            if (closed) {
                false
            } else {
                closed = true
                true
            }
        }
        if (!shouldClose) return
        try {
            synchronized(writeLock) {
                synchronized(engineLock) {
                    if (!engine.isOutboundDone) engine.closeOutbound()
                }
                var steps = 0
                while (steps++ < MAXIMUM_CLOSE_WRAP_STEPS &&
                    !synchronized(engineLock) { engine.isOutboundDone }
                ) {
                    val outcome = wrap(ByteBuffer.allocate(0))
                    sendEncrypted(outcome.bytes)
                    var status = outcome.result.handshakeStatus
                    if (status == SSLEngineResult.HandshakeStatus.NEED_TASK) {
                        status = runDelegatedTasks()
                    }
                    if (outcome.result.status == SSLEngineResult.Status.CLOSED ||
                        status != SSLEngineResult.HandshakeStatus.NEED_WRAP
                    ) {
                        break
                    }
                }
            }
        } catch (_: Exception) {
            // O close_notify é melhor-esforço; fechar o transporte é o que vale.
        } finally {
            try {
                underlying.close()
            } catch (_: Exception) {
                // O estado local continua fechado.
            }
        }
    }

    private fun performHandshake(timeoutMillis: Long) {
        val deadline = Deadline(timeoutMillis)
        var status = synchronized(engineLock) {
            engine.beginHandshake()
            engine.handshakeStatus
        }
        var noProgress = 0
        while (!isHandshakeComplete(status)) {
            deadline.requireRemainingMillis()
            when {
                status == SSLEngineResult.HandshakeStatus.NEED_TASK -> {
                    status = runDelegatedTasks()
                    noProgress = 0
                }
                status == SSLEngineResult.HandshakeStatus.NEED_WRAP -> {
                    val outcome = synchronized(writeLock) {
                        wrap(ByteBuffer.allocate(0)).also { sendEncrypted(it.bytes) }
                    }
                    if (outcome.result.status == SSLEngineResult.Status.CLOSED) {
                        throw CarPlayUsbException.Protocol("handshake TLS fechou ao empacotar")
                    }
                    status = outcome.result.handshakeStatus
                    noProgress = checkProgress(outcome, noProgress)
                }
                isNeedUnwrap(status) -> {
                    val outcome = unwrap()
                    plaintextInput.append(outcome.bytes)
                    when (outcome.result.status) {
                        SSLEngineResult.Status.OK -> {
                            status = outcome.result.handshakeStatus
                            noProgress = checkProgress(outcome, noProgress)
                        }
                        SSLEngineResult.Status.BUFFER_UNDERFLOW -> {
                            val incoming = underlying.recv(
                                RECEIVE_CHUNK_BYTES,
                                deadline.requireRemainingMillis(),
                            ) ?: throw CarPlayUsbException.TimedOut("handshake TLS expirou")
                            if (incoming.isEmpty()) {
                                throw CarPlayUsbException.Protocol(
                                    "o transporte terminou durante o handshake TLS",
                                )
                            }
                            encryptedInput.append(incoming)
                            noProgress = 0
                        }
                        SSLEngineResult.Status.CLOSED ->
                            throw CarPlayUsbException.Protocol(
                                "o par fechou durante o handshake TLS",
                            )
                        SSLEngineResult.Status.BUFFER_OVERFLOW ->
                            error("unwrap trata overflow internamente")
                    }
                }
                else -> throw CarPlayUsbException.Protocol(
                    "estado de handshake TLS não suportado ${status.name}",
                )
            }
        }
        deadline.requireRemainingMillis()
    }

    private fun receiveLocked(maxBytes: Int, deadline: Deadline): ByteArray? {
        plaintextInput.take(maxBytes)?.let { return it }
        synchronized(stateLock) {
            failure?.let { throw it }
            if (inboundEnded) return ByteArray(0)
            if (closed) throw CarPlayUsbException.DeviceUnavailable("o canal TLS está fechado")
        }

        var noProgress = 0
        while (true) {
            if (deadline.remainingMillis() == null) return null
            val outcome = unwrap()
            plaintextInput.append(outcome.bytes)
            when (outcome.result.status) {
                SSLEngineResult.Status.OK -> {
                    noProgress = checkProgress(outcome, noProgress)
                    progressPostHandshake(outcome.result.handshakeStatus)
                }
                SSLEngineResult.Status.BUFFER_UNDERFLOW -> {
                    plaintextInput.take(maxBytes)?.let { return it }
                    val remaining = deadline.remainingMillis() ?: return null
                    val incoming = underlying.recv(RECEIVE_CHUNK_BYTES, remaining) ?: return null
                    if (incoming.isEmpty()) {
                        // FIN no meio de um registro é diferente de FIN limpo:
                        // o primeiro é truncamento, e dizer qual é dos dois é o
                        // que permite diagnosticar depois.
                        if (encryptedInput.size != 0) {
                            throw CarPlayUsbException.Protocol(
                                "o transporte terminou dentro de um registro TLS",
                            )
                        }
                        throw CarPlayUsbException.Protocol(
                            "o transporte terminou sem close_notify",
                        )
                    }
                    encryptedInput.append(incoming)
                    noProgress = 0
                    continue
                }
                SSLEngineResult.Status.CLOSED -> {
                    plaintextInput.take(maxBytes)?.let {
                        finishInbound()
                        return it
                    }
                    finishInbound()
                    return ByteArray(0)
                }
                SSLEngineResult.Status.BUFFER_OVERFLOW ->
                    error("unwrap trata overflow internamente")
            }
            plaintextInput.take(maxBytes)?.let { return it }
        }
    }

    /** `true` só quando ainda falta processar entrada TLS. */
    private fun progressPostHandshake(initialStatus: SSLEngineResult.HandshakeStatus): Boolean {
        var status = initialStatus
        var steps = 0
        while (true) {
            if (++steps > MAXIMUM_CONTROL_STEPS) {
                throw CarPlayUsbException.Protocol(
                    "o processamento pós-handshake TLS não convergiu",
                )
            }
            when {
                status == SSLEngineResult.HandshakeStatus.NEED_TASK -> status = runDelegatedTasks()
                status == SSLEngineResult.HandshakeStatus.NEED_WRAP -> {
                    val outcome = synchronized(writeLock) {
                        wrap(ByteBuffer.allocate(0)).also { sendEncrypted(it.bytes) }
                    }
                    if (outcome.result.status == SSLEngineResult.Status.CLOSED) {
                        throw CarPlayUsbException.Protocol(
                            "fluxo TLS de saída fechou no processamento pós-handshake",
                        )
                    }
                    if (outcome.result.bytesConsumed() == 0 && outcome.bytes.isEmpty() &&
                        outcome.result.handshakeStatus == SSLEngineResult.HandshakeStatus.NEED_WRAP
                    ) {
                        throw CarPlayUsbException.Protocol(
                            "o wrap pós-handshake TLS não progrediu",
                        )
                    }
                    status = outcome.result.handshakeStatus
                }
                isNeedUnwrap(status) -> return true
                isHandshakeComplete(status) -> return false
                else -> throw CarPlayUsbException.Protocol(
                    "estado pós-handshake TLS não suportado ${status.name}",
                )
            }
        }
    }

    private fun runDelegatedTasks(): SSLEngineResult.HandshakeStatus = synchronized(engineLock) {
        while (true) {
            val task = engine.delegatedTask ?: break
            task.run()
        }
        engine.handshakeStatus
    }

    private fun wrap(source: ByteBuffer): EngineOutcome {
        var capacity =
            synchronized(engineLock) { engine.session.packetBufferSize }.coerceAtLeast(1)
        while (true) {
            if (capacity > MAXIMUM_TLS_BUFFER_BYTES) {
                throw CarPlayUsbException.Protocol(
                    "o buffer de pacote TLS passou do limite defensivo",
                )
            }
            val output = ByteBuffer.allocate(capacity)
            val result = synchronized(engineLock) { engine.wrap(source, output) }
            if (result.status == SSLEngineResult.Status.BUFFER_OVERFLOW) {
                if (result.bytesConsumed() != 0 || result.bytesProduced() != 0) {
                    throw CarPlayUsbException.Protocol("overflow de wrap TLS consumiu dados")
                }
                capacity = grow(capacity)
                continue
            }
            if (result.status == SSLEngineResult.Status.BUFFER_UNDERFLOW) {
                throw CarPlayUsbException.Protocol("o wrap TLS reportou underflow de buffer")
            }
            output.flip()
            return EngineOutcome(result, ByteArray(output.remaining()).also(output::get))
        }
    }

    private fun unwrap(): EngineOutcome {
        var capacity =
            synchronized(engineLock) { engine.session.applicationBufferSize }.coerceAtLeast(1)
        while (true) {
            if (capacity > MAXIMUM_TLS_BUFFER_BYTES) {
                throw CarPlayUsbException.Protocol(
                    "o buffer de aplicação TLS passou do limite defensivo",
                )
            }
            val input = encryptedInput.asByteBuffer()
            val output = ByteBuffer.allocate(capacity)
            val result = synchronized(engineLock) { engine.unwrap(input, output) }
            if (result.status == SSLEngineResult.Status.BUFFER_OVERFLOW) {
                if (result.bytesConsumed() != 0 || result.bytesProduced() != 0) {
                    throw CarPlayUsbException.Protocol("overflow de unwrap TLS consumiu dados")
                }
                capacity = grow(capacity)
                continue
            }
            encryptedInput.discard(result.bytesConsumed())
            output.flip()
            return EngineOutcome(result, ByteArray(output.remaining()).also(output::get))
        }
    }

    private fun sendEncrypted(bytes: ByteArray) {
        if (bytes.isNotEmpty()) underlying.send(bytes)
    }

    private fun finishInbound() {
        synchronized(stateLock) { inboundEnded = true }
        close()
    }

    private fun checkWritable() = synchronized(stateLock) {
        failure?.let { throw it }
        if (closed) throw CarPlayUsbException.DeviceUnavailable("o canal TLS está fechado")
    }

    private fun checkProgress(outcome: EngineOutcome, previous: Int): Int {
        if (outcome.result.bytesConsumed() != 0 || outcome.bytes.isNotEmpty()) return 0
        if (previous + 1 >= MAXIMUM_NO_PROGRESS_STEPS) {
            throw CarPlayUsbException.Protocol("o engine TLS não progrediu")
        }
        return previous + 1
    }

    /** Gruda a falha e fecha o transporte uma única vez. */
    private fun fail(error: Exception): CarPlayUsbException {
        val mapped = when (error) {
            is CarPlayUsbException -> error
            else -> CarPlayUsbException.Protocol(
                "o canal TLS falhou (${error.javaClass.simpleName})",
            )
        }
        val shouldClose = synchronized(stateLock) {
            if (failure == null) failure = mapped
            if (closed) {
                false
            } else {
                closed = true
                true
            }
        }
        if (shouldClose) {
            try {
                underlying.close()
            } catch (_: Exception) {
                // Preserva a falha original.
            }
        }
        return synchronized(stateLock) { failure ?: mapped }
    }

    private fun grow(capacity: Int): Int {
        if (capacity >= MAXIMUM_TLS_BUFFER_BYTES) return MAXIMUM_TLS_BUFFER_BYTES + 1
        return minOf(MAXIMUM_TLS_BUFFER_BYTES, capacity * 2)
    }

    private data class EngineOutcome(
        val result: SSLEngineResult,
        val bytes: ByteArray,
    )

    private class Deadline(timeoutMillis: Long) {
        private val startNanos = System.nanoTime()
        private val timeoutNanos =
            minOf(timeoutMillis, Long.MAX_VALUE / NANOS_PER_MILLISECOND) * NANOS_PER_MILLISECOND

        fun remainingMillis(): Long? {
            val remaining = timeoutNanos - (System.nanoTime() - startNanos)
            if (remaining <= 0) return null
            return (remaining - 1) / NANOS_PER_MILLISECOND + 1
        }

        fun requireRemainingMillis(): Long = remainingMillis()
            ?: throw CarPlayUsbException.TimedOut("handshake TLS expirou")
    }

    /** Fila de bytes com teto, para o buffer não crescer sem limite. */
    private class ByteQueue {
        private var bytes = ByteArray(0)
        private var offset = 0

        val size: Int get() = bytes.size - offset

        fun append(value: ByteArray) {
            if (value.isEmpty()) return
            if (size > MAXIMUM_TLS_BUFFER_BYTES - value.size) {
                throw CarPlayUsbException.Protocol(
                    "os dados TLS acumulados passaram do limite defensivo",
                )
            }
            val combined = ByteArray(size + value.size)
            bytes.copyInto(combined, 0, offset)
            value.copyInto(combined, size)
            bytes = combined
            offset = 0
        }

        fun asByteBuffer(): ByteBuffer = ByteBuffer.wrap(bytes, offset, size).slice()

        fun discard(count: Int) {
            require(count in 0..size) { "descarte inválido na fila TLS" }
            offset += count
            if (offset == bytes.size) {
                bytes = ByteArray(0)
                offset = 0
            }
        }

        fun take(maxBytes: Int): ByteArray? {
            if (size == 0) return null
            val count = minOf(maxBytes, size)
            return bytes.copyOfRange(offset, offset + count).also { discard(count) }
        }
    }

    companion object {
        private val ALLOWED_PROTOCOLS = arrayOf("TLSv1.3", "TLSv1.2")
        private const val RECEIVE_CHUNK_BYTES = 16 * 1024
        private const val MAXIMUM_TLS_BUFFER_BYTES = 1024 * 1024
        private const val MAXIMUM_CONTROL_STEPS = 32
        private const val MAXIMUM_NO_PROGRESS_STEPS = 8
        private const val MAXIMUM_CLOSE_WRAP_STEPS = 4
        private const val NANOS_PER_MILLISECOND = 1_000_000L

        /**
         * Cria e **conclui o handshake**, assumindo a posse de [underlying].
         *
         * Se qualquer coisa falhar, [underlying] é fechado antes de propagar — um
         * fluxo TCP do USBMUX aberto e esquecido prende a porta de origem e a
         * próxima tentativa falha sem explicação.
         */
        @JvmStatic
        @Throws(CarPlayUsbException::class, GeneralSecurityException::class)
        fun open(
            underlying: BlockingDuplexByteStream,
            pairRecord: LockdownPairRecord,
            handshakeTimeoutMillis: Long = 5_000,
        ): TlsDuplexChannel {
            require(handshakeTimeoutMillis > 0) { "handshakeTimeoutMillis tem de ser positivo" }
            try {
                val engine = LockdownTlsEngineFactory.create(pairRecord)
                val supported = engine.supportedProtocols.toSet()
                val enabled = ALLOWED_PROTOCOLS.filter(supported::contains).toTypedArray()
                if (enabled.isEmpty()) {
                    throw CarPlayUsbException.Protocol(
                        "o engine TLS não suporta TLSv1.2 nem TLSv1.3",
                    )
                }
                engine.enabledProtocols = enabled
                return TlsDuplexChannel(underlying, engine).also {
                    it.performHandshake(handshakeTimeoutMillis)
                }
            } catch (error: Exception) {
                try {
                    underlying.close()
                } catch (_: Exception) {
                    // Preserva a falha do handshake.
                }
                throw error
            }
        }

        private fun isHandshakeComplete(status: SSLEngineResult.HandshakeStatus): Boolean =
            status == SSLEngineResult.HandshakeStatus.FINISHED ||
                status == SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING

        /**
         * `NEED_UNWRAP_AGAIN` existe no TLS 1.3 e **não** está em toda versão do
         * enum, daí a comparação por nome — tirar isso quebra o 1.3 em runtimes
         * mais antigos, de forma silenciosa.
         */
        private fun isNeedUnwrap(status: SSLEngineResult.HandshakeStatus): Boolean =
            status == SSLEngineResult.HandshakeStatus.NEED_UNWRAP ||
                status.name == "NEED_UNWRAP_AGAIN"
    }
}
