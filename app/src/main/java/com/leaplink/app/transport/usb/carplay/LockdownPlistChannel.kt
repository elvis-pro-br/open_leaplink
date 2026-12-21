package com.leaplink.app.transport.usb.carplay

import java.io.Closeable

/**
 * Enquadramento das mensagens de lockdown sobre um fluxo TCP do USBMUX.
 *
 * Um quadro é **quatro bytes big-endian de comprimento** seguidos do XML plist
 * em UTF-8. Esta classe só enquadra e desenquadra: não emparelha, não abre
 * sessão nem serviço, não negocia TLS. Quem faz isso é [LockdownPairingClient].
 *
 * ## O detalhe do [detach]
 *
 * Depois que o lockdown aceita `StartSession`, o **mesmo** fluxo TCP passa a
 * falar TLS. Então o canal precisa sair da frente sem fechar o fluxo por baixo —
 * é isso que [detach] faz: fecha o canal permanentemente e **transfere a posse**
 * do fluxo para quem chamou. Fechar o canal aí em vez de destacar derrubaria a
 * conexão que o TLS ia usar, e o sintoma seria "o iPhone recusa a sessão".
 *
 * O destaque é serializado depois de qualquer requisição em andamento e vale
 * exatamente uma vez.
 *
 * Chamadas podem bloquear e têm de rodar fora da thread principal.
 *
 * Portado do xcertplay (`transport/LockdownPlistChannel.kt`, GPL-3.0); o codec
 * XML saiu para [LockdownPlistCodec] para poder ser testado sozinho.
 */
