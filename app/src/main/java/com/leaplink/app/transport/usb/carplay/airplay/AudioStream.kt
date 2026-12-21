// Portado do núcleo shared do DiPlay/xcertplay (GPL-3.0).
// Origem: airplay/AudioStream.kt; ver docs/PORTING-CARPLAY.md.
package com.leaplink.app.transport.usb.carplay.airplay

import com.leaplink.app.diagnostics.OalLog
import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

enum class AudioCodecKind { AAC_LC, OPUS, LPCM, ALAC }

data class AudioFormat(
    val codec: AudioCodecKind,
    val sampleRate: Int,
    val channels: Int,
    val payloadType: Int,
    val audioType: String = "media",
    val rtpClockRate: Int = sampleRate,
    /** Amostras por pacote (`spf` do SETUP); só o ALAC usa, 0 = o padrão dele. */
    val framesPerPacket: Int = 0,
)

/**
 * Binds the RTP data and RTCP control UDP ports for one CarPlay audio stream.
 *
 * Wire layout follows LIVI `livi_audio_stream`: one RTP packet per datagram, a 12-byte header,
 * ciphertext, a 16-byte tag, then an 8-byte little-endian nonce. The header's last eight bytes
 * (timestamp + SSRC) are the AEAD associated data.
 */
class AudioStream(
    private val key: ByteArray,
    private val streamType: Int = -1,
    private val onDiagnostic: (String) -> Unit = {},
    private val queuedMusic: Boolean = false,
    /** A porta de controle do iPhone, do SETUP (`controlPort`): o destino do pedido de reenvio. */
    private val senderControlPort: Int? = null,
    /** Sem fio, música: descarta o começo até firmar ([StartupStabilityGate]); é da sessão. */
    private val startGate: StartupStabilityGate? = null,
) : Closeable {
    interface Listener {
        fun onStarted(firstSample: Int) {}
        fun onAuthenticatedPacket(arrivalNanos: Long) {}

        /**
         * O payload já decifrado, sem o cabeçalho RTP, e o timestamp RTP do pacote.
         * Divergência do upstream (`onRtp` com cabeçalho + payload): ninguém aqui lê o
         * cabeçalho, e remontá-lo para depois cortá-lo eram duas cópias por pacote.
         */
        fun onPayload(payload: ByteArray, sample: Int) {}
        fun onFailure(error: Throwable) {}
    }

    private val closed = AtomicBoolean(false)
    private val receivedPackets = AtomicInteger()
    private val decryptedPackets = AtomicInteger()
    private val authenticationFailures = AtomicInteger()
    private var dataSocket: DatagramSocket? = null
    private var controlSocket: DatagramSocket? = null
    private var dataThread: Thread? = null
    private var controlThread: Thread? = null
    private var processingThread: Thread? = null
    private val inbox = if (queuedMusic) AudioDatagramInbox(
        maxAgeNanos = com.leaplink.app.audio.CarPlayWirelessAudioSettings.MAX_PENDING_MS * 1_000_000L,
    ) else null
    private var started = false
    private val reorder = if (queuedMusic) RtpAudioReorderBuffer(
        deliver = { packet ->
            deliverPayload(packet.payload, packet.sample, packet.arrivalNanos, requireNotNull(currentListener))
        },
        onMissing = ::requestRetransmit,
        onSkipped = ::conceal,
    ) else null
    private var currentListener: Listener? = null

    /**
     * Um quadro AAC de silêncio, aprendido do próprio iPhone: o fluxo de música
     * começa com quadros de 6 bytes (carro, 15/10). Preenche o tempo dos pacotes
     * perdidos em [conceal].
     */
    @Volatile private var silentFrame: ByteArray? = null
    private val concealedPackets = AtomicInteger()
    private val unconcealedPackets = AtomicInteger()

    // Pedido de reenvio (RTCP 0x55, como no AirPlay): experimento. Se o iPhone
    // responder (0x56), o pacote volta pela fila da música e a espera por um
    // pacote que falta cresce, para dar tempo à resposta.
    @Volatile private var controlSource: InetSocketAddress? = null
    @Volatile private var senderAddress: InetAddress? = null
    private val retransmitRequests = AtomicInteger()
    private val retransmitRequestedPackets = AtomicInteger()
    private val retransmitResponses = AtomicInteger()
    private val retransmitNoTarget = AtomicInteger()
    private val controlPackets = java.util.concurrent.ConcurrentHashMap<Int, AtomicInteger>()
    private var retransmitSequence = 0

    /**
     * Os últimos pedidos de reenvio, para dizer de um buraco que ficou sem resposta
     * onde ele caía no pedido original. No teste35 (carro, 17/10) todos os buracos
     * que sobraram tinham 7 pacotes de pedidos de ~36: falta saber se são os mais
     * velhos (o iPhone já não os guarda) ou outro trecho.
     */
    private class SentRequest(val first: Int, val count: Int, val atNanos: Long)
    private val recentRequests = ArrayDeque<SentRequest>()

    fun listen(listener: Listener, bindAddress: InetAddress = InetAddress.getByName("::")): Pair<Int, Int> {
        check(!closed.get()) { "Audio stream is closed" }
        val data = bindAnyPort(bindAddress)
        dataSocket = data
        // Keep short Wi-Fi bursts in the kernel while decrypting or scheduling pauses
        // the receive thread. The platform may cap this request; log the actual size.
        val originalBufferBytes = runCatching { data.receiveBufferSize }.getOrDefault(0)
        if (originalBufferBytes < AUDIO_RECEIVE_BUFFER_BYTES) {
            runCatching { data.receiveBufferSize = AUDIO_RECEIVE_BUFFER_BYTES }
        }
        onDiagnostic("Audio UDP receive buffer type=$streamType original=$originalBufferBytes requested=$AUDIO_RECEIVE_BUFFER_BYTES actual=${runCatching { data.receiveBufferSize }.getOrDefault(0)}")
        val control = try { bindAnyPort(bindAddress) } catch (error: Exception) { data.close(); throw error }
        controlSocket = control
        if (closed.get()) { data.close(); control.close(); throw java.io.IOException("Audio stream is closed") }
        currentListener = listener
        if (inbox != null) processingThread = Thread({ runQueuedMusic(listener) }, "airplay-music-decrypt").apply {
            isDaemon = true
            start()
        }
        dataThread = Thread({ runData(data, listener) }, "airplay-audio-rx").apply {
            isDaemon = true
            start()
        }
        controlThread = Thread({ runControl(control) }, "airplay-rtcp-rx").apply {
            isDaemon = true
            start()
        }
        return data.localPort to control.localPort
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        dataSocket?.close()
        controlSocket?.close()
        dataThread?.interrupt()
        controlThread?.interrupt()
        inbox?.close()
        processingThread?.interrupt()
    }

    private fun runData(socket: DatagramSocket, listener: Listener) {
        if (queuedMusic) setMusicPriority("udp")
        val stats = StreamReceiveStats("audio type=$streamType", onDiagnostic)
        val buffer = ByteArray(if (queuedMusic) MAX_UDP_DATAGRAM_BYTES else DATAGRAM_BYTES)
        try {
            while (!closed.get()) {
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    stats.reading()
                    socket.receive(packet)
                } catch (error: Exception) {
                    if (closed.get()) return else throw error
                }
                stats.received(
                    size = packet.length,
                    sequence = if (packet.length >= RTP_HEADER_LEN) {
                        ((buffer[2].toInt() and 0xff) shl 8) or (buffer[3].toInt() and 0xff)
                    } else null,
                    timestamp = if (packet.length >= RTP_HEADER_LEN) readU32Be(buffer, 4) else null,
                )
                val arrivalNanos = System.nanoTime()
                if (queuedMusic && senderAddress == null) senderAddress = packet.address
                if (inbox != null) inbox.offer(buffer.copyOf(packet.length), arrivalNanos)
                else processDatagram(buffer, packet.length, arrivalNanos, listener)
                stats.processed()
            }
        } catch (error: Exception) {
            if (!closed.get()) {
                failReceiver(error, listener)
            }
        } finally { stats.flush(ended = true) }
    }

    private fun processDatagram(buffer: ByteArray, length: Int, arrivalNanos: Long, listener: Listener) {
        if (closed.get()) return
        val packetNumber = receivedPackets.incrementAndGet()
        if (length < RTP_HEADER_LEN + TAIL_LEN) {
            if (packetNumber == 1) OalLog.w(TAG, "audio stream type=$streamType short packet bytes=$length")
            return
        }
        val aad = buffer.copyOfRange(4, RTP_HEADER_LEN)
        val sealedEnd = length - NONCE_LEN
        val sealed = buffer.copyOfRange(RTP_HEADER_LEN, sealedEnd)
        val nonce = ByteArray(12).also { buffer.copyInto(it, 4, sealedEnd, length) }
        val sample = readU32Be(buffer, 4)
        val payload = try { AirPlayCrypto.chachaOpen(key, nonce, sealed, aad) }
        catch (error: Exception) {
            if (authenticationFailures.incrementAndGet() == 1) OalLog.w(TAG,
                "audio stream type=$streamType first decrypt failure bytes=$length " +
                    "rtpHeader=${buffer.copyOf(RTP_HEADER_LEN).toHexString()}", error)
            return
        }
        if (payload.isEmpty()) return
        val count = decryptedPackets.incrementAndGet()
        if (count <= FIRST_PACKET_LOG_COUNT) OalLog.i(TAG,
            "audio stream type=$streamType packet=$count sample=$sample wireBytes=$length payloadBytes=${payload.size}")
        else if (count % PACKET_LOG_INTERVAL == 0) OalLog.i(TAG,
            "audio stream type=$streamType decrypted=$count authFailures=${authenticationFailures.get()}")
        if (queuedMusic && silentFrame == null && payload.size <= SILENT_FRAME_MAX_BYTES) silentFrame = payload
        val sequence = ((buffer[2].toInt() and 0xff) shl 8) or (buffer[3].toInt() and 0xff)
        // Antes do reordenador: o que vem antes de firmar não pede reenvio nem é tocado.
        // O primeiro pacote entregue começa o fluxo, e o player acumula o alvo dali.
        if (startGate != null && !startGate.admit(arrivalNanos, sequence)) return
        if (reorder != null) {
            reorder.offer(RtpAudioReorderBuffer.Packet(sequence, payload, sample, arrivalNanos))
        } else deliverPayload(payload, sample, arrivalNanos, listener)
    }

    /**
     * [count] pacotes perdidos antes de [next]: quadros de silêncio no lugar, para o
     * buffer e o decoder seguirem no tempo. Na saída do decoder eles viram o último
     * trecho bom sumindo ([com.leaplink.app.audio.PcmConcealer]).
     */
    private fun conceal(count: Int, next: RtpAudioReorderBuffer.Packet) {
        val frame = silentFrame
        val listener = currentListener
        if (frame == null || listener == null || count > MAX_CONCEALED_PACKETS || !started) {
            unconcealedPackets.addAndGet(count)
            return
        }
        for (i in count downTo 1) {
            if (closed.get()) return
            // A marca leva ao decoder a posição no buraco: ver PcmConcealer.
            com.leaplink.app.audio.AacConcealment.marked(count - i, count) {
                listener.onPayload(frame, next.sample - i * AAC_FRAME_SAMPLES)
            }
        }
        concealedPackets.addAndGet(count)
        describeUnanswered(count, next.sequence)
    }

    /** Uma linha por buraco sem resposta: o trecho que faltou dentro do pedido original. */
    private fun describeUnanswered(count: Int, nextSequence: Int) {
        val firstMissing = (nextSequence - count) and 0xffff
        val original = synchronized(recentRequests) {
            recentRequests.firstOrNull { ((firstMissing - it.first) and 0xffff) < it.count }
        } ?: run {
            onDiagnostic("Audio gap concealed type=$streamType count=$count seq=$firstMissing pedido=nenhum")
            return
        }
        val offset = (firstMissing - original.first) and 0xffff
        val where = when {
            offset == 0 && count >= original.count -> "todo"
            offset == 0 -> "inicio"
            offset + count >= original.count -> "fim"
            else -> "meio"
        }
        onDiagnostic("Audio gap concealed type=$streamType count=$count seq=$firstMissing " +
            "pedido=${original.first}+${original.count} posicao=$where offset=$offset " +
            "pedidoHaMs=${(System.nanoTime() - original.atNanos) / 1_000_000}")
    }

    private fun requestRetransmit(first: Int, count: Int) {
        val socket = controlSocket ?: return
        // O destino é a porta de controle que o iPhone deu no SETUP, no endereço de
        // onde vem a música. No carro (16/10 16:36) o iPhone nunca mandou nada à nossa
        // porta de controle: só pelo SETUP há para onde pedir.
        val target = controlSource ?: senderAddress?.let { address ->
            senderControlPort?.takeIf { it in 1..65535 }?.let { InetSocketAddress(address, it) }
        } ?: run { retransmitNoTarget.incrementAndGet(); return }
        val wanted = count.coerceAtMost(MAX_RETRANSMIT_PACKETS)
        val sequence = synchronized(this) { retransmitSequence = (retransmitSequence + 1) and 0xffff; retransmitSequence }
        val request = byteArrayOf(0x80.toByte(), 0xD5.toByte(),
            (sequence shr 8).toByte(), sequence.toByte(),
            (first shr 8).toByte(), first.toByte(),
            (wanted shr 8).toByte(), wanted.toByte())
        runCatching { socket.send(DatagramPacket(request, request.size, target)) }
            .onSuccess {
                if (retransmitRequests.incrementAndGet() == 1) onDiagnostic(
                    "Audio retransmit type=$streamType primeiro pedido first=$first count=$wanted " +
                        "destino=${if (controlSource != null) "origem_controle" else "setup"}:${target.port}")
                retransmitRequestedPackets.addAndGet(wanted)
                synchronized(recentRequests) {
                    recentRequests.addLast(SentRequest(first, wanted, System.nanoTime()))
                    while (recentRequests.size > MAX_REMEMBERED_REQUESTS) recentRequests.removeFirst()
                }
            }
    }

    private fun deliverPayload(payload: ByteArray, sample: Int, arrivalNanos: Long, listener: Listener) {
        if (closed.get()) return
        listener.onAuthenticatedPacket(arrivalNanos)
        if (!started) { started = true; listener.onStarted(sample) }
        if (!closed.get()) listener.onPayload(payload, sample)
    }

    private fun runQueuedMusic(listener: Listener) {
        setMusicPriority("decrypt")
        val queue = requireNotNull(inbox)
        var lastReportNanos = System.nanoTime()
        var maxProcessUs = 0L
        fun report() = onDiagnostic("Audio ingress type=$streamType queued=${queue.pendingPackets} " +
            "peak=${queue.peakPackets} overflowDropped=${queue.overflowDropped} staleDropped=${queue.staleDropped} " +
            "queueAgeMaxMs=${queue.maxDeliveredAgeMs} processMaxUs=$maxProcessUs " +
            "postReorderMissing=${reorder?.missingPackets} heldAhead=${reorder?.heldAheadPackets} " +
            "lateOrDuplicateDropped=${reorder?.lateOrDuplicate} late=${reorder?.latePackets ?: 0} duplicate=${reorder?.duplicatePackets ?: 0} authFailures=${authenticationFailures.get()} " +
            "concealed=${concealedPackets.get()} unconcealed=${unconcealedPackets.get()} " +
            "silentFrame=${silentFrame?.size ?: 0} retransmitRequests=${retransmitRequests.get()} " +
            "retransmitPackets=${retransmitRequestedPackets.get()} retransmitResponses=${retransmitResponses.get()} " +
            "retransmitRetryPackets=${reorder?.retriedPackets ?: 0} " +
            "retransmitNoTarget=${retransmitNoTarget.get()} " +
            "reorderWaitMs=${(reorder?.waitNanos ?: 0) / 1_000_000} " +
            "control=${controlPackets.entries.joinToString(",") { "0x%02x×%d".format(it.key, it.value.get()) }.ifEmpty { "-" }}")
        try {
            while (!closed.get()) {
                val packet = queue.take(if ((reorder?.pendingPackets ?: 0) > 0) 5 else 50)
                if (packet != null) {
                    val start = System.nanoTime()
                    processDatagram(packet.bytes, packet.bytes.size, packet.arrivalNanos, listener)
                    maxProcessUs = maxOf(maxProcessUs, (System.nanoTime() - start) / 1000)
                }
                reorder?.poll()
                val now = System.nanoTime()
                if (now - lastReportNanos >= 5_000_000_000L) {
                    report(); lastReportNanos = now; maxProcessUs = 0L
                }
            }
        } catch (_: InterruptedException) {
            if (!closed.get()) failReceiver(java.io.IOException("Music ingress worker interrupted"), listener)
        } catch (error: Exception) {
            if (!closed.get()) failReceiver(error, listener)
        } finally { runCatching { report() } }
    }

    private fun failReceiver(error: Exception, listener: Listener) {
        onDiagnostic("airplay audio receiver failed type=$streamType failureClass=${error.javaClass.simpleName} reason=${error.message?.take(160)}")
        OalLog.w(TAG, "audio receiver failure type=$streamType", error)
        close()
        runCatching { listener.onFailure(error) }
    }

    private fun setMusicPriority(stage: String) {
        val actual = runCatching {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
            android.os.Process.getThreadPriority(android.os.Process.myTid())
        }.getOrNull()
        onDiagnostic("Audio worker priority type=$streamType stage=$stage requested=${android.os.Process.THREAD_PRIORITY_AUDIO} actual=$actual")
    }

    /**
     * O que o iPhone manda à porta de controle. Até aqui era descartado; agora conta
     * os tipos (para saber o que o CarPlay usa), guarda de onde vem (o destino do
     * pedido de reenvio) e, na música sem fio, devolve à fila os pacotes reenviados.
     */
    private fun runControl(socket: DatagramSocket) {
        val buffer = ByteArray(DATAGRAM_BYTES)
        while (!closed.get()) {
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                socket.receive(packet)
            } catch (_: Exception) {
                if (closed.get()) return
                continue
            }
            if (packet.length < 2) continue
            val type = buffer[1].toInt() and 0x7f
            val seen = controlPackets.getOrPut(type) { AtomicInteger() }.incrementAndGet()
            if (seen == 1) onDiagnostic("Audio control type=$streamType primeiro pacote tipo=0x%02x bytes=%d".format(type, packet.length))
            if (!queuedMusic) continue
            if (controlSource == null) controlSource = packet.socketAddress as? InetSocketAddress
            if (type == RETRANSMIT_RESPONSE && packet.length > 4 + RTP_HEADER_LEN + TAIL_LEN) {
                if (retransmitResponses.incrementAndGet() == 1) {
                    // O iPhone reenvia: vale esperar mais por um pacote que falta.
                    reorder?.waitNanos = RETRANSMIT_WAIT_NANOS
                    reorder?.maxPackets = RETRANSMIT_MAX_HELD
                    reorder?.retryNanos = RETRANSMIT_RETRY_NANOS
                    reorder?.maxRetries = RETRANSMIT_MAX_RETRIES
                    onDiagnostic("Audio retransmit type=$streamType o iPhone respondeu; espera ${RETRANSMIT_WAIT_NANOS / 1_000_000} ms, " +
                        "pede de novo a cada ${RETRANSMIT_RETRY_NANOS / 1_000_000} ms até $RETRANSMIT_MAX_RETRIES vezes")
                }
                inbox?.offer(buffer.copyOfRange(4, packet.length), System.nanoTime())
            }
        }
    }

    private fun bindAnyPort(bindAddress: InetAddress): DatagramSocket {
        val socket = DatagramSocket(null)
        socket.reuseAddress = true
        try { socket.bind(InetSocketAddress(bindAddress, 0)) }
        catch (error: Exception) { socket.close(); throw error }
        return socket
    }

    private fun readU32Be(source: ByteArray, offset: Int): Int =
        ((source[offset].toInt() and 0xff) shl 24) or
            ((source[offset + 1].toInt() and 0xff) shl 16) or
            ((source[offset + 2].toInt() and 0xff) shl 8) or
            (source[offset + 3].toInt() and 0xff)

    private fun ByteArray.toHexString(): String =
        joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }

    private companion object {
        const val TAG = "xcertplay-usb"
        const val DATAGRAM_BYTES = 4_096
        const val MAX_UDP_DATAGRAM_BYTES = 65_535
        const val AUDIO_RECEIVE_BUFFER_BYTES = 512 * 1024
        const val RTP_HEADER_LEN = 12
        const val TAG_LEN = 16
        const val NONCE_LEN = 8
        const val TAIL_LEN = TAG_LEN + NONCE_LEN
        const val FIRST_PACKET_LOG_COUNT = 3
        const val SILENT_FRAME_MAX_BYTES = 8
        const val AAC_FRAME_SAMPLES = 1024
        /**
         * Além disso (~1,4 s) não é uma perda curta: o buffer reenche como antes. Com 32,
         * os buracos de 36 a 54 pacotes do carro (16/10 17:06) ficavam sem cobertura.
         */
        const val MAX_CONCEALED_PACKETS = 64
        const val MAX_RETRANSMIT_PACKETS = 64
        const val MAX_REMEMBERED_REQUESTS = 64
        const val RETRANSMIT_RESPONSE = 0x56
        /**
         * Quanto esperar o reenvio de um pacote que falta. Com 250 ms, 47 reenvios
         * chegaram tarde numa sessão (carro, 16/10 17:06). Com 400 ms e pedidos de novo,
         * ainda faltou 0,57% da música (teste33); o alvo de 1300 ms comporta 600.
         */
        const val RETRANSMIT_WAIT_NANOS = 600_000_000L
        /** Pacotes seguros à frente enquanto espera (~2 s): a rajada depois de uma pausa cabe. */
        const val RETRANSMIT_MAX_HELD = 96
        /**
         * Pedir de novo o que continua faltando. O primeiro pedido sai quando a rede
         * volta de uma pausa, e a busca de redes da central (a cada 10 s, teste32) ainda
         * pode levar o pedido ou a resposta. Com 130 ms, 414 dos 932 pacotes pedidos de
         * novo voltaram em dobro (teste33): a primeira resposta ainda vinha. Duas novas
         * tentativas, a 250 e a 500 ms, cabem nos 600 ms.
         */
        const val RETRANSMIT_RETRY_NANOS = 250_000_000L
        const val RETRANSMIT_MAX_RETRIES = 2
        const val PACKET_LOG_INTERVAL = 100
    }
}

