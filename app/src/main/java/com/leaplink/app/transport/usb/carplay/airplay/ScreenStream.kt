// Portado do núcleo shared do DiPlay/xcertplay (GPL-3.0).
// Origem: airplay/ScreenStream.kt; ver docs/PORTING-CARPLAY.md.
package com.leaplink.app.transport.usb.carplay.airplay

import com.leaplink.app.diagnostics.OalLog
import java.io.Closeable
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class VideoCodec { H264, H265 }

/**
 * Receives one CarPlay screen stream on a TCP data port.
 *
 * Each message is a 128-byte AirPlayScreenHeader followed by a body: a clear VideoConfig
 * (avcC/hvcC) or a ChaCha20-Poly1305 sealed VideoFrame. The key is the DataStream output key
 * and the per-frame nonce is an 8-byte little-endian counter.
 */
class ScreenStream(
    private val key: ByteArray,
    private val onDiagnostic: (String) -> Unit = {},
    private val bindAddress: InetAddress = InetAddress.getByName("::"),
    private val preferDisplayPriority: Boolean = false,
    /** Ajuste do socket aceito antes da primeira leitura (saúde do TCP, no LeapLink). */
    private val onAccepted: (Socket) -> Unit = {},
) : Closeable {
    interface Listener {
        fun onCodec(codec: VideoCodec) {}
        fun onConfig(codecData: ByteArray) {}
        fun onFrame(naluBytes: ByteArray) {}
        /**
         * A frame with the iPhone's frame time ([senderNanos], from the header) and when its body finished
         * arriving ([arrivalNanos], System.nanoTime). Listeners that do not pace frames ignore both.
         */
        fun onFrame(naluBytes: ByteArray, senderNanos: Long, arrivalNanos: Long) = onFrame(naluBytes)
        /**
         * O quadro em array do pool (item 7 de docs/CABO-GC-USB-20261028.md). Quem sobrescreve
         * fica com ele e chama [VideoPayload.release]; o padrão o copia para os ouvintes antigos.
         */
        fun onFrame(payload: VideoPayload, senderNanos: Long, arrivalNanos: Long) =
            onFrame(payload.detach(), senderNanos, arrivalNanos)
        fun onClosed(cause: Throwable?) {}
    }

    private val closed = AtomicBoolean(false)
    private val frameCounter = AtomicLong(0)
    private val firstFrameLogged = AtomicBoolean(false)
    /** Arrays dos quadros deste fluxo, devolvidos pela fila de vídeo ([VideoPayload.release]). */
    private val framePool = VideoFramePool()
    private var server: ServerSocket? = null
    private var socket: Socket? = null
    private var thread: Thread? = null
    @Volatile private var listener: Listener = object : Listener {}

    fun listen(listener: Listener): Int {
        this.listener = listener
        val bound = ServerSocket()
        bound.reuseAddress = true
        try { bound.bind(InetSocketAddress(bindAddress, 0)) }
        catch (error: Exception) { bound.close(); throw error }
        server = bound
        thread = Thread({ accept(bound) }, "airplay-screen").apply { isDaemon = true; start() }
        return bound.localPort
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        safeClose(socket)
        safeClose(server)
        thread?.interrupt()
    }

    private fun accept(bound: ServerSocket) {
        try {
            val accepted = bound.accept()
            socket = accepted
            runCatching { onAccepted(accepted) }
            run(accepted)
        } catch (error: Exception) {
            if (!closed.get()) listener.onClosed(error)
        }
    }

    private fun run(sock: Socket) {
        if (preferDisplayPriority) runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY) }
        var failure: Throwable? = null
        val stats = StreamReceiveStats("video", onDiagnostic)
        try {
            val input = sock.getInputStream()
            // Cabeçalho e corpo em buffers desta thread, reaproveitados a cada mensagem (28/10/2026):
            // o quadro só ganha array próprio já decifrado ([AirPlayCrypto.chachaOpenFrom]).
            val header = ByteArray(HEADER_LEN)
            var body = ByteArray(INITIAL_BODY_BYTES)
            while (!closed.get()) {
                stats.reading()
                if (!readInto(input, header, HEADER_LEN)) break
                val bodySize = readU32Le(header, 0)
                if (bodySize < 0 || bodySize > MAX_BODY) break
                if (body.size < bodySize) body = ByteArray(maxOf(bodySize, minOf(body.size * 2, MAX_BODY)))
                if (!readInto(input, body, bodySize)) break
                val arrivalNanos = System.nanoTime()
                stats.received(HEADER_LEN + bodySize)
                onMessage(header, body, bodySize, stats, arrivalNanos)
                stats.processed()
            }
        } catch (error: Exception) {
            failure = error
        } finally {
            stats.flush(ended = true)
            if (socket === sock) socket = null
            safeClose(sock)
            if (!closed.get()) listener.onClosed(failure)
        }
    }

    /** [body] é o buffer de recepção: só vale até esta chamada voltar; nada dele pode ser guardado. */
    private fun onMessage(header: ByteArray, body: ByteArray, bodySize: Int, stats: StreamReceiveStats, arrivalNanos: Long) {
        when (header[OPCODE_OFFSET].toInt() and 0xff) {
            OP_VIDEO_FRAME -> {
                val payload = if (bodySize >= ScreenCodec.TAG_SIZE) {
                    val start = System.nanoTime()
                    AirPlayCrypto.chachaOpenToPool(key, AirPlayCrypto.nonce64(frameCounter.get()), body, 0, bodySize,
                        header, framePool)
                        .also {
                            stats.decrypted(System.nanoTime() - start, bodySize)
                            frameCounter.incrementAndGet()
                        }
                } else {
                    VideoPayload.of(body.copyOf(bodySize))
                }
                if (firstFrameLogged.compareAndSet(false, true)) {
                    OalLog.i(
                        TAG,
                        // Só o start code e o cabeçalho do NAL: dizem o tipo, sem amostra de imagem.
                        "video first decrypted frame sealed=$bodySize plain=${payload.length} " +
                        "head=${payload.data.hexPrefix(6)} chacha=${AirPlayCrypto.chachaImplementation}",
                    )
                }
                ScreenCodec.lengthPrefixedToAnnexB(payload.data, payload.length)
                listener.onFrame(payload, ScreenCodec.senderNanos(header), arrivalNanos)
            }
            OP_VIDEO_CONFIG -> {
                val (codec, codecData) = ScreenCodec.detectConfig(body.copyOf(bodySize))
                OalLog.i(TAG, "video codec config codec=$codec body=$bodySize data=${codecData.size}")
                listener.onCodec(codec)
                listener.onConfig(codecData)
            }
        }
    }

    /** Lê exatamente [length] bytes no começo de [output]; `false` no fim do fluxo. */
    private fun readInto(input: InputStream, output: ByteArray, length: Int): Boolean {
        var offset = 0
        while (offset < length) {
            val read = input.read(output, offset, length - offset)
            if (read < 0) return false
            offset += read
        }
        return true
    }

    private companion object {
        const val TAG = "xcertplay-usb"
        const val HEADER_LEN = 128
        const val OPCODE_OFFSET = 4
        const val OP_VIDEO_FRAME = 0
        const val OP_VIDEO_CONFIG = 1
        const val MAX_BODY = 8 * 1024 * 1024
        /** Cresce até o maior quadro visto (quadro-chave) e fica. */
        const val INITIAL_BODY_BYTES = 256 * 1024
    }
}

