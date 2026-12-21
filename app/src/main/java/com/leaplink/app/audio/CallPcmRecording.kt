package com.leaplink.app.audio

import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

/** USB I/O belongs to one worker. Audio producers never wait for it. */
internal class CallPcmRecording(
    private val open: (String) -> WavTarget,
    private val onFinished: (String) -> Unit,
    private val capacity: Int = 64,
    private val maxFileBytes: Long = 128L * 1024 * 1024,
) : Closeable {
    enum class Direction(val filename: String) { RECEIVED("telefone_para_carro"), SENT("carro_para_telefone") }
    interface WavTarget : Closeable {
        fun write(data: ByteArray)
        fun header(data: ByteArray)
    }
    private data class Frame(val direction: Direction, val rate: Int, val channels: Int, val data: ByteArray)
    private data class Writer(val target: WavTarget, val rate: Int, val channels: Int, var bytes: Long = 0, var checkpoint: Long = 0)
    private val queue = ArrayBlockingQueue<Frame>(capacity)
    private val accepting = AtomicBoolean(true)
    @Volatile private var finishReason = "Gravação encerrada."
    private val worker = Thread(::run, "leaplink-call-wav").apply { isDaemon = true; start() }

    fun offer(direction: Direction, rate: Int, channels: Int, pcm: ByteArray) {
        if (!accepting.get() || pcm.isEmpty()) return
        if (rate !in 8000..192000 || channels !in 1..2 || pcm.size > 16 * 1024 || pcm.size % (channels * 2) != 0) {
            finish("Gravação interrompida: formato PCM inválido.")
            return
        }
        // At most 64 * 16 KiB of PCM; allocation only while explicitly enabled.
        if (!queue.offer(Frame(direction, rate, channels, pcm.copyOf()))) {
            finish("Gravação interrompida: pendrive lento; fila cheia.")
        }
    }

    private fun run() {
        val writers = mutableMapOf<Direction, Writer>()
        val parts = mutableMapOf<Direction, Int>()
        fun closeWriter(direction: Direction) {
            writers.remove(direction)?.let { writer ->
                try { writer.target.header(wavHeader(writer.rate, writer.channels, writer.bytes)) }
                finally { writer.target.close() }
            }
        }
        try {
            while (accepting.get() || queue.isNotEmpty()) {
                val frame = queue.poll(100, java.util.concurrent.TimeUnit.MILLISECONDS) ?: continue
                var writer = writers[frame.direction]
                if (writer != null && (writer.rate != frame.rate || writer.channels != frame.channels)) {
                    closeWriter(frame.direction)
                    writer = null
                }
                if (writer == null) {
                    val part = (parts[frame.direction] ?: 0) + 1
                    parts[frame.direction] = part
                    val target = open("${frame.direction.filename}_$part.wav")
                    writer = Writer(target, frame.rate, frame.channels)
                    writers[frame.direction] = writer
                    target.write(wavHeader(frame.rate, frame.channels, 0))
                }
                check(writer.bytes + frame.data.size <= maxFileBytes) { "Limite de 128 MiB por áudio atingido" }
                writer.target.write(frame.data)
                writer.bytes += frame.data.size
                // A process crash leaves at most the last second outside the
                // declared WAV length, instead of an entirely empty header.
                if (writer.bytes - writer.checkpoint >= writer.rate * writer.channels * 2L) {
                    writer.target.header(wavHeader(writer.rate, writer.channels, writer.bytes))
                    writer.checkpoint = writer.bytes
                }
            }
        } catch (error: Exception) {
            finishReason = "Gravação interrompida: ${error.javaClass.simpleName}. Verifique o pendrive e a permissão."
        } finally {
            accepting.set(false)
            queue.clear()
            for (direction in Direction.entries) {
                runCatching { closeWriter(direction) }.onFailure {
                    finishReason = "Pendrive indisponível: não foi possível finalizar o cabeçalho WAV."
                }
            }
            onFinished(finishReason)
        }
    }

    private fun finish(reason: String) { finishReason = reason; accepting.set(false) }
    override fun close() { accepting.set(false) }
    internal fun awaitStopped(millis: Long): Boolean { worker.join(millis); return !worker.isAlive }

    companion object {
        internal fun wavHeader(rate: Int, channels: Int, bytes: Long): ByteArray {
            require(bytes in 0..0xffff_ffffL - 36 && channels in 1..2 && bytes % (channels * 2) == 0L)
            return ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray()); putInt((bytes + 36).toInt()); put("WAVEfmt ".toByteArray())
                putInt(16); putShort(1); putShort(channels.toShort()); putInt(rate)
                putInt(rate * channels * 2); putShort((channels * 2).toShort()); putShort(16)
                put("data".toByteArray()); putInt(bytes.toInt())
            }.array()
        }
    }
}
