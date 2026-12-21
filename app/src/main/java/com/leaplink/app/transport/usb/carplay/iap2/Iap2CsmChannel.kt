package com.leaplink.app.transport.usb.carplay.iap2

import com.leaplink.app.transport.usb.carplay.BlockingDuplexByteStream

import java.io.IOException
import java.util.ArrayDeque
import kotlin.math.min

/**
 * Fachada CSM bloqueante sobre um [Iap2LinkChannel] que ela possui.
 *
 * Separa o enquadramento CSM das mensagens tipadas. Mandar exige a negociação
 * do link concluída, porque cada mensagem é partida no limite que o iPhone
 * anunciou para a sessão 10 — e esse limite só existe depois da negociação.
 * Um único leitor possui o desenquadrador (que tem estado); quem manda é
 * serializado, para os pedaços de duas mensagens nunca se intercalarem no fio.
 * Fechar este canal fecha o link e o fluxo de bytes que o link possui.
 *
 * Portado do xcertplay (`transport/Iap2CsmChannel.kt`, GPL-3.0).
 */
class Iap2CsmChannel private constructor(
    private val link: Iap2LinkChannel,
) : AutoCloseable {
    private val stateLock = Object()
    private val sendLock = Object()
    private val receiveLock = Object()
    private val framer = Iap2CsmFramer()
    private val receivedFrames = ArrayDeque<Iap2Frame>()
    private var receivedBytes = 0
    private var closed = false
    private var terminalFailure: Throwable? = null

    /** Verdadeiro depois de fechado ou de registrada uma falha terminal de transporte. */
    val isClosed: Boolean
        get() = synchronized(stateLock) {
            closed || terminalFailure != null || link.isClosed
        }

    /** Espera o link negociar uma sessão 10 em que se possa escrever. */
    fun awaitReady(timeoutMillis: Long): Boolean {
        requireTimeout(timeoutMillis)
        try {
            checkOpen()
        } catch (failure: Error) {
            fatal(failure)
        }
        return try {
            val ready = link.awaitReady(timeoutMillis)
            if (ready && link.peerMaxControlPayloadBytes() == null) {
                throw IOException("o link iAP2 ficou gravável sem o iPhone anunciar o limite de payload de controle")
            }
            ready
        } catch (failure: Throwable) {
            if (failure is Error) fatal(failure)
            failClosed(failure)
        }
    }

    /**
     * Enfileira uma mensagem CSM completa. Exige [awaitReady] bem-sucedido antes.
     *
     * Um `false` do link pode significar que um pedaço anterior desta mesma
     * mensagem já foi aceito. Continuar corromperia o enquadramento, então o
     * link é fechado e sai exceção — nunca um "mandou pela metade".
     */
    fun send(frame: Iap2Frame, timeoutMillis: Long = DEFAULT_SEND_TIMEOUT_MILLIS) {
        requireTimeout(timeoutMillis)
        synchronized(sendLock) {
            try {
                checkOpen()
            } catch (failure: Error) {
                fatal(failure)
            }
            val peerLimit = link.peerMaxControlPayloadBytes()
                ?: throw IllegalStateException("mandar CSM exige um awaitReady do iAP2 bem-sucedido")
            val chunks = Iap2CsmFramer.splitForLink(frame, peerLimit)
            val deadlineNanos = deadlineAfter(timeoutMillis)
            for (chunk in chunks) {
                val queued = try {
                    link.sendControlAwaitCapacity(chunk, remainingMillis(deadlineNanos))
                } catch (failure: Throwable) {
                    if (failure is Error) fatal(failure)
                    failClosed(failure)
                }
                if (!queued) {
                    failClosed(IOException("o iAP2 não conseguiu enfileirar a mensagem CSM inteira dentro do prazo"))
                }
            }
        }
    }

    /**
     * Devolve a próxima mensagem CSM completa; `null` no timeout ou fechamento
     * limpo, exceção na falha. Um payload de controle pode trazer várias
     * mensagens; as que sobram ficam numa fila limitada para as próximas chamadas.
     */
    fun recv(timeoutMillis: Long): Iap2Frame? {
        requireTimeout(timeoutMillis)
        synchronized(receiveLock) {
            takeReceived()?.let { return it }
            val deadlineNanos = deadlineAfter(timeoutMillis)
            while (true) {
                try {
                    checkOpen()
                } catch (failure: Error) {
                    fatal(failure)
                }
                val control = try {
                    link.recvControl(remainingMillis(deadlineNanos))
                } catch (failure: Throwable) {
                    if (failure is Error) fatal(failure)
                    failClosed(failure)
                } ?: return null

                val frames = try {
                    framer.offer(control)
                } catch (failure: Throwable) {
                    if (failure is Error) fatal(failure)
                    failClosed(IOException("payload de controle CSM inválido", failure))
                }
                for (frame in frames) enqueue(frame)
                takeReceived()?.let { return it }
                if (remainingMillis(deadlineNanos) == 0L) return null
            }
        }
    }

    /** Fecha o link iAP2 e o fluxo de bytes que ele possui. */
    override fun close() {
        val close = synchronized(stateLock) {
            if (closed) false else {
                closed = true
                true
            }
        }
        if (!close) return
        try {
            link.close()
        } catch (failure: Throwable) {
            if (failure is Error) {
                terminalize(failure)
                throw failure
            }
            throw terminalize(failure)
        }
    }

    private fun enqueue(frame: Iap2Frame) {
        val encodedBytes = frame.encodedFrame().size
        if (receivedFrames.size >= MAX_PENDING_FRAMES || encodedBytes > MAX_PENDING_FRAME_BYTES - receivedBytes) {
            failClosed(IOException("estourou o limite da fila de mensagens CSM recebidas"))
        }
        receivedFrames += frame
        receivedBytes += encodedBytes
    }

    private fun takeReceived(): Iap2Frame? {
        val frame = receivedFrames.pollFirst() ?: return null
        receivedBytes -= frame.encodedFrame().size
        return frame
    }

    private fun checkOpen() {
        synchronized(stateLock) {
            terminalFailure?.let { throw it }
            if (closed) throw IOException("canal CSM fechado")
        }
    }

    /** Registra o erro terminal, solta um leitor bloqueado e sempre lança esse erro. */
    private fun failClosed(failure: Throwable): Nothing {
        val terminal = terminalize(failure)
        try {
            close()
        } catch (closeFailure: Throwable) {
            if (closeFailure is Error) throw closeFailure
            if (closeFailure !== terminal) terminal.addSuppressed(closeFailure)
        }
        throw terminal
    }

    /** Fecha no melhor esforço antes de propagar o erro fatal original (da VM ou do transporte). */
    private fun fatal(error: Error): Nothing {
        terminalize(error)
        try {
            close()
        } catch (_: Throwable) {
            // O Error original é a falha que o chamador tem de ver.
        }
        throw error
    }

    private fun terminalize(failure: Throwable): Throwable {
        synchronized(stateLock) {
            val prior = terminalFailure
            if (prior == null) {
                terminalFailure = failure
                return failure
            }
            if (prior !== failure) prior.addSuppressed(failure)
            return prior
        }
    }

    private fun deadlineAfter(timeoutMillis: Long): Long {
        return System.nanoTime() + timeoutMillis * NANOS_PER_MILLISECOND
    }

    private fun remainingMillis(deadlineNanos: Long): Long {
        val remaining = deadlineNanos - System.nanoTime()
        if (remaining <= 0) return 0
        return min(MAX_TIMEOUT_MILLIS, (remaining + NANOS_PER_MILLISECOND - 1) / NANOS_PER_MILLISECOND)
    }

    private fun requireTimeout(timeoutMillis: Long) {
        require(timeoutMillis in 0..MAX_TIMEOUT_MILLIS) {
            "timeoutMillis must be in 0..$MAX_TIMEOUT_MILLIS"
        }
    }

    companion object {
        private const val MAX_PENDING_FRAMES = 64
        private const val MAX_PENDING_FRAME_BYTES = 1_048_576
        private const val NANOS_PER_MILLISECOND = 1_000_000L
        private const val MAX_TIMEOUT_MILLIS = 5 * 60 * 1_000L
        private const val DEFAULT_SEND_TIMEOUT_MILLIS = 5_000L

        /** Abre o link iAP2 sobre o fluxo do serviço carkit (CarPlay com fio). */
        fun open(
            underlying: BlockingDuplexByteStream,
            onArtwork: (Iap2ArtworkTransfer) -> Unit = {},
        ): Iap2CsmChannel =
            Iap2CsmChannel(Iap2LinkChannel.open(underlying, onArtwork))

        /** Abre o link iAP2 sobre um fluxo RFCOMM sem fio (fora da v1). */
        fun openWireless(
            underlying: BlockingDuplexByteStream,
            onArtwork: (Iap2ArtworkTransfer) -> Unit = {},
        ): Iap2CsmChannel =
            Iap2CsmChannel(Iap2LinkChannel.openWireless(underlying, onArtwork))

        /** Abre o link iAP2 sobre o túnel tipo 130 do AirPlay (fora da v1). */
        fun openTunnel(
            underlying: BlockingDuplexByteStream,
            onArtwork: (Iap2ArtworkTransfer) -> Unit = {},
        ): Iap2CsmChannel =
            Iap2CsmChannel(Iap2LinkChannel.openTunnel(underlying, onArtwork))
    }
}
