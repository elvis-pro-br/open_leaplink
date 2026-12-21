package com.leaplink.app.transport.usb.carplay

import com.leaplink.app.diagnostics.OalLog
import java.io.Closeable
import java.util.ArrayDeque

/**
 * Host do **USBMUX v2** sobre um pipe bulk de iPhone já reivindicado.
 *
 * O USBMUX é um multiplexador tipo-TCP: sobre **um** par de endpoints bulk ele
 * carrega várias conexões lógicas, cada uma com porta de origem e destino, SYN,
 * ACK, FIN e RST próprios. É por ele que o lockdown (porta [LOCKDOWN_PORT])
 * trafega — e é o primeiro degrau do CarPlay com fio depois do bring-up USB.
 *
 * O escopo aqui é estreito de propósito: **enquadramento USBMUX e conexões TCP
 * de saída**. Esta classe não parseia lockdown, nem iAP2, nem TLS, nem NCM, nem
 * AirPlay, nem mídia. Cada um desses é uma fase própria em
 * `docs/PORTING-CARPLAY.md`.
 *
 * ## Três armadilhas que o código acima precisa conhecer
 *
 * 1. **A resposta de versão é igual ao pedido.** O iPhone responde com o mesmo
 *    pacote `proto=0, length=20, version=2`. O protocolo 1 **não** é uma
 *    "resposta de versão" distinta; esperar por ele descarta a resposta válida e
 *    estoura o timeout.
 * 2. **Pode haver quadro velho na fila.** Quando o processo do app é
 *    substituído, o Android pode deixar payloads TCP já recebidos no endpoint
 *    bulk. Eles são da instância anterior e não podem ser confundidos com a
 *    resposta do handshake novo — daí o descarte limitado a
 *    [MAX_STALE_HANDSHAKE_FRAMES].
 * 3. **Na recepção, só o campo de comprimento é confiável.** As respostas do
 *    iPhone **não** trazem o magic [MUX_MAGIC] no quarto campo do header. Validar
 *    por magic na entrada rejeitaria tráfego legítimo.
 *
 * Todas as chamadas podem bloquear e têm de rodar fora da thread principal.
 *
 * Portado do xcertplay, onde se chama `Iap2UsbMuxHost`
 * (`transport/Iap2UsbMuxHost.kt`, GPL-3.0). Renomeado porque não há iAP2 aqui.
 * O log por quadro recebido, ilimitado no upstream, foi **limitado** a
 * [MAX_RX_FRAME_REPORTS]: no LeapLink o `OalLog` vai para o arquivo que sobe na
 * telemetria, e uma linha por quadro encheria o pacote de telemetria sem agregar
 * depois dos primeiros.
 */