private fun ByteArray.hexPrefix(length: Int): String =
    take(length).joinToString("") { "%02x".format(it.toInt() and 0xff) }

/** Extracts the avcC/hvcC codec-data record from a VideoConfig payload. */
object ScreenCodec {
    /**
     * The frame time in a screen header: bytes 8..15, a little-endian NTP 32.32 value, in nanoseconds.
     * On a Tang with iOS 27 consecutive main-screen frames are exactly 1/60 s apart (1/30 s on the
     * cluster stream), and skipped frames leave whole multiples.
     */
    fun senderNanos(header: ByteArray): Long {
        if (header.size < SENDER_TIME_OFFSET + 8) return 0L
        var raw = 0L
        for (index in 7 downTo 0) raw = (raw shl 8) or (header[SENDER_TIME_OFFSET + index].toLong() and 0xff)
        return (raw ushr 32) * 1_000_000_000L + ((raw and 0xffff_ffffL) * 1_000_000_000L ushr 32)
    }

    private const val SENDER_TIME_OFFSET = 8

    fun decryptFrame(key: ByteArray, counter: Long, header: ByteArray, body: ByteArray): ByteArray =
        decryptFrame(key, counter, header, body, body.size)

    /** Os primeiros [length] bytes de [body]; o resultado é sempre um array novo (o [body] pode ser reaproveitado). */
    fun decryptFrame(key: ByteArray, counter: Long, header: ByteArray, body: ByteArray, length: Int): ByteArray =
        if (length < TAG_SIZE) body.copyOf(length)
        else AirPlayCrypto.chachaOpenFrom(key, AirPlayCrypto.nonce64(counter), body, 0, length, header)

