package com.leaplink.app.carlinkit.media

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Process
import android.os.SystemClock
import android.view.Surface
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport

/**
 * O decoder H.264 do dongle.
 *
 * Porta do `H264Renderer` do carlink_native (Unlicense), que segue o
 * `AvcDecoder` do AutoKit. O motivo de não usar o `MediaCodecDecoder` do app:
 * no carro, o CarPlay pelo dongle ficava menos fluido que no AutoPlay e com
 * artefatos — lá um quadro que não achava buffer em 16 ms era descartado e os
 * seguintes continuavam entrando sem a referência dele. Aqui, como no original:
 *
 * - **Fila de passagem** (SPSC, 4 vagas e 6 buffers pré-alocados): a thread do
 *   USB só copia o quadro e volta; nada de codec nela.
 * - **Thread de alimentação** (prioridade de display) que espera até 100 ms por
 *   um buffer de entrada e tenta de novo — não descarta por pressa.
 * - **Thread de desenho** (prioridade de áudio urgente) que desenha todo quadro
 *   decodificado na hora.
 * - Formato puro (sem low-latency, csd ou tamanho máximo), todo quadro com
 *   flags 0 e PTS pelo tempo decorrido.
 * - Até o primeiro SPS/IDR, nada entra no codec.
 * - Fila cheia: o quadro novo é descartado e um quadro-chave é pedido (no
 *   máximo um a cada 500 ms), para os seguintes não decodificarem sobre um
 *   buraco.
 * - Vigia: recebendo sem decodificar por 2 s, o codec é recriado.
 * - Android Auto: os 4 primeiros quadros não são desenhados (a tela de
 *   abertura do celular).
 *
 * Diferença do original: a superfície da tela some quando a tela de projeção
 * sai (Configurações em tela cheia, app em segundo plano). Aqui o codec é
 * desmontado junto e volta com a superfície nova, pedindo um quadro-chave; o
 * original segurava o codec e trocava a saída.
 */