class UsbMuxHost private constructor(
    private val pipe: UsbMuxBytePipe,
    private val readTimeoutMillis: Long,
    private val onDiagnostic: (String) -> Unit,
) : Closeable {

    private val stateLock = Any()
    private val writeLock = Any()
    private val connections = mutableMapOf<Int, UsbMuxTcpStream>()
    private var closed = false
    private var failure: CarPlayUsbException? = null
    private var nextMuxSequence = 0
    private var nextMuxAcknowledgement = 0
    private var nextSourcePort = FIRST_SOURCE_PORT
    private var rxFrameReports = 0
    private lateinit var readerThread: Thread
    private val receiveFrames = UsbMuxFrameBuffer { line ->
        OalLog.w(TAG, line)
        runCatching { onDiagnostic(line) }
    }

    /** Abre um fluxo TCP para o serviço do iPhone em [destinationPort]. */
    fun connect(
        destinationPort: Int = LOCKDOWN_PORT,
        timeoutMillis: Long = CONNECT_TIMEOUT_MILLIS,
    ): UsbMuxTcpStream {
        require(destinationPort in 1..0xFFFF) { "destinationPort tem de ser porta TCP válida" }
        require(timeoutMillis > 0) { "timeoutMillis tem de ser positivo" }

        val connection = synchronized(stateLock) {
            checkOpenLocked()
            val sourcePort = allocateSourcePortLocked()
            UsbMuxTcpStream(this, sourcePort, destinationPort).also {
                connections[sourcePort] = it
            }
        }
        try {
            connection.beginConnect()
            if (!connection.awaitConnected(timeoutMillis)) {
                connection.abort()
                throw CarPlayUsbException.TimedOut(
                    "conexão TCP USBMUX para a porta $destinationPort expirou",
                )
            }
            return connection
        } catch (error: CarPlayUsbException) {
            removeConnection(connection)
            throw error
        }
    }

    override fun close() {
        val activeConnections = synchronized(stateLock) {
            if (closed) return
            closed = true
            connections.values.toList().also { connections.clear() }
        }
        activeConnections.forEach(UsbMuxTcpStream::closeFromHost)
        pipe.close()
        if (::readerThread.isInitialized && Thread.currentThread() !== readerThread) {
            try {
                readerThread.join(readTimeoutMillis + CLOSE_JOIN_MARGIN_MILLIS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private val tcpTraceLines = java.util.concurrent.atomic.AtomicInteger()

    /**
     * Uma linha por segmento TCP do USBMUX, nos dois sentidos, até [MAX_TCP_TRACE_LINES]
     * (29/10/2026): portas, flags, seq/ack e tamanho do payload, nunca o conteúdo. Na falha
     * do cabo da 0.4.1h só se via o SYN-ACK; com isto dá para ver se o ACK e o primeiro
     * pedido do lockdown saíram e o que o iPhone respondeu.
     */
    private fun tcpTrace(direction: String, sourcePort: Int, destinationPort: Int, flags: Int,
                         sequence: Int, acknowledgement: Int, payloadBytes: Int) {
        val n = tcpTraceLines.incrementAndGet()
        if (n > MAX_TCP_TRACE_LINES) return
        OalLog.i(TAG, "usbmux tcp $direction#$n $sourcePort→$destinationPort flags=0x${flags.toString(16)} " +
            "seq=${sequence.toUInt()} ack=${acknowledgement.toUInt()} payload=$payloadBytes" +
            if (n == MAX_TCP_TRACE_LINES) " (parando o detalhe por segmento)" else "")
    }

    internal fun sendTcp(
        sourcePort: Int,
        destinationPort: Int,
        sequence: Int,
        acknowledgement: Int,
        flags: Int,
        payload: ByteArray,
    ) {
        tcpTrace("TX", sourcePort, destinationPort, flags, sequence, acknowledgement, payload.size)
        if (payload.size > TX_LOG_PAYLOAD_THRESHOLD) {
            OalLog.i(
                TAG,
                "usbmux TX source=$sourcePort destination=$destinationPort " +
                    "bytes=${payload.size} seq=$sequence ack=$acknowledgement",
            )
        }
        val tcp = ByteArray(TCP_HEADER_BYTES + payload.size)
        putU16(tcp, 0, sourcePort)
        putU16(tcp, 2, destinationPort)
        putU32(tcp, 4, sequence)
        putU32(tcp, 8, acknowledgement)
        tcp[12] = (TCP_HEADER_BYTES / 4 shl 4).toByte()
        tcp[13] = flags.toByte()
        putU16(tcp, 14, TCP_WINDOW_FIELD)
        payload.copyInto(tcp, TCP_HEADER_BYTES)
        sendFrame(PROTOCOL_TCP, tcp)
    }

    internal fun removeConnection(connection: UsbMuxTcpStream) {
        synchronized(stateLock) {
            if (connections[connection.sourcePort] === connection) {
                connections.remove(connection.sourcePort)
            }
        }
    }

    /** Handshake de versão, SETUP, e partida da thread leitora. */
    private fun begin() {
        val version = ByteArray(VERSION_MESSAGE_BYTES)
        putU32(version, 0, PROTOCOL_VERSION)
        putU32(version, 4, VERSION_MESSAGE_BYTES)
        putU32(version, 8, USBMUX_VERSION)
        pipe.write(version, HANDSHAKE_TIMEOUT_MILLIS.toInt())

        // Armadilha 1 do KDoc: a resposta é o MESMO pacote proto=0/len=20/ver=2.
        val deadline = System.nanoTime() + HANDSHAKE_TIMEOUT_MILLIS * NANOS_PER_MILLISECOND
        var staleFrames = 0
        var reply: UsbMuxFrame
        while (true) {
            val remainingNanos = deadline - System.nanoTime()
            if (remainingNanos <= 0) {
                throw CarPlayUsbException.TimedOut("timeout esperando a resposta de versão do USBMUX")
            }
            val remainingMillis =
                (remainingNanos + NANOS_PER_MILLISECOND - 1) / NANOS_PER_MILLISECOND
            reply = takeFrame(remainingMillis)
                ?: throw CarPlayUsbException.TimedOut(
                    "timeout esperando a resposta de versão do USBMUX",
                )
            if (reply.protocol == PROTOCOL_VERSION &&
                reply.length == VERSION_MESSAGE_BYTES &&
                reply.word8 == USBMUX_VERSION
            ) {
                break
            }
            // Armadilha 2 do KDoc: quadro TCP velho da instância anterior.
            if (reply.protocol != PROTOCOL_TCP || ++staleFrames > MAX_STALE_HANDSHAKE_FRAMES) {
                throw CarPlayUsbException.Protocol(
                    "resposta de versão USBMUX inválida: proto=${reply.protocol} " +
                        "length=${reply.length} version=${reply.word8}",
                )
            }
            OalLog.i(TAG, "descartando quadro TCP velho antes da resposta de versão")
        }
        OalLog.i(TAG, "usbmux version accepted: ${reply.word8}")
        // O padding opcional é tratado pelo desenquadrador incremental; um
        // quadro seguinte fragmentado ou colado é preservado, não descartado.
        sendFrame(PROTOCOL_SETUP, byteArrayOf(SETUP_VALUE.toByte()))
        readerThread = Thread(::readerLoop, "carplay-usbmux-reader").apply {
            isDaemon = true
            start()
        }
    }

    /** Um quadro completo, mantendo parciais no buffer entre leituras. */
    private fun takeFrame(timeoutMillis: Long): UsbMuxFrame? {
        val deadline = System.nanoTime() + timeoutMillis * NANOS_PER_MILLISECOND
        while (true) {
            synchronized(stateLock) {
                if (closed) throw CarPlayUsbException.DeviceUnavailable("o host USBMUX está fechado")
                receiveFrames.takeFrame()?.let { frame ->
                    // Armadilha 3 do KDoc: na entrada só o comprimento é
                    // confiável — as respostas não trazem o magic.
                    if (rxFrameReports < MAX_RX_FRAME_REPORTS) {
                        rxFrameReports++
                        OalLog.i(
                            TAG,
                            "usbmux rx proto=${frame.protocol} length=${frame.length} " +
                                "word8=0x${frame.word8.toUInt().toString(16)}",
                        )
                        if (rxFrameReports == MAX_RX_FRAME_REPORTS) {
                            OalLog.i(
                                TAG,
                                "usbmux rx: parando o detalhe por quadro depois de " +
                                    "$MAX_RX_FRAME_REPORTS (o resto seguiria para a telemetria)",
                            )
                        }
                    }
                    nextMuxAcknowledgement = frame.sequence
                    return frame
                }
            }
            val remainingNanos = deadline - System.nanoTime()
            if (remainingNanos <= 0) return null
            val remainingMillis =
                (remainingNanos + NANOS_PER_MILLISECOND - 1) / NANOS_PER_MILLISECOND
            val bytes = pipe.read(remainingMillis) ?: continue
            synchronized(stateLock) {
                receiveFrames.append(bytes)
            }
        }
    }

    private fun sendFrame(protocol: Int, payload: ByteArray) = synchronized(writeLock) {
        val sequenceAndAcknowledgement = synchronized(stateLock) {
            checkOpenLocked()
            nextMuxSequence to nextMuxAcknowledgement
        }
        val frame = ByteArray(MUX_HEADER_BYTES + payload.size)
        putU32(frame, 0, protocol)
        putU32(frame, 4, frame.size)
        putU32(frame, 8, MUX_MAGIC)
        putU16(frame, 12, sequenceAndAcknowledgement.first)
        putU16(frame, 14, sequenceAndAcknowledgement.second)
        payload.copyInto(frame, MUX_HEADER_BYTES)
        try {
            pipe.write(frame, WRITE_TIMEOUT_MILLIS)
        } catch (error: CarPlayUsbException) {
            fail(error)
            throw error
        }
        synchronized(stateLock) {
            nextMuxSequence = (nextMuxSequence + 1) and 0xFFFF
        }
    }

    private fun readerLoop() {
        try {
            while (true) {
                synchronized(stateLock) {
                    if (closed) return
                }
                val frame = takeFrame(readTimeoutMillis) ?: continue
                if (frame.protocol == PROTOCOL_TCP) dispatchTcp(frame.payload)
            }
        } catch (error: CarPlayUsbException) {
            fail(error)
        } catch (error: RuntimeException) {
            fail(CarPlayUsbException.DeviceUnavailable("a leitora do USBMUX falhou", error))
        }
    }

    private fun dispatchTcp(frame: ByteArray) {
        val length = frame.size
        if (length < TCP_HEADER_BYTES) {
            throw CarPlayUsbException.Protocol("quadro TCP USBMUX menor que o próprio header")
        }
        val tcpHeaderBytes = ((frame[12].toInt() ushr 4) and 0x0F) * 4
        if (tcpHeaderBytes < TCP_HEADER_BYTES || tcpHeaderBytes > length) {
            throw CarPlayUsbException.Protocol("comprimento de header TCP USBMUX inválido")
        }
        val destinationPort = readU16(frame, 2)
        tcpTrace("RX", readU16(frame, 0), destinationPort, frame[13].toInt() and 0xFF,
            readU32(frame, 4), readU32(frame, 8), length - tcpHeaderBytes)
        if (length == tcpHeaderBytes) {
            OalLog.i(
                TAG,
                "usbmux TCP control destination=$destinationPort " +
                    "flags=${frame[13].toInt() and 0xFF} ack=${readU32(frame, 8)} " +
                    "window=${readU16(frame, 14)}",
            )
        }
        val connection = synchronized(stateLock) { connections[destinationPort] } ?: return
        connection.onPacket(
            flags = frame[13].toInt() and 0xFF,
            sequence = readU32(frame, 4),
            payload = frame.copyOfRange(tcpHeaderBytes, length),
        )
    }

    /** Falha terminal: gruda a causa, fecha tudo e derruba as conexões. */
    private fun fail(error: CarPlayUsbException) {
        val activeConnections = synchronized(stateLock) {
            if (closed) return
            failure = failure ?: error
            closed = true
            connections.values.toList().also { connections.clear() }
        }
        activeConnections.forEach { it.closeFromHost(error) }
        pipe.close()
    }

    private fun allocateSourcePortLocked(): Int {
        repeat(0xFFFF) {
            val candidate = nextSourcePort
            nextSourcePort = if (candidate == 0xFFFF) FIRST_SOURCE_PORT else candidate + 1
            if (candidate !in connections) return candidate
        }
        throw CarPlayUsbException.DeviceUnavailable("o USBMUX não tem porta de origem livre")
    }

    private fun checkOpenLocked() {
        failure?.let { throw it }
        if (closed) throw CarPlayUsbException.DeviceUnavailable("o host USBMUX está fechado")
    }

    companion object {
        /** Porta do `lockdownd` do iOS — o primeiro serviço que o CarPlay usa. */
        const val LOCKDOWN_PORT = 62078

        private const val TAG = "UsbMuxHost"

        private const val PROTOCOL_VERSION = 0
        private const val PROTOCOL_SETUP = 2
        private const val PROTOCOL_TCP = 6
        private const val USBMUX_VERSION = 2
        private const val SETUP_VALUE = 0x07
        private const val MUX_MAGIC = 0xFEEDFACE.toInt()
        private const val VERSION_MESSAGE_BYTES = 20
        private const val NANOS_PER_MILLISECOND = 1_000_000L
        private const val MUX_HEADER_BYTES = 16
        private const val TCP_HEADER_BYTES = 20
        private const val TCP_WINDOW_FIELD = 512
        private const val FIRST_SOURCE_PORT = 1
        private const val HANDSHAKE_TIMEOUT_MILLIS = 60_000L
        private const val MAX_STALE_HANDSHAKE_FRAMES = 32
        private const val CONNECT_TIMEOUT_MILLIS = 5_000L
        private const val WRITE_TIMEOUT_MILLIS = 2_000
        private const val CLOSE_JOIN_MARGIN_MILLIS = 100L

        /** Só payload acima disto vira linha de log na transmissão. */
        private const val TX_LOG_PAYLOAD_THRESHOLD = 512

        /**
         * Quantos quadros recebidos ganham linha detalhada.
         *
         * Decisão do LeapLink, não do upstream: ver o KDoc da classe.
         */
        private const val MAX_RX_FRAME_REPORTS = 64
        private const val MAX_TCP_TRACE_LINES = 200

        /** Faz o handshake do USBMUX v2 e começa a ler. */
        fun open(
            pipe: UsbMuxBytePipe,
            readTimeoutMillis: Long = 1_000,
            onDiagnostic: (String) -> Unit = {},
        ): UsbMuxHost {
            require(readTimeoutMillis > 0) { "readTimeoutMillis tem de ser positivo" }
            return UsbMuxHost(pipe, readTimeoutMillis, onDiagnostic).also {
                try {
                    it.begin()
                } catch (error: Throwable) {
                    it.close()
                    throw error
                }
            }
        }

        private fun putU16(target: ByteArray, offset: Int, value: Int) {
            target[offset] = (value ushr 8).toByte()
            target[offset + 1] = value.toByte()
        }

        private fun putU32(target: ByteArray, offset: Int, value: Int) {
            target[offset] = (value ushr 24).toByte()
            target[offset + 1] = (value ushr 16).toByte()
            target[offset + 2] = (value ushr 8).toByte()
            target[offset + 3] = value.toByte()
        }

        private fun readU16(source: ByteArray, offset: Int): Int =
            ((source[offset].toInt() and 0xFF) shl 8) or (source[offset + 1].toInt() and 0xFF)

        private fun readU32(source: ByteArray, offset: Int): Int =
            ((source[offset].toInt() and 0xFF) shl 24) or
                ((source[offset + 1].toInt() and 0xFF) shl 16) or
                ((source[offset + 2].toInt() and 0xFF) shl 8) or
                (source[offset + 3].toInt() and 0xFF)
    }
}

/**
 * Um fluxo TCP bloqueante carregado pelo [UsbMuxHost].
 *
 * Implementa o handshake TCP mínimo sobre o multiplexador: SYN, SYN+ACK, ACK,
 * dados com ACK, FIN e RST. Não é um TCP completo e não precisa ser — não há
 * retransmissão nem janela de verdade, porque o transporte por baixo é USB bulk,
 * que já é confiável e ordenado.
 *
 * O RST do outro lado é tratado como **falha de transporte**, não como
 * fechamento normal: quem levou reset precisa saber que levou.
 *
 * Portado do xcertplay, onde se chama `Iap2UsbMuxTcpConnection` (GPL-3.0).
 */
class UsbMuxTcpStream internal constructor(
    private val host: UsbMuxHost,
    internal val sourcePort: Int,
    private val destinationPort: Int,
) : BlockingDuplexByteStream {

    private val stateLock = Object()
    private val writeLock = Any()
    private val received = ArrayDeque<ByteArray>()
    private var nextSequence = 0
    private var nextAcknowledgement = 0
    private var connected = false
    private var closed = false
    private var failure: CarPlayUsbException? = null

    /** Envia [data] como fluxo ordenado, partido em payloads de até 16 KiB. */
    override fun send(data: ByteArray) {
        synchronized(stateLock) { checkConnectedLocked() }
        var offset = 0
        while (offset < data.size) {
            val count = minOf(MAX_SEND_PAYLOAD_BYTES, data.size - offset)
            val chunk = data.copyOfRange(offset, offset + count)
            synchronized(writeLock) {
                val sequenceAndAck = synchronized(stateLock) {
                    checkConnectedLocked()
                    nextSequence to nextAcknowledgement
                }
                host.sendTcp(
                    sourcePort,
                    destinationPort,
                    sequenceAndAck.first,
                    sequenceAndAck.second,
                    TCP_ACK,
                    chunk,
                )
                synchronized(stateLock) { nextSequence += count }
            }
            offset += count
        }
    }

    /**
     * Recebe até [maxBytes].
     *
     * `null` só em timeout; array vazio depois de FIN ou fechamento local. Um RST
     * do outro lado vira falha de transporte. Ver [BlockingDuplexByteStream].
     */
    override fun recv(maxBytes: Int, timeoutMillis: Long): ByteArray? {
        require(maxBytes > 0) { "maxBytes tem de ser positivo" }
        require(timeoutMillis > 0) { "timeoutMillis tem de ser positivo" }
        val deadline = System.nanoTime() + timeoutMillis * NANOS_PER_MILLISECOND
        synchronized(stateLock) {
            while (received.isEmpty() && !closed) {
                val remainingNanos = deadline - System.nanoTime()
                if (remainingNanos <= 0) return null
                try {
                    stateLock.wait(
                        remainingNanos / NANOS_PER_MILLISECOND,
                        (remainingNanos % NANOS_PER_MILLISECOND).toInt(),
                    )
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw CarPlayUsbException.DeviceUnavailable(
                        "interrompido esperando dados TCP do USBMUX",
                    )
                }
            }
            failure?.let { throw it }
            if (received.isEmpty()) return ByteArray(0)
            val packet = received.removeFirst()
            return if (packet.size <= maxBytes) {
                packet
            } else {
                received.addFirst(packet.copyOfRange(maxBytes, packet.size))
                packet.copyOf(maxBytes)
            }
        }
    }

    override fun close() {
        val shouldSendFin = synchronized(stateLock) {
            if (closed) return
            closed = true
            stateLock.notifyAll()
            connected
        }
        if (shouldSendFin) {
            try {
                synchronized(writeLock) {
                    val sequenceAndAck =
                        synchronized(stateLock) { nextSequence to nextAcknowledgement }
                    host.sendTcp(
                        sourcePort,
                        destinationPort,
                        sequenceAndAck.first,
                        sequenceAndAck.second,
                        TCP_FIN or TCP_ACK,
                        ByteArray(0),
                    )
                }
            } catch (_: CarPlayUsbException) {
                // O host pode já ter fechado o pipe USB; o estado fechado é final.
            }
        }
        host.removeConnection(this)
    }

    internal fun beginConnect() {
        sendControl(TCP_SYN)
    }

    internal fun awaitConnected(timeoutMillis: Long): Boolean {
        val deadline = System.nanoTime() + timeoutMillis * NANOS_PER_MILLISECOND
        synchronized(stateLock) {
            while (!connected && !closed) {
                val remainingNanos = deadline - System.nanoTime()
                if (remainingNanos <= 0) return false
                try {
                    stateLock.wait(
                        remainingNanos / NANOS_PER_MILLISECOND,
                        (remainingNanos % NANOS_PER_MILLISECOND).toInt(),
                    )
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw CarPlayUsbException.DeviceUnavailable(
                        "interrompido conectando o TCP do USBMUX",
                    )
                }
            }
            failure?.let { throw it }
            return connected && !closed
        }
    }

    internal fun abort() {
        val shouldSendReset = synchronized(stateLock) {
            if (closed) return
            closed = true
            stateLock.notifyAll()
            true
        }
        if (shouldSendReset) {
            try {
                sendControl(TCP_RST or TCP_ACK)
            } catch (_: CarPlayUsbException) {
                // Um reset que falha não torna a conexão local usável de novo.
            }
        }
        host.removeConnection(this)
    }

    internal fun closeFromHost(error: CarPlayUsbException? = null) = synchronized(stateLock) {
        if (closed) return@synchronized
        failure = error ?: failure
        closed = true
        stateLock.notifyAll()
    }

    internal fun onPacket(flags: Int, sequence: Int, payload: ByteArray) {
        if ((flags and TCP_RST) != 0) {
            synchronized(stateLock) {
                failure = CarPlayUsbException.DeviceUnavailable(
                    "a conexão TCP do USBMUX foi resetada pelo outro lado",
                )
                closed = true
                stateLock.notifyAll()
            }
            host.removeConnection(this)
            return
        }
        if ((flags and TCP_SYN) != 0 && (flags and TCP_ACK) != 0) {
            synchronized(stateLock) {
                if (closed) return
                nextSequence += 1
                nextAcknowledgement = sequence + 1
            }
            sendControl(TCP_ACK)
            synchronized(stateLock) {
                if (!closed) {
                    connected = true
                    stateLock.notifyAll()
                }
            }
            return
        }
        if (payload.isNotEmpty()) {
            synchronized(stateLock) {
                if (closed) return
                nextAcknowledgement += payload.size
                received.addLast(payload)
                stateLock.notifyAll()
            }
            sendControl(TCP_ACK)
        }
        if ((flags and TCP_FIN) != 0) {
            synchronized(stateLock) {
                if (closed) return
                nextAcknowledgement += 1
            }
            sendControl(TCP_ACK)
            synchronized(stateLock) {
                closed = true
                stateLock.notifyAll()
            }
            host.removeConnection(this)
        }
    }

    private fun sendControl(flags: Int) = synchronized(writeLock) {
        val sequenceAndAck = synchronized(stateLock) { nextSequence to nextAcknowledgement }
        host.sendTcp(
            sourcePort,
            destinationPort,
            sequenceAndAck.first,
            sequenceAndAck.second,
            flags,
            ByteArray(0),
        )
    }

    private fun checkConnectedLocked() {
        failure?.let { throw it }
        if (!connected || closed) {
            throw CarPlayUsbException.DeviceUnavailable("a conexão TCP do USBMUX não está aberta")
        }
    }

    private companion object {
        const val TCP_FIN = 0x01
        const val TCP_SYN = 0x02
        const val TCP_RST = 0x04
        const val TCP_ACK = 0x10
        const val MAX_SEND_PAYLOAD_BYTES = 16 * 1024
        const val NANOS_PER_MILLISECOND = 1_000_000L
    }
}
