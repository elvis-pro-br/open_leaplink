package com.leaplink.app.transport.usb.carplay.iap2

import com.leaplink.app.transport.usb.carplay.BlockingDuplexByteStream
import java.io.IOException
import java.util.ArrayDeque
import kotlin.math.min

/**
 * Fachada bloqueante de um link iAP2 sobre um fluxo de bytes fornecido.
 *
 * [open] sobe **uma** thread de trabalho, e só ela conduz o [Iap2LinkEngine] e
 * chama `send`/`recv` do [BlockingDuplexByteStream]. O motor de link tem estado
 * de janela, retransmissão e ACK; duas threads mexendo nele seria corrida certa.
 * Os chamadores podem, em paralelo, esperar o link ficar pronto, enfileirar
 * payloads da sessão 10, receber payloads da sessão 10 ou fechar. Esta classe
 * possui e fecha o [underlying].
 *
 * Não interpreta mensagem CSM, EA, mídia, UI nem lockdown — de propósito. A
 * exceção é a transferência de arquivo da capa do "tocando agora": a thread do
 * link responde ela mesma, para a resposta não ficar presa atrás de um leitor
 * de controle bloqueado (o iPhone espera essas respostas e para o resto se
 * elas atrasam).
 *
 * Portado do xcertplay (`transport/Iap2LinkChannel.kt`, GPL-3.0). Thread
 * renomeada para `leaplink-iap2-link`, para o registro dizer de quem é.
 */
