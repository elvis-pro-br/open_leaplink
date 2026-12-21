package com.leaplink.app.audio

import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaCodecInfo
import android.util.Log
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * AAC-LC decoder using MediaCodec. Decodes AAC frames to PCM for AudioTrack playback.
 *
 * Uses synchronous mode on a dedicated thread for simplicity and low latency.
 * The phone sends raw AAC-LC frames (no ADTS headers) on audio channels.
 */
class AacDecoder(
    private val sampleRate: Int,
    private val channelCount: Int,
    /** Atraso máximo aceito entre chegar e entrar no decoder ([AudioBufferSettings]). */
    maxInputAgeMs: Int = AudioBufferSettings.DEFAULT_MS,
    private val onPcmDecoded: (ByteArray) -> Unit,
) {
    companion object {
        private const val TAG = "AacDecoder"
        private const val MIME = "audio/mp4a-latm"
        private const val MAX_INPUT_SIZE = 16384
        private const val DEQUEUE_TIMEOUT_US = 10_000L // 10ms
        /** Quanto esperar uma entrada livre no codec antes de descartar o quadro. */
        private const val INPUT_WAIT_NANOS = DecoderInputWait.AUDIO_TIMEOUT_NS

        /**
         * ~2,7 s de AAC-LC a 48 kHz: só um teto de memória; quem limita atraso é a idade.
         * Com 64 (~1,4 s) o lote que o iPhone manda depois de uma pausa de rede
         * transbordava e ~8 quadros sumiam a cada pausa (teste31, carro, 16/10).
         */
        private const val MAX_QUEUED_FRAMES = 128
        /** Um quadro AAC-LC (1024 amostras) a 48 kHz, em µs; só numera os PTS. */
        private const val AAC_FRAME_US = 21_333L
        private const val MAX_PENDING_MARKS = 256

    }

    private val maxInputAgeNanos = maxInputAgeMs.coerceAtLeast(1) * 1_000_000L

    /** Um quadro AAC e quando entrou na fila (System.nanoTime). */
    private class QueuedFrame(val data: ByteArray, val enqueuedNanos: Long, val mark: AacConcealment.Mark?)

    /** Buraco curto da música: a saída dos quadros de silêncio vira o último trecho bom. */
    private val concealer = PcmConcealer(channelCount)
    /** Marca de cada quadro de preenchimento pelo PTS que ele levou ao codec. */
    private val pendingMarks = LinkedHashMap<Long, AacConcealment.Mark>()
    private var nextPtsUs = 0L
    @Volatile private var markedFrames = 0L

    private var codec: MediaCodec? = null

    /**
     * A fila antes do decoder tem **dois** limites: quantidade e idade.
     *
     * Só quantidade (eram 256 unidades) guardava até ~5,5 s de áudio a 48 kHz: depois
     * de uma pausa de CPU o decoder tocava o atraso inteiro, e o som ficava segundos
     * atrás da tela. Agora uma unidade que esperou mais que [maxInputAgeNanos] é
     * descartada na saída — um corte curto é melhor que áudio velho. AAC-LC tem
     * quadros independentes, então pular unidades não corrompe o decoder.
     */
    private val inputQueue = LinkedBlockingQueue<QueuedFrame>(MAX_QUEUED_FRAMES)
    @Volatile var staleFramesDropped = 0L
        private set
    @Volatile var overflowFramesDropped = 0L
        private set
    /** Quadros descartados porque o codec não liberou entrada a tempo. */
    @Volatile var inputFramesDropped = 0L
        private set
    @Volatile private var running = false
    fun diagnosticSnapshot(): String = "running=$running queued=${inputQueue.size} " +
        "staleDropped=$staleFramesDropped overflowDropped=$overflowFramesDropped inputDropped=$inputFramesDropped " +
        "maxInputAgeMs=${maxInputAgeNanos / 1_000_000L} plc=${concealer.applied}/$markedFrames"
    private var decodeThread: Thread? = null

    fun start() {
        if (running) return
        running = true

        val format = MediaFormat.createAudioFormat(MIME, sampleRate, channelCount).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_INPUT_SIZE)
            setByteBuffer("csd-0", ByteBuffer.wrap(makeAacCsd(sampleRate, channelCount)))
        }

        try {
            codec = MediaCodec.createDecoderByType(MIME).also { mc ->
                mc.configure(format, null, null, 0)
                mc.start()
            }
            Log.i(TAG, "AAC decoder started: ${sampleRate}Hz ${channelCount}ch")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start AAC decoder: ${e.message}")
            running = false
            return
        }

        decodeThread = Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
            decodeLoop()
        }, "AacDecoder-$sampleRate").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running = false
        inputQueue.clear()
        val thread = decodeThread
        decodeThread = null
        thread?.interrupt()

        // MediaCodec is owned by the decoder thread until that thread exits.
        // Join through transient caller interruption so stop() never releases a
        // codec that the old generation can still touch.
        var restoreInterrupt = false
        while (thread?.isAlive == true) {
            try {
                thread.join()
            } catch (_: InterruptedException) {
                restoreInterrupt = true
            }
        }
        if (restoreInterrupt) Thread.currentThread().interrupt()

        try {
            codec?.stop()
            codec?.release()
        } catch (_: Exception) {}
        codec = null
    }

    /** Queue an AAC frame for decoding. Non-blocking, drops if queue full. */
    fun queueAacFrame(data: ByteArray) {
        val frame = QueuedFrame(data, System.nanoTime(), AacConcealment.currentMark())
        if (!inputQueue.offer(frame)) {
            // Queue full — drop oldest and add new
            inputQueue.poll()
            overflowFramesDropped++
            inputQueue.offer(frame)
        }
    }

    /** O próximo quadro ainda dentro do orçamento de idade; os velhos saem contados. */
    private fun pollFresh(): QueuedFrame? {
        while (true) {
            // stop() interrompe esta thread para acordá-la; sem o catch a interrupção
            // escapava e derrubava o app (C10, 11/10/2026, ao perder o foco de áudio).
            val frame = try {
                inputQueue.poll(5, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                return null
            } ?: return null
            val age = System.nanoTime() - frame.enqueuedNanos
            if (age <= maxInputAgeNanos) return frame
            if (staleFramesDropped++ % 50 == 0L) {
                Log.w(TAG, "AAC input too old (${age / 1_000_000}ms); dropped=$staleFramesDropped")
            }
        }
    }

    private fun decodeLoop() {
        val mc = codec ?: return
        val bufferInfo = MediaCodec.BufferInfo()

        while (running) {
            // Feed input
            val queued = pollFresh()
            if (queued != null) {
                val aacFrame = queued.data
                // Drain decoded output before retrying input. The 100 ms audio deadline
                // follows DiPlay 0.2.19: the older 500 ms wait could accumulate backlog.
                val inputIndex = acquireInput(mc, bufferInfo)
                if (inputIndex < 0) {
                    if (inputFramesDropped++ % 50 == 0L) {
                        Log.w(TAG, "AAC decoder sem entrada livre por ${INPUT_WAIT_NANOS / 1_000_000}ms; dropped=$inputFramesDropped")
                    }
                } else {
                    val inputBuffer = mc.getInputBuffer(inputIndex) ?: continue
                    inputBuffer.clear()
                    inputBuffer.put(aacFrame)
                    // PTS crescente: é por ele que a saída de um quadro de preenchimento
                    // volta a ser reconhecida em drainOutput.
                    val ptsUs = nextPtsUs
                    nextPtsUs += AAC_FRAME_US
                    queued.mark?.let { mark ->
                        markedFrames++
                        pendingMarks[ptsUs] = mark
                        while (pendingMarks.size > MAX_PENDING_MARKS) pendingMarks.remove(pendingMarks.keys.first())
                    }
                    mc.queueInputBuffer(inputIndex, 0, aacFrame.size, ptsUs, 0)
                }
            }

            drainOutput(mc, bufferInfo)
        }
    }

    /** Índice de entrada, drenando a saída enquanto espera; -1 se passar do prazo. */
    private fun acquireInput(mc: MediaCodec, bufferInfo: MediaCodec.BufferInfo): Int {
        return DecoderInputWait.acquire(running = { running },
            dequeue = { mc.dequeueInputBuffer(DEQUEUE_TIMEOUT_US) }, drain = { drainOutput(mc, bufferInfo) })
    }

    private fun drainOutput(mc: MediaCodec, bufferInfo: MediaCodec.BufferInfo) {
        while (running) {
            val outputIndex = mc.dequeueOutputBuffer(bufferInfo, DEQUEUE_TIMEOUT_US)
            if (outputIndex < 0) return
            val outputBuffer = mc.getOutputBuffer(outputIndex)
            if (outputBuffer != null && bufferInfo.size > 0) {
                val pcm = ByteArray(bufferInfo.size)
                outputBuffer.position(bufferInfo.offset)
                outputBuffer.get(pcm)
                val mark = pendingMarks.remove(bufferInfo.presentationTimeUs)
                if (mark == null) concealer.onGood(pcm) else concealer.conceal(pcm, mark)
                onPcmDecoded(pcm)
            }
            mc.releaseOutputBuffer(outputIndex, false)
        }
    }

    /** Generate AAC AudioSpecificConfig (2 bytes) for CSD-0. */
    private fun makeAacCsd(sampleRate: Int, channelCount: Int): ByteArray {
        val freqIndex = when (sampleRate) {
            96000 -> 0; 88200 -> 1; 64000 -> 2; 48000 -> 3
            44100 -> 4; 32000 -> 5; 24000 -> 6; 22050 -> 7
            16000 -> 8; 12000 -> 9; 11025 -> 10; 8000 -> 11
            else -> 4
        }
        val aot = 2 // AAC-LC
        val config = (aot shl 11) or (freqIndex shl 7) or (channelCount shl 3)
        return byteArrayOf(
            ((config shr 8) and 0xFF).toByte(),
            (config and 0xFF).toByte()
        )
    }
}