internal class CarlinkitH264Renderer(
    private val onKeyframeNeeded: () -> Unit,
    private val log: (String) -> Unit,
) {
    private class StagedFrame(capacity: Int) {
        val data = ByteArray(capacity)
        var length = 0
    }

    private val codecLock = Any()
    @Volatile private var codec: MediaCodec? = null
    @Volatile private var running = false
    @Volatile private var surface: Surface? = null
    private var width = 0
    private var height = 0

    /** Android Auto: os primeiros quadros não vão à tela. */
    @Volatile var androidAutoMode = false

    // Fila de passagem: a thread do USB escreve em [head], a de alimentação lê em [tail].
    private val queue = arrayOfNulls<StagedFrame>(QUEUE_SLOTS)
    @Volatile private var head = 0
    @Volatile private var tail = 0
    private val pool = ConcurrentLinkedQueue<StagedFrame>()
    @Volatile private var writeFrame: StagedFrame? = null
    @Volatile private var feeder: Thread? = null
    @Volatile private var renderer: Thread? = null
    @Volatile private var dropDetected = false
    @Volatile private var lastReactiveKeyframeNs = 0L

    @Volatile private var syncAcquired = false

    /** Já houve imagem desde o último [stopStream]: um codec novo precisa de quadro-chave. */
    @Volatile private var streamSeen = false
    private var startUptimeMs = 0L
    private val fedCount = AtomicLong(0)
    private val aaRendered = AtomicLong(0)

    val framesReceived = AtomicLong(0)
    val framesDecoded = AtomicLong(0)
    val framesDropped = AtomicLong(0)

    private var watchdog: ScheduledExecutorService? = null
    private var watchdogReceived = 0L
    private var watchdogDecoded = 0L
    private var watchdogFailures = 0
    private var watchdogResets = 0
    private var watchdogLastResetMs = 0L
    @Volatile private var lastLifecycleMs = 0L
    private var startFailedAtMs = 0L

    /** A tela tem uma superfície: troca a saída do codec, ou o monta se já há vídeo. */
    fun attachSurface(newSurface: Surface) {
        synchronized(codecLock) {
            val current = codec
            if (running && current != null) {
                try {
                    current.setOutputSurface(newSurface)
                    surface = newSurface
                    log("superfície trocada sem recriar o codec")
                    return
                } catch (e: Exception) {
                    log("setOutputSurface falhou, recriando o codec: ${e.message}")
                    stopInternal()
                }
            }
            surface = newSurface
            if (width > 0 && height > 0) startInternal()
        }
    }

    /** A superfície sumiu: o codec sai junto e volta com a próxima. */
    fun detachSurface() {
        synchronized(codecLock) {
            stopInternal()
            surface = null
        }
    }

    /**
     * Um quadro H.264 (Annex B) do dongle. Chamado só pela thread que lê o USB:
     * copia para a fila e volta.
     *
     * @return `false` se o quadro ficou de fora.
     */
    fun feed(data: ByteArray, offset: Int, length: Int, videoWidth: Int, videoHeight: Int): Boolean {
        framesReceived.incrementAndGet()
        if (!running) {
            synchronized(codecLock) {
                width = videoWidth
                height = videoHeight
                if (!running && surface != null) startInternal()
            }
            if (!running) {
                framesDropped.incrementAndGet()
                return false
            }
        }
        if (length > STAGED_FRAME_CAPACITY) {
            framesDropped.incrementAndGet()
            log("quadro grande demais descartado: $length B")
            return false
        }
        val frame = writeFrame
        if (frame == null) {
            // A alimentação ainda não devolveu um buffer: mesma regra da fila cheia.
            onStagingDrop(data, offset, length)
            return false
        }
        System.arraycopy(data, offset, frame.data, 0, length)
        frame.length = length
        if (offer(frame)) {
            LockSupport.unpark(feeder)
            writeFrame = pool.poll()
        } else {
            onStagingDrop(frame.data, 0, frame.length)
            return false
        }
        return true
    }

    /**
     * O fluxo acabou (celular saiu ou trocou): desmonta o codec e mantém a
     * superfície; o próximo quadro monta um codec novo.
     */
    fun stopStream() {
        synchronized(codecLock) {
            stopInternal()
            width = 0
            height = 0
            streamSeen = false
        }
    }

    fun release() {
        stopStream()
        surface = null
    }

    private fun onStagingDrop(data: ByteArray, offset: Int, length: Int) {
        framesDropped.incrementAndGet()
        dropDetected = true
        if (nalType(data, offset, length) == NAL_IDR) log("fila cheia: quadro-chave descartado ($length B)")
    }

    // ── Codec ─────────────────────────────────────────────────────────────

    /** Com [codecLock]. */
    private fun startInternal() {
        if (running) return
        val target = surface ?: return
        // Um codec que não sobe não é tentado a cada quadro: 5 s de espera, como o original.
        if (startFailedAtMs > 0 && SystemClock.uptimeMillis() - startFailedAtMs < START_RETRY_MS) return
        syncAcquired = false
        fedCount.set(0)
        aaRendered.set(0)
        startUptimeMs = 0
        lastLifecycleMs = System.currentTimeMillis()
        var created: MediaCodec? = null
        try {
            created = MediaCodec.createDecoderByType(MIME)
            // Formato puro, como o AvcDecoder do AutoKit: low-latency, csd e tamanho
            // máximo de entrada ficam de fora.
            created.configure(MediaFormat.createVideoFormat(MIME, width, height), target, null, 0)
            created.start()
            codec = created
            running = true
            initStaging()
            startWatchdog()
            startFailedAtMs = 0
            log("codec ${created.name} iniciado em ${width}x$height")
        } catch (e: Exception) {
            log("codec não iniciou: ${e.javaClass.simpleName}: ${e.message}")
            startFailedAtMs = SystemClock.uptimeMillis()
            running = false
            codec = null
            stopStaging()
            runCatching { created?.release() }
            return
        }
        if (streamSeen) requestKeyframe("codec novo no meio do fluxo")
    }

    /** Com [codecLock]. */
    private fun stopInternal() {
        if (!running) return
        running = false
        stopWatchdog()
        stopStaging()
        codec?.let { current ->
            try {
                current.flush()
                current.stop()
            } catch (e: Exception) {
                log("erro parando o codec: ${e.message}")
            } finally {
                runCatching { current.release() }
            }
        }
        codec = null
        log("codec parado (recebidos=${framesReceived.get()} decodificados=${framesDecoded.get()} " +
            "descartados=${framesDropped.get()})")
    }

    private fun reset() {
        synchronized(codecLock) {
            lastLifecycleMs = System.currentTimeMillis()
            stopInternal()
            startInternal()
        }
        requestKeyframe("codec recriado")
    }

    private fun requestKeyframe(why: String) {
        log("pedindo quadro-chave: $why")
        runCatching(onKeyframeNeeded)
    }

    // ── Fila de passagem ──────────────────────────────────────────────────

    private fun initStaging() {
        queue.fill(null)
        head = 0
        tail = 0
        pool.clear()
        dropDetected = false
        lastReactiveKeyframeNs = 0
        writeFrame = StagedFrame(STAGED_FRAME_CAPACITY)
        repeat(STAGED_FRAME_COUNT - 1) { pool.offer(StagedFrame(STAGED_FRAME_CAPACITY)) }
        feeder = Thread(::feederLoop, "leaplink-carlinkit-feeder").apply {
            isDaemon = true
            start()
        }
    }

    private fun stopStaging() {
        feeder?.let { thread ->
            feeder = null
            LockSupport.unpark(thread)
            if (thread !== Thread.currentThread()) runCatching { thread.join(JOIN_TIMEOUT_MS) }
        }
        renderer?.let { thread ->
            renderer = null
            if (thread !== Thread.currentThread()) runCatching { thread.join(JOIN_TIMEOUT_MS) }
        }
        queue.fill(null)
        head = 0
        tail = 0
        pool.clear()
        writeFrame = null
    }

    private fun offer(frame: StagedFrame): Boolean {
        val next = (head + 1) and (QUEUE_SLOTS - 1)
        if (next == tail) return false
        queue[head] = frame
        head = next
        return true
    }

    private fun poll(): StagedFrame? {
        val t = tail
        if (t == head) return null
        val frame = queue[t]
        queue[t] = null
        tail = (t + 1) and (QUEUE_SLOTS - 1)
        return frame
    }

    private fun feederLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
        try {
            while (running) {
                val frame = poll()
                if (frame == null) {
                    LockSupport.park()
                    continue
                }
                decode(frame)
                pool.offer(frame)
                if (dropDetected) {
                    dropDetected = false
                    val now = System.nanoTime()
                    if (now - lastReactiveKeyframeNs > REACTIVE_KEYFRAME_COOLDOWN_NS) {
                        lastReactiveKeyframeNs = now
                        requestKeyframe("quadro descartado na fila")
                    }
                }
            }
        } catch (e: Exception) {
            log("alimentação parou: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun decode(frame: StagedFrame) {
        val current = codec ?: return
        val type = nalType(frame.data, 0, frame.length)
        if (!syncAcquired) {
            // O dongle manda SPS+PPS+IDR num quadro só: o primeiro NAL é o SPS.
            if (type != NAL_SPS && type != NAL_IDR) {
                framesDropped.incrementAndGet()
                return
            }
            syncAcquired = true
            streamSeen = true
        }
        val count = fedCount.get()
        val ptsUs = if (count == 0L) {
            startUptimeMs = SystemClock.uptimeMillis()
            0L
        } else {
            (SystemClock.uptimeMillis() - startUptimeMs) * 1000
        }
        try {
            var queued = false
            while (!queued && running) {
                val index = current.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
                if (index < 0) continue
                current.getInputBuffer(index)?.let { buffer ->
                    buffer.clear()
                    buffer.put(frame.data, 0, frame.length)
                    current.queueInputBuffer(index, 0, frame.length, ptsUs, 0)
                }
                if (count == 0L) startRenderer()
                fedCount.incrementAndGet()
                queued = true
            }
        } catch (e: Exception) {
            if (running) log("erro alimentando o codec: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun startRenderer() {
        renderer = Thread(::renderLoop, "leaplink-carlinkit-render").apply {
            isDaemon = true
            start()
        }
    }

    private fun renderLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val info = MediaCodec.BufferInfo()
        try {
            while (running) {
                val current = codec ?: break
                var index = try {
                    current.dequeueOutputBuffer(info, DEQUEUE_TIMEOUT_US)
                } catch (e: Exception) {
                    if (running) log("erro lendo saída do codec: ${e.message}")
                    break
                }
                while (index >= 0) {
                    var render = info.size != 0
                    if (render) framesDecoded.incrementAndGet()
                    if (render && androidAutoMode && aaRendered.incrementAndGet() <= AA_RENDER_SKIP_COUNT) render = false
                    runCatching { current.releaseOutputBuffer(index, render) }
                    // Esvazia o que já está pronto sem bloquear.
                    index = try {
                        current.dequeueOutputBuffer(info, 0)
                    } catch (_: Exception) {
                        break
                    }
                }
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    runCatching {
                        val format = current.outputFormat
                        log("formato de saída: ${format.getInteger(MediaFormat.KEY_WIDTH)}x" +
                            format.getInteger(MediaFormat.KEY_HEIGHT))
                    }
                }
            }
        } catch (e: Exception) {
            if (running) log("desenho parou: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    // ── Vigia ─────────────────────────────────────────────────────────────

    private fun startWatchdog() {
        stopWatchdog()
        watchdogReceived = framesReceived.get()
        watchdogDecoded = framesDecoded.get()
        watchdogFailures = 0
        watchdogLastResetMs = 0
        watchdog = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "leaplink-carlinkit-codec-watchdog").apply { isDaemon = true }
        }.also {
            it.scheduleAtFixedRate(::watchdogTick, WATCHDOG_INTERVAL_MS, WATCHDOG_INTERVAL_MS, TimeUnit.MILLISECONDS)
        }
    }

    private fun stopWatchdog() {
        watchdog?.shutdownNow()
        watchdog = null
    }

    /** Recebendo sem decodificar: o codec virou zumbi e é recriado (com espera crescente). */
    private fun watchdogTick() {
        try {
            if (!running || surface?.isValid != true) return
            val now = System.currentTimeMillis()
            if (now - lastLifecycleMs < WATCHDOG_GRACE_MS) return
            val received = framesReceived.get()
            val decoded = framesDecoded.get()
            val receivedDelta = received - watchdogReceived
            val decodedDelta = decoded - watchdogDecoded
            watchdogReceived = received
            watchdogDecoded = decoded
            if (decodedDelta > 0) {
                watchdogFailures = 0
                if (watchdogLastResetMs > 0 && now - watchdogLastResetMs >= WATCHDOG_HEALTHY_MS) watchdogResets = 0
                return
            }
            if (receivedDelta <= 0) {
                watchdogFailures = 0
                return
            }
            if (++watchdogFailures < WATCHDOG_FAILURES) return
            val cooldown = WATCHDOG_COOLDOWN_MS[minOf(watchdogResets, WATCHDOG_COOLDOWN_MS.size - 1)]
            if (watchdogLastResetMs > 0 && now - watchdogLastResetMs < cooldown) return
            watchdogResets++
            watchdogFailures = 0
            watchdogLastResetMs = now
            log("vigia: recebendo sem decodificar há ${WATCHDOG_FAILURES}s — recriando o codec (#$watchdogResets)")
            // Fora da thread do vigia: o reset para o próprio vigia.
            Thread(::reset, "leaplink-carlinkit-codec-reset").apply { isDaemon = true }.start()
        } catch (e: Exception) {
            log("vigia: ${e.message}")
        }
    }

    companion object {
        private const val MIME = "video/avc"

        /** 2 MB cobre o pior quadro H.264 do CarPlay em 2560x1440 e do AA em 1080p. */
        private const val STAGED_FRAME_CAPACITY = 2 * 1024 * 1024
        /** Um em escrita, até 3 na fila, um na alimentação, um de folga. */
        private const val STAGED_FRAME_COUNT = 6
        /** Potência de 2; 3 vagas úteis. */
        private const val QUEUE_SLOTS = 4

        private const val DEQUEUE_TIMEOUT_US = 100_000L
        private const val REACTIVE_KEYFRAME_COOLDOWN_NS = 500_000_000L
        private const val AA_RENDER_SKIP_COUNT = 4L
        private const val JOIN_TIMEOUT_MS = 1_000L
        private const val START_RETRY_MS = 5_000L

        private const val WATCHDOG_INTERVAL_MS = 1_000L
        private const val WATCHDOG_GRACE_MS = 3_000L
        private const val WATCHDOG_HEALTHY_MS = 30_000L
        private const val WATCHDOG_FAILURES = 2
        private val WATCHDOG_COOLDOWN_MS = longArrayOf(3_000, 5_000, 10_000, 15_000)

        private const val NAL_IDR = 5
        private const val NAL_SPS = 7

        /** Tipo do primeiro NAL (procura o código de início nos primeiros 32 bytes); -1 sem código. */
        fun nalType(data: ByteArray, offset: Int, length: Int): Int {
            val end = offset + minOf(length, 32)
            var i = offset
            while (i < end - 3) {
                if (data[i].toInt() == 0 && data[i + 1].toInt() == 0) {
                    if (i < end - 4 && data[i + 2].toInt() == 0 && data[i + 3].toInt() == 1) return data[i + 4].toInt() and 0x1F
                    if (data[i + 2].toInt() == 1) return data[i + 3].toInt() and 0x1F
                }
                i++
            }
            return -1
        }
    }
}