class LockdownPlistChannel(
    private val connection: BlockingDuplexByteStream,
    private val maximumMessageBytes: Int = DEFAULT_MAXIMUM_MESSAGE_BYTES,
    private val defaultTimeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
) : Closeable {

    private val stateLock = Any()
    private val ioLock = Any()
    private var closed = false
    private var detached = false

    init {
        require(maximumMessageBytes in 1..ABSOLUTE_MAXIMUM_MESSAGE_BYTES) {
            "maximumMessageBytes tem de estar entre 1 e $ABSOLUTE_MAXIMUM_MESSAGE_BYTES"
        }
        require(defaultTimeoutMillis in 1..MAXIMUM_TIMEOUT_MILLIS) {
            "defaultTimeoutMillis tem de estar entre 1 e $MAXIMUM_TIMEOUT_MILLIS"
        }
    }

    /** Manda um dicionário raiz como plist com prefixo de comprimento. */
    fun send(message: LockdownPlistValue.Dictionary) = synchronized(ioLock) {
        checkOpen()
        sendLocked(message)
    }

    /** Recebe um dicionário raiz, consumindo exatamente um quadro. */
    fun receive(timeoutMillis: Long = defaultTimeoutMillis): LockdownPlistValue.Dictionary =
        synchronized(ioLock) {
            checkOpen()
            receiveLocked(timeoutMillis)
        }

    /** Manda e recebe a resposta correspondente, sem outra requisição no meio. */
    fun request(
        message: LockdownPlistValue.Dictionary,
        timeoutMillis: Long = defaultTimeoutMillis,
    ): LockdownPlistValue.Dictionary = synchronized(ioLock) {
        validateTimeout(timeoutMillis)
        checkOpen()
        sendLocked(message)
        receiveLocked(timeoutMillis)
    }

    /**
     * Fecha o canal **sem** fechar o fluxo, e entrega a posse dele.
     *
     * Ver "o detalhe do detach" no KDoc da classe. Vale uma vez; depois, toda
     * operação do canal falha como fechada e [close] não toca no fluxo.
     */
    fun detach(): BlockingDuplexByteStream = synchronized(ioLock) {
        synchronized(stateLock) {
            if (closed) {
                val state = if (detached) "já destacado" else "fechado"
                throw CarPlayUsbException.DeviceUnavailable("o canal de lockdown está $state")
            }
            detached = true
            closed = true
            connection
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
        if (shouldClose && !detached) connection.close()
    }

    private fun sendLocked(message: LockdownPlistValue.Dictionary) {
        val xml = LockdownPlistCodec.encodeToBytes(message)
        if (xml.isEmpty() || xml.size > maximumMessageBytes) {
            throw CarPlayUsbException.Protocol(
                "mensagem de lockdown com ${xml.size} bytes, fora de 1..$maximumMessageBytes",
            )
        }
        val frame = ByteArray(LENGTH_BYTES + xml.size)
        putU32(frame, 0, xml.size.toLong())
        xml.copyInto(frame, LENGTH_BYTES)
        connection.send(frame)
    }

    private fun receiveLocked(timeoutMillis: Long): LockdownPlistValue.Dictionary {
        validateTimeout(timeoutMillis)
        val deadlineNanos = System.nanoTime() + timeoutMillis * NANOS_PER_MILLISECOND
        val header = readFully(LENGTH_BYTES, deadlineNanos)
        val length = readU32(header, 0)
        if (length !in 1..maximumMessageBytes.toLong()) {
            throw CarPlayUsbException.Protocol(
                "comprimento de mensagem de lockdown inválido: $length (máximo $maximumMessageBytes)",
            )
        }
        return LockdownPlistCodec.decode(readFully(length.toInt(), deadlineNanos))
    }

    /**
     * Lê exatamente [byteCount] bytes, respeitando o prazo.
     *
     * A distinção dos dois retornos de `recv` é tudo aqui: `null` é timeout e
     * vira [CarPlayUsbException.TimedOut]; array **vazio** é FIN, e no meio de
     * um quadro isso é erro de protocolo, não timeout — o outro lado encerrou
     * com a mensagem partida.
     */
    private fun readFully(byteCount: Int, deadlineNanos: Long): ByteArray {
        val result = ByteArray(byteCount)
        var offset = 0
        while (offset < result.size) {
            val remainingNanos = deadlineNanos - System.nanoTime()
            if (remainingNanos <= 0) {
                throw CarPlayUsbException.TimedOut("timeout lendo um quadro de lockdown")
            }
            val timeoutMillis =
                maxOf(1L, (remainingNanos + NANOS_PER_MILLISECOND - 1) / NANOS_PER_MILLISECOND)
            val chunk = connection.recv(result.size - offset, timeoutMillis)
                ?: throw CarPlayUsbException.TimedOut("timeout lendo um quadro de lockdown")
            if (chunk.isEmpty()) {
                throw CarPlayUsbException.Protocol(
                    "o fluxo TCP do USBMUX terminou dentro de um quadro de lockdown",
                )
            }
            chunk.copyInto(result, offset)
            offset += chunk.size
        }
        return result
    }

    private fun checkOpen() {
        synchronized(stateLock) {
            if (closed) {
                throw CarPlayUsbException.DeviceUnavailable("o canal de lockdown está fechado")
            }
        }
    }

    private fun validateTimeout(timeoutMillis: Long) {
        require(timeoutMillis in 1..MAXIMUM_TIMEOUT_MILLIS) {
            "timeoutMillis tem de estar entre 1 e $MAXIMUM_TIMEOUT_MILLIS"
        }
    }

    companion object {
        private const val LENGTH_BYTES = 4
        const val DEFAULT_MAXIMUM_MESSAGE_BYTES = 1 * 1024 * 1024
        const val ABSOLUTE_MAXIMUM_MESSAGE_BYTES = 4 * 1024 * 1024
        const val DEFAULT_TIMEOUT_MILLIS = 5_000L
        const val MAXIMUM_TIMEOUT_MILLIS = 5 * 60_000L
        private const val NANOS_PER_MILLISECOND = 1_000_000L

        private fun putU32(target: ByteArray, offset: Int, value: Long) {
            target[offset] = (value ushr 24).toByte()
            target[offset + 1] = (value ushr 16).toByte()
            target[offset + 2] = (value ushr 8).toByte()
            target[offset + 3] = value.toByte()
        }

        private fun readU32(source: ByteArray, offset: Int): Long =
            ((source[offset].toLong() and 0xFF) shl 24) or
                ((source[offset + 1].toLong() and 0xFF) shl 16) or
                ((source[offset + 2].toLong() and 0xFF) shl 8) or
                (source[offset + 3].toLong() and 0xFF)
    }
}