/** Um fluxo de áudio do CarPlay: o tipo de fluxo mais o `audioType`. Vários podem dividir o tipo 100. */
data class AudioStreamId(val type: Int, val audioType: String)

/** Maps the phone's negotiated audioFormat bits to a decode/render format. */
object AudioStreamCodec {
    /**
     * O formato que [bits] escolhe, ou `null` se nenhum bit conhecido estiver ligado.
     *
     * Divergência do upstream: ele caía em LPCM 44,1 kHz estéreo para qualquer coisa
     * que não reconhecesse. Tocar bytes de formato desconhecido como PCM é ruído no
     * alto-falante com sessão "saudável"; aqui o fluxo é recusado no SETUP. Com mais
     * de um bit de PCM ligado, vale o de maior taxa e mais canais.
     */
    fun fromFormatBits(bits: Long, payloadType: Int, audioType: String = "media"): AudioFormat? {
        val isAacLc = (bits and (AAC_LC_44K_STEREO or AAC_LC_48K_STEREO)) != 0L
        val isOpus = (bits and OPUS_MONO) != 0L
        val isAlac = (bits and (ALAC_44K_16_STEREO or ALAC_48K_16_STEREO)) != 0L
        val pcm = PCM_FORMAT.entries
            .filter { (bit, _) -> bits and bit != 0L }
            .maxWithOrNull(compareBy({ it.value.first }, { it.value.second }))
            ?.value
        return when {
            isOpus -> AudioFormat(AudioCodecKind.OPUS, 48_000, 1, payloadType, audioType,
                MicrophoneConfig.opusClockRate(bits))
            isAacLc -> AudioFormat(
                AudioCodecKind.AAC_LC,
                if ((bits and AAC_LC_48K_STEREO) != 0L) 48_000 else 44_100,
                2,
                payloadType,
                audioType,
            )
            isAlac -> AudioFormat(
                AudioCodecKind.ALAC,
                if ((bits and ALAC_48K_16_STEREO) != 0L) 48_000 else 44_100,
                2,
                payloadType,
                audioType,
            )
            pcm != null -> AudioFormat(AudioCodecKind.LPCM, pcm.first, pcm.second, payloadType, audioType)
            else -> null
        }
    }

    const val ALAC_44K_16_STEREO = 0x40000L
    const val ALAC_48K_16_STEREO = 0x100000L
    private const val AAC_LC_44K_STEREO = 0x400000L
    private const val AAC_LC_48K_STEREO = 0x800000L
    private const val OPUS_MONO = 0x10000000L or 0x20000000L or 0x40000000L

    private val PCM_FORMAT = mapOf(
        0x4L to (8_000 to 1),
        0x8L to (8_000 to 2),
        0x10L to (16_000 to 1),
        0x20L to (16_000 to 2),
        0x40L to (24_000 to 1),
        0x80L to (24_000 to 2),
        0x100L to (32_000 to 1),
        0x200L to (32_000 to 2),
        0x400L to (44_100 to 1),
        0x800L to (44_100 to 2),
        0x4000L to (48_000 to 1),
        0x8000L to (48_000 to 2),
    )
}