class Iap2LinkChannel private constructor(
    private val underlying: BlockingDuplexByteStream,
    private val linkConfig: Iap2LinkConfig,
    private val initiateNegotiation: Boolean,
    private val onArtwork: (Iap2ArtworkTransfer) -> Unit,
) : AutoCloseable {
    private data class Command(val sessionId: Int, val payload: ByteArray)

    private val lock = Object()
    private val commands = ArrayDeque<Command>()
    private var commandBytes = 0
    private val controls = ArrayDeque<ByteArray>()
    private var controlBytes = 0
    private val fileTransfers = Iap2FileTransferReceiver()

    private var ready = false
    private var peerMaxControlPayloadBytes: Int? = null
    private var closing = false
    private var terminated = false
    private var terminalFailure: Throwable? = null
    private var streamCloseStarted = false

    /** Observe EOF/failure even while no CSM consumer is reading during hotspot startup. */
    val isClosed: Boolean get() = synchronized(lock) { closing || terminated || terminalFailure != null }

    private val worker = Thread(::runPump, "leaplink-iap2-link").apply {
        isDaemon = true
    }

    /** Espera a sessão 10 ficar gravável; `false` no timeout ou fechamento limpo, exceção na falha. */
    fun awaitReady(timeoutMillis: Long): Boolean {
        require(timeoutMillis >= 0) { "timeoutMillis não pode ser negativo" }
        synchronized(lock) {
            waitFor(timeoutMillis) { (ready && !terminated) || terminated }
            throwTerminalFailureLocked()
            return ready && !terminated
        }
    }

    /**
     * O maior payload da sessão 10 que o iPhone negociou, disponível depois de
     * [awaitReady] devolver `true`. Já exclui o cabeçalho iAP2 de nove bytes e o
     * byte de checksum do payload.
     */
    fun peerMaxControlPayloadBytes(): Int? = synchronized(lock) { peerMaxControlPayloadBytes }

    /**
     * Copia e enfileira um payload cru da sessão 10. `false` depois de fechado ou
     * com a fila de comandos cheia. Um payload acima do limite negociado só é
     * descoberto pela thread do link, no motor, e encerra o canal.
     */
    fun sendControl(bytes: ByteArray): Boolean {
        require(bytes.size <= Iap2LinkEngine.MAX_PAYLOAD_BYTES) {
            "payload de controle iAP2 passa de ${Iap2LinkEngine.MAX_PAYLOAD_BYTES} bytes"
        }
        val copy = bytes.copyOf()
        synchronized(lock) {
            if (terminated || closing) return false
            return enqueueCommandLocked(Iap2LinkEngine.CONTROL_SESSION_ID, copy)
        }
    }

    /**
     * Como [sendControl], mas espera haver espaço na fila. O CSM usa isto para
     * enfileirar todos os pedaços de uma mensagem sem que a contrapressão do link
     * vire uma mensagem CSM escrita pela metade.
     */
    internal fun sendControlAwaitCapacity(bytes: ByteArray, timeoutMillis: Long): Boolean {
        require(bytes.size <= Iap2LinkEngine.MAX_PAYLOAD_BYTES) {
            "payload de controle iAP2 passa de ${Iap2LinkEngine.MAX_PAYLOAD_BYTES} bytes"
        }
        require(timeoutMillis >= 0) { "timeoutMillis não pode ser negativo" }
        val copy = bytes.copyOf()
        synchronized(lock) {
            waitFor(timeoutMillis) {
                terminated || closing || hasCommandCapacityLocked(copy.size)
            }
            throwTerminalFailureLocked()
            if (terminated || closing) return false
            return enqueueCommandLocked(Iap2LinkEngine.CONTROL_SESSION_ID, copy)
        }
    }

    /** Próximo payload de controle; `null` no timeout ou fechamento limpo, exceção na falha. */
    fun recvControl(timeoutMillis: Long): ByteArray? {
        require(timeoutMillis >= 0) { "timeoutMillis não pode ser negativo" }
        synchronized(lock) {
            waitFor(timeoutMillis) { controls.isNotEmpty() || terminated }
            throwTerminalFailureLocked()
            if (controls.isEmpty()) return null
            val bytes = controls.removeFirst()
            controlBytes -= bytes.size
            return bytes
        }
    }

    /**
     * Marca o canal fechado, fecha o fluxo direto para soltar um `recv`
     * bloqueado e espera a thread por um tempo limitado. Falhas do fluxo ou da
     * thread são relançadas, inclusive [Error] — nunca descartadas em silêncio.
     */
    override fun close() {
        synchronized(lock) {
            if (!closing) {
                closing = true
                terminalLocked(null)
            }
        }

        var failure = closeUnderlyingOnce()
        if (failure != null) {
            synchronized(lock) {
                terminalFailure = combineFailures(terminalFailure, failure)
                lock.notifyAll()
            }
        }
        try {
            worker.join(CLOSE_JOIN_MILLIS)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            failure = combineFailures(failure, interrupted)
        }
        if (worker.isAlive) {
            failure = combineFailures(failure, IOException("a thread do link iAP2 não parou depois do close"))
        }
        synchronized(lock) {
            failure = combineFailures(failure, terminalFailure)
        }
        if (failure != null) throw failure
    }

    private fun runPump() {
        val engine = Iap2LinkEngine(linkConfig)
        try {
            engine.start(wiredInitiator = initiateNegotiation, nowMillis = nowMillis())
            while (!isClosing()) {
                drainCommands(engine)
                engine.advanceTime(nowMillis())
                flush(engine)
                if (!drainEvents(engine)) return
                if (isClosing()) return

                val next = engine.nextDeadlineMillis()
                val waitMillis = min(
                    RECEIVE_POLL_MILLIS,
                    next?.let { (it - nowMillis()).coerceAtLeast(0) } ?: RECEIVE_POLL_MILLIS,
                ).coerceAtLeast(MINIMUM_RECEIVE_POLL_MILLIS)
                val received = underlying.recv(RECEIVE_CHUNK_BYTES, waitMillis)
                if (isClosing()) return
                when {
                    received == null -> Unit
                    received.isEmpty() -> engine.feedEof()
                    else -> engine.feed(received, nowMillis())
                }
            }
            finish(null)
        } catch (failure: Throwable) {
            if (failure is Error) {
                finish(failure)
                throw failure
            }
            if (isClosing()) finish(null) else finish(failure)
        }
    }

    private fun drainCommands(engine: Iap2LinkEngine) {
        while (engine.writable()) {
            val command = synchronized(lock) {
                if (commands.isEmpty()) {
                    null
                } else {
                    commands.removeFirst().also {
                        commandBytes -= it.payload.size
                        lock.notifyAll()
                    }
                }
            } ?: return
            engine.sendSession(command.sessionId, command.payload, nowMillis())
            if (isClosing()) return
        }
    }

    private fun flush(engine: Iap2LinkEngine) {
        val bytes = engine.takeOutput()
        if (bytes.isNotEmpty()) underlying.send(bytes)
    }

    /** `false` quando um evento terminal do link foi visto. */
    private fun drainEvents(engine: Iap2LinkEngine): Boolean {
        while (true) {
            when (val event = engine.pollEvent() ?: return true) {
                is Iap2LinkEngine.Event.Writable -> synchronized(lock) {
                    if (event.value) {
                        // O motor só emite Writable depois de validar que isto é positivo.
                        peerMaxControlPayloadBytes = engine.peerSynchronization().maxLength - 10
                    }
                    ready = event.value && !terminated
                    lock.notifyAll()
                }

                is Iap2LinkEngine.Event.Control -> {
                    val overflow = synchronized(lock) {
                        if (controls.size >= MAX_PENDING_CONTROLS ||
                            event.bytes.size > MAX_PENDING_CONTROL_BYTES - controlBytes
                        ) {
                            true
                        } else {
                            controls += event.bytes
                            controlBytes += event.bytes.size
                            lock.notifyAll()
                            false
                        }
                    }
                    if (overflow) {
                        finish(IOException("estourou o limite da fila de controle recebido do iAP2"))
                        return false
                    }
                }

                is Iap2LinkEngine.Event.Session -> {
                    if (event.sessionId != Iap2LinkEngine.FILE_TRANSFER_SESSION_ID) continue
                    val outcome = fileTransfers.accept(event.bytes)
                    outcome.replies.forEach { reply ->
                        engine.sendSession(Iap2LinkEngine.FILE_TRANSFER_SESSION_ID, reply, nowMillis())
                    }
                    outcome.completed?.let { completed ->
                        try {
                            onArtwork(completed)
                        } catch (_: Exception) {
                            // Callback de UI/consumidor não pode derrubar o link de controle.
                        }
                    }
                }

                is Iap2LinkEngine.Event.Dead -> {
                    finish(IOException(event.reason ?: "o link iAP2 terminou"))
                    return false
                }
            }
        }
    }

    private fun finish(failure: Throwable?) {
        synchronized(lock) {
            finishLocked(failure)
        }
        closeUnderlyingOnce()?.let { closeFailure ->
            synchronized(lock) {
                terminalFailure = combineFailures(terminalFailure, closeFailure)
                lock.notifyAll()
            }
        }
    }

    private fun finishLocked(failure: Throwable?) {
        if (!terminated) terminalLocked(failure) else if (failure != null) {
            terminalFailure = combineFailures(terminalFailure, failure)
            lock.notifyAll()
        }
    }

    private fun terminalLocked(failure: Throwable?) {
        terminated = true
        ready = false
        commands.clear()
        commandBytes = 0
        controls.clear()
        controlBytes = 0
        fileTransfers.clear()
        terminalFailure = combineFailures(terminalFailure, failure)
        lock.notifyAll()
    }

    /** Exige o `lock` já tomado. */
    private fun throwTerminalFailureLocked() {
        terminalFailure?.let { throw it }
    }

    private fun isClosing(): Boolean = synchronized(lock) { closing || terminated }

    private fun closeUnderlyingOnce(): Throwable? {
        synchronized(lock) {
            if (streamCloseStarted) return null
            streamCloseStarted = true
        }
        return try {
            underlying.close()
            null
        } catch (failure: Throwable) {
            failure
        }
    }

    /** Exige o `lock` já tomado. */
    private fun hasCommandCapacityLocked(bytes: Int): Boolean =
        commands.size < MAX_PENDING_COMMANDS && bytes <= MAX_PENDING_COMMAND_BYTES - commandBytes

    /** Exige o `lock` já tomado. */
    private fun enqueueCommandLocked(sessionId: Int, bytes: ByteArray): Boolean {
        if (!hasCommandCapacityLocked(bytes.size)) return false
        commands += Command(sessionId, bytes)
        commandBytes += bytes.size
        lock.notifyAll()
        return true
    }

    /** Exige o `lock` já tomado. */
    private fun waitFor(timeoutMillis: Long, readyPredicate: () -> Boolean): Boolean {
        if (readyPredicate()) return true
        if (timeoutMillis == 0L) return false
        val budgetNanos = timeoutMillis.coerceAtMost(MAX_WAIT_MILLIS) * NANOS_PER_MILLISECOND
        val startedNanos = System.nanoTime()
        while (!readyPredicate()) {
            val elapsedNanos = System.nanoTime() - startedNanos
            if (elapsedNanos >= budgetNanos) return false
            val remainingNanos = budgetNanos - elapsedNanos
            try {
                lock.wait(
                    remainingNanos / NANOS_PER_MILLISECOND,
                    (remainingNanos % NANOS_PER_MILLISECOND).toInt(),
                )
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        return true
    }

    private fun combineFailures(first: Throwable?, second: Throwable?): Throwable? {
        if (first == null) return second
        if (second != null && second !== first) first.addSuppressed(second)
        return first
    }

    companion object {
        private const val RECEIVE_CHUNK_BYTES = 8_192
        private const val RECEIVE_POLL_MILLIS = 100L
        private const val MINIMUM_RECEIVE_POLL_MILLIS = 1L
        private const val CLOSE_JOIN_MILLIS = 1_000L
        private const val NANOS_PER_MILLISECOND = 1_000_000L
        private const val MAX_WAIT_MILLIS = Long.MAX_VALUE / NANOS_PER_MILLISECOND
        private const val MAX_PENDING_COMMANDS = 64
        private const val MAX_PENDING_COMMAND_BYTES = 1_048_576
        private const val MAX_PENDING_CONTROLS = 64
        private const val MAX_PENDING_CONTROL_BYTES = 1_048_576

        private val WIRED_LINK_CONFIG = Iap2LinkConfig(
            maxOutgoing = 4,
            controlSessionVersion = 2,
            zeroAcknowledgements = true,
        )
        private val WIRELESS_LINK_CONFIG = Iap2LinkConfig(
            maxOutgoing = 4,
            controlSessionVersion = 2,
        )

        /** Abre e já inicia um link iAP2 com fio, tomando posse do fluxo. */
        fun open(
            underlying: BlockingDuplexByteStream,
            onArtwork: (Iap2ArtworkTransfer) -> Unit = {},
        ): Iap2LinkChannel =
            Iap2LinkChannel(underlying, WIRED_LINK_CONFIG, initiateNegotiation = true, onArtwork)
                .also { it.worker.start() }

        /**
         * Abre um link RFCOMM sem fio (fora da v1). A referência manda o marcador
         * iAP2 mas deixa o iPhone iniciar a sincronização, e mantém os ACKs no
         * Bluetooth.
         */
        fun openWireless(
            underlying: BlockingDuplexByteStream,
            onArtwork: (Iap2ArtworkTransfer) -> Unit = {},
        ): Iap2LinkChannel =
            Iap2LinkChannel(underlying, WIRELESS_LINK_CONFIG, initiateNegotiation = false, onArtwork)
                .also { it.worker.start() }

        /**
         * Abre o link iAP2 levado pelo túnel tipo 130 do AirPlay (fora da v1). O
         * acessório inicia a sincronização, e o modo sem ACK é o mesmo do Wi-Fi.
         */
        fun openTunnel(
            underlying: BlockingDuplexByteStream,
            onArtwork: (Iap2ArtworkTransfer) -> Unit = {},
        ): Iap2LinkChannel =
            Iap2LinkChannel(underlying, WIRED_LINK_CONFIG, initiateNegotiation = true, onArtwork)
                .also { it.worker.start() }

        private fun nowMillis(): Long = System.nanoTime() / NANOS_PER_MILLISECOND
    }
}
