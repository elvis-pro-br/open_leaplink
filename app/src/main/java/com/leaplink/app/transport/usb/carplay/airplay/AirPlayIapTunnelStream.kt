// Portado do núcleo shared do DiPlay/xcertplay (GPL-3.0).
// Origem: airplay/AirPlayIapTunnelStream.kt; ver docs/PORTING-CARPLAY.md.
package com.leaplink.app.transport.usb.carplay.airplay

import com.leaplink.app.transport.usb.carplay.BlockingDuplexByteStream
import java.io.IOException
import java.util.ArrayDeque

/**
 * O fluxo 130 como um canal de ida e volta, para o iAP2 do CarPlay sem fio.
 *
 * O que vem do iPhone chega pelo [IapTunnel] (porta própria, cifrada); o que a
 * central manda volta pelo canal de eventos do AirPlay, como `iAPSendMessage`. É
 * por aqui que o controle iAP2 continua depois que o Bluetooth sai de cena.
 */
internal class AirPlayIapTunnelStream(
    private val tunnel: IapTunnel,
    private val sendIap: (ByteArray, Long) -> Boolean,
    private val onDiagnostic: (String) -> Unit,
    /** O túnel quebrou: como no upstream, a sessão AirPlay inteira acaba. */
    private val onFailed: (Throwable) -> Unit,
) : BlockingDuplexByteStream {
    private val lock = Object()
    private val pending = ArrayDeque<ByteArray>()
    private var pendingBytes = 0
    private var closed = false
    private var terminalFailure: Throwable? = null

    fun listen(): Int = tunnel.listen(
        object : IapTunnel.Listener {
            override fun onOpen(remoteAddress: String?) = onDiagnostic("airplay iAP tunnel connected (duplex)")

            override fun onIap(bytes: ByteArray) = offer(bytes)

            override fun onClosed(cause: Throwable?) {
                onDiagnostic("airplay iAP tunnel ended reason=${cause?.javaClass?.simpleName ?: "peer EOF"}")
                val failure = cause ?: IOException("túnel iAP encerrado")
                if (markFailed(failure)) onFailed(failure)
            }
        },
    )

    override fun send(data: ByteArray) {
        synchronized(lock) {
            throwTerminalFailureLocked()
            if (closed) throw IOException("túnel iAP fechado")
        }
        if (!tunnel.awaitPeerConnection(PEER_CONNECT_TIMEOUT_MILLIS)) {
            throw IOException("o iPhone não conectou no túnel iAP")
        }
        synchronized(lock) {
            throwTerminalFailureLocked()
            if (closed) throw IOException("túnel iAP fechado")
        }
        if (!sendIap(data, EVENT_READY_TIMEOUT_MILLIS)) {
            throw IOException("o canal de eventos do AirPlay recusou a mensagem iAP")
        }
    }

    override fun recv(maxBytes: Int, timeoutMillis: Long): ByteArray? {
        require(maxBytes > 0) { "maxBytes tem de ser positivo" }
        require(timeoutMillis >= 0) { "timeoutMillis não pode ser negativo" }
        val deadlineNanos = System.nanoTime() + timeoutMillis * NANOS_PER_MILLISECOND
        synchronized(lock) {
            while (true) {
                takePendingLocked(maxBytes)?.let { return it }
                throwTerminalFailureLocked()
                if (closed) return EMPTY
                val remainingNanos = deadlineNanos - System.nanoTime()
                if (remainingNanos <= 0) return null
                try {
                    lock.wait(
                        remainingNanos / NANOS_PER_MILLISECOND,
                        (remainingNanos % NANOS_PER_MILLISECOND).toInt(),
                    )
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return null
                }
            }
        }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            lock.notifyAll()
        }
        tunnel.close()
    }

    private fun offer(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        synchronized(lock) {
            if (closed || terminalFailure != null) return
            if (pendingBytes + bytes.size > MAX_PENDING_BYTES) {
                terminalFailure = IOException("túnel iAP passou do limite de dados pendentes")
                lock.notifyAll()
                tunnel.close()
                return
            }
            pending.addLast(bytes.copyOf())
            pendingBytes += bytes.size
            lock.notifyAll()
        }
    }

    private fun markFailed(cause: Throwable): Boolean = synchronized(lock) {
        if (closed || terminalFailure != null) return false
        terminalFailure = cause
        lock.notifyAll()
        true
    }

    private fun throwTerminalFailureLocked() {
        val failure = terminalFailure ?: return
        throw IOException("túnel iAP falhou: ${failure.javaClass.simpleName}", failure)
    }

    private fun takePendingLocked(maxBytes: Int): ByteArray? {
        val chunk = pending.pollFirst() ?: return null
        pendingBytes -= chunk.size
        if (chunk.size <= maxBytes) return chunk
        val head = chunk.copyOf(maxBytes)
        val tail = chunk.copyOfRange(maxBytes, chunk.size)
        pending.addFirst(tail)
        pendingBytes += tail.size
        return head
    }

    private companion object {
        const val MAX_PENDING_BYTES = 1_048_576
        const val PEER_CONNECT_TIMEOUT_MILLIS = 15_000L
        const val EVENT_READY_TIMEOUT_MILLIS = 10_000L
        const val NANOS_PER_MILLISECOND = 1_000_000L
        val EMPTY = ByteArray(0)
    }
}
