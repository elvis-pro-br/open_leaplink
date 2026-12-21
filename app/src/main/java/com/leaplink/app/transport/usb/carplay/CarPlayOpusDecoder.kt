package com.leaplink.app.transport.usb.carplay

import android.media.MediaCodec
import android.media.MediaFormat
import android.util.Log
import java.io.Closeable
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pacote Opus do CarPlay → PCM 16 bits little-endian, para o mesmo reprodutor que toca
 * o LPCM. O iPhone usa Opus nas rotas de voz (Siri, telefone, navegação) quando o
 * `/info` o anuncia, como o DiPlay faz no cabo e no sem fio.
 */
interface CarPlayOpusDecoder : Closeable {
    /** Decodifica um pacote; devolve o PCM que já saiu (pode ser vazio no começo). */
    fun decode(packet: ByteArray): ByteArray
    fun decode(packet: ByteArray, sample: Int): ByteArray = decode(packet)
    fun drain(): ByteArray = ByteArray(0)
}

/**
 * O `MediaCodec` `audio/opus` do Android em modo síncrono, configurado como o
 * `AndroidMediaSink` do DiPlay (GPL-3.0): `OpusHead` mínimo em `csd-0`, atraso do
 * codec em `csd-1` e pré-rolagem em `csd-2`, ambos em nanossegundos little-endian.
 */
class MediaCodecOpusDecoder(
    private val sampleRate: Int,
    private val channels: Int,
    private val clockRate: Int = sampleRate,
) : CarPlayOpusDecoder {
    private val codec: MediaCodec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
    private val info = MediaCodec.BufferInfo()
    private var presentationUs = 0L

    init {
        val format = MediaFormat().apply {
            setString(MediaFormat.KEY_MIME, MediaFormat.MIMETYPE_AUDIO_OPUS)
            setInteger(MediaFormat.KEY_SAMPLE_RATE, sampleRate)
            setInteger(MediaFormat.KEY_CHANNEL_COUNT, channels)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
            setByteBuffer("csd-0", ByteBuffer.wrap(opusHead(sampleRate, channels)))
            setByteBuffer("csd-1", ByteBuffer.wrap(littleEndianLong(CODEC_DELAY_NANOS)))
            setByteBuffer("csd-2", ByteBuffer.wrap(littleEndianLong(SEEK_PRE_ROLL_NANOS)))
        }
        try {
            codec.configure(format, null, null, 0)
            codec.start()
        } catch (error: Exception) {
            runCatching { codec.release() }
            throw error
        }
    }

    override fun decode(packet: ByteArray): ByteArray = decodeAt(packet, presentationUs).also {
        presentationUs += FRAME_US
    }

    override fun decode(packet: ByteArray, sample: Int): ByteArray =
        decodeAt(packet, (sample.toLong() and 0xffff_ffffL) * 1_000_000L / clockRate)

    private fun decodeAt(packet: ByteArray, timestampUs: Long): ByteArray {
        if (packet.size < MIN_PACKET_BYTES) return EMPTY
        // Como o DiPlay 0.2.18 (#381): sem entrada livre, drena a saída e continua
        // esperando até INPUT_WAIT_NANOS, em vez de largar o pacote após 10 ms.
        val drained = ByteArrayOutputStream()
        val start = System.nanoTime()
        var input = codec.dequeueInputBuffer(INPUT_TIMEOUT_US)
        while (input < 0 && System.nanoTime() - start < INPUT_WAIT_NANOS) {
            drained.write(drain())
            input = codec.dequeueInputBuffer(INPUT_TIMEOUT_US)
        }
        if (input < 0 && inputDropped++ % 50 == 0L) {
            Log.w("CarPlayOpus", "Opus sem entrada livre por ${INPUT_WAIT_NANOS / 1_000_000}ms; dropped=$inputDropped")
        }
        if (input >= 0) {
            val buffer = codec.getInputBuffer(input)
            buffer?.clear()
            if (buffer != null && packet.size <= buffer.remaining()) {
                buffer.put(packet)
                codec.queueInputBuffer(input, 0, packet.size, timestampUs, 0)
            } else {
                codec.queueInputBuffer(input, 0, 0, timestampUs, 0)
            }
        }
        if (drained.size() == 0) return drain()
        drained.write(drain())
        return drained.toByteArray()
    }

    /** Pacotes descartados porque o codec não liberou entrada a tempo. */
    private var inputDropped = 0L

    override fun drain(): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val index = codec.dequeueOutputBuffer(info, 0)
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) break
            if (index < 0) continue
            if (info.size > 0) {
                codec.getOutputBuffer(index)?.let { buffer ->
                    buffer.position(info.offset)
                    buffer.limit(info.offset + info.size)
                    val pcm = ByteArray(info.size)
                    buffer.get(pcm)
                    out.write(pcm)
                }
            }
            codec.releaseOutputBuffer(index, false)
        }
        return out.toByteArray()
    }

    override fun close() {
        runCatching { codec.stop() }
        runCatching { codec.release() }
    }

    companion object {
        /** Os mesmos valores do `AndroidMediaSink` do DiPlay. */
        const val CODEC_DELAY_NANOS = 6_500_000L
        const val SEEK_PRE_ROLL_NANOS = 80_000_000L
        const val MIN_PACKET_BYTES = 4
        private const val INPUT_TIMEOUT_US = 10_000L
        private const val INPUT_WAIT_NANOS = 500_000_000L
        private const val FRAME_US = 20_000L
        private val EMPTY = ByteArray(0)

        /** `OpusHead` mínimo (RFC 7845 §5.1): versão 1, pré-salto 312, ganho 0, família 0. */
        fun opusHead(sampleRate: Int, channels: Int): ByteArray {
            val head = ByteArray(19)
            "OpusHead".toByteArray(Charsets.US_ASCII).copyInto(head, 0)
            head[8] = 1
            head[9] = channels.toByte()
            head[10] = 0x38
            head[11] = 0x01
            head[12] = sampleRate.toByte()
            head[13] = (sampleRate ushr 8).toByte()
            head[14] = (sampleRate ushr 16).toByte()
            head[15] = (sampleRate ushr 24).toByte()
            return head
        }

        fun littleEndianLong(value: Long): ByteArray =
            ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(value).array()
    }
}