    /**
     * Replaces each four-byte NAL length with an Annex B start code in place.
     *
     * The payload is left untouched unless every length-prefixed NAL is valid, so malformed
     * input keeps its original bytes for the normal decoder error path.
     */
    fun lengthPrefixedToAnnexB(payload: ByteArray): ByteArray = payload.also { lengthPrefixedToAnnexB(it, it.size) }

    /** Os primeiros [size] bytes de [payload], no lugar (o resto do array, se veio do pool, é ignorado). */
    fun lengthPrefixedToAnnexB(payload: ByteArray, size: Int) {
        if (size < 4 || payload.startsWithStartCode()) return

        var offset = 0
        while (offset + 4 <= size) {
            val length = readU32Be(payload, offset)
            offset += 4
            if (length <= 0 || offset + length > size) return
            offset += length
        }
        if (offset != size) return

        offset = 0
        while (offset + 4 <= size) {
            val length = readU32Be(payload, offset)
            payload[offset] = 0
            payload[offset + 1] = 0
            payload[offset + 2] = 0
            payload[offset + 3] = 1
            offset += 4 + length
        }
    }

    fun detectConfig(payload: ByteArray): Pair<VideoCodec, ByteArray> {
        for (index in 4..payload.size - 4) {
            val fourcc = String(payload, index, 4, Charsets.US_ASCII)
            when (fourcc) {
                "hvcC" -> return VideoCodec.H265 to payload.copyOfRange(index + 4, payload.size)
                "avcC" -> return VideoCodec.H264 to payload.copyOfRange(index + 4, payload.size)
            }
        }
        return if (looksLikeAvcC(payload)) VideoCodec.H264 to payload else VideoCodec.H265 to payload
    }

    private fun looksLikeAvcC(payload: ByteArray): Boolean {
        if (payload.size < 9) return false
        if ((payload[5].toInt() and 0x1f) < 1) return false
        val spsLength = readU16Be(payload, 6)
        if (8 + spsLength > payload.size) return false
        return (payload[8].toInt() and 0x1f) == 7
    }

    private fun readU16Be(source: ByteArray, offset: Int): Int =
        ((source[offset].toInt() and 0xff) shl 8) or (source[offset + 1].toInt() and 0xff)

    const val TAG_SIZE = 16
}

private fun ByteArray.startsWithStartCode(): Boolean =
    size >= 4 &&
        this[0] == 0.toByte() &&
        this[1] == 0.toByte() &&
        this[2] == 0.toByte() &&
        this[3] == 1.toByte()

private fun readU32Be(source: ByteArray, offset: Int): Int =
    ((source[offset].toInt() and 0xff) shl 24) or
        ((source[offset + 1].toInt() and 0xff) shl 16) or
        ((source[offset + 2].toInt() and 0xff) shl 8) or
        (source[offset + 3].toInt() and 0xff)

private fun readU32Le(source: ByteArray, offset: Int): Int =
    (source[offset].toInt() and 0xff) or
        ((source[offset + 1].toInt() and 0xff) shl 8) or
        ((source[offset + 2].toInt() and 0xff) shl 16) or
        ((source[offset + 3].toInt() and 0xff) shl 24)
