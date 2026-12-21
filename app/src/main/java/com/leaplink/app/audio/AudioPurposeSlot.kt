package com.leaplink.app.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Process
import android.util.Log
import com.leaplink.app.diagnostics.DiagnosticLog
import com.leaplink.app.transport.AudioPurpose
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * One AudioTrack plus a generation-owned bounded writer per audio purpose.
 *
 * - Wired music uses a total PCM budget including queued, claimed and native frames.
 *   Wireless music keeps its configurable queue; conversational audio stays immediate.
 * - AudioTrack.write() runs on a dedicated URGENT_AUDIO thread per purpose.
 * - Stop/focus loss retire the exact writer generation before flushing.
 * - Phone-ingress time, sink write time, and stale-drop totals are tracked
 *   separately so uploaded logs reveal latency instead of merely throughput.
 */
class AudioPurposeSlot(
    val purpose: AudioPurpose,
    val sampleRate: Int,
    val channelCount: Int,
    private val bufferDurationMs: Int = 500,
    private val bufferedMedia: Boolean = purpose == AudioPurpose.MEDIA,
    private val echoReference: EchoReference? = null,
    private val wirelessCarPlayTargetMs: Int? = null,
    /** Teto da reserva limitada: o do WCP, ou o do AA sem fio ([AndroidAutoWirelessAudioSettings]). */
    private val wirelessCeilingMs: Int = CarPlayWirelessAudioSettings.MAX_PENDING_MS,
    /**
     * Música por cabo na reserva limitada ([AudioPlayer.setWiredMedia]). Muda uma coisa:
     * depois de secar não há pulo do atrasado. No sem fio a rajada que chega depois da
     * pausa é som que o celular já deu por tocado; no cabo é o próprio som que travou do
     * nosso lado (coleta de lixo, USB), e pular dele era o que se ouvia como corte
     * (Thiago, 0.4.1e, 28/10/2026: até 434 ms descartados por vez logo depois de secar).
     */
    private val wiredTransport: Boolean = false,
) {
    companion object {
        private const val TAG = "AudioPurposeSlot"
        private const val DROP_LOG_INTERVAL_NS = 2_000_000_000L

        /** Espera entre tentativas quando o AudioTrack está cheio (~1/4 de um bloco de 20 ms). */
        private const val WRITE_RETRY_MS = 5L

        /** Um só agendador para o prazo do acumulador de todos os slots. */
        private val PREROLL_TIMER = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "AudioPreroll").apply { isDaemon = true }
        }
    }

    /** Transport policy and ceiling stay fixed; WCP targets can change between tracks. */
    private val wiredMedia = purpose == AudioPurpose.MEDIA && !bufferedMedia
    private val boundedWirelessCarPlay = purpose == AudioPurpose.MEDIA && bufferedMedia &&
        wirelessCarPlayTargetMs != null
    private val wholeMediaBudget = wiredMedia || boundedWirelessCarPlay
    private val maxPendingAudioMs = when { wiredMedia -> AudioBufferPolicy.WIRED_MEDIA_PENDING_MS
        boundedWirelessCarPlay -> wirelessCeilingMs
        purpose == AudioPurpose.MEDIA -> AudioBufferSettings.bufferMs
        else -> AudioBufferPolicy.queueMs(purpose) }
    private var echoGeneration: Long? = null

    /**
     * Acumulador (só MEDIA): o AudioTrack só começa a tocar com [prerollMs] de
     * som guardado, e se secar (underrun) pausa e acumula de novo. Sem isso o
     * canal 100 do CarPlay por cabo (tempo real, 32 ms) tocava sem reserva e
     * qualquer pausa de 60–450 ms na chegada virava buraco (C10, 11/10/2026).
     * Navegação, voz e chamada não acumulam: uma fala curta ficaria presa.
     */
    private val usesPreroll = purpose == AudioPurpose.MEDIA
    /** WCP: alvo independente do teto; AA e cabo mantêm suas políticas. */
    @Volatile private var prerollMs = when {
        boundedWirelessCarPlay -> requireNotNull(wirelessCarPlayTargetMs).coerceIn(1, wirelessCeilingMs)
        usesPreroll -> maxPendingAudioMs / 2
        else -> 0
    }
    /** Desired reserve is limited by the actual native capacity before playback. */
    private var prerollBytes = (sampleRate.toLong() * channelCount * 2 * prerollMs / 1000L).toInt()
    private val pendingWirelessTarget = AtomicInteger(0)
    private var minimumNativeFrames = 1
    private var effectivePrerollBytes = prerollBytes
    private var effectivePendingBytes = sampleRate.toLong() * channelCount * 2 * maxPendingAudioMs / 1000
    private var configurableStartThreshold = false
    /** Alvo do acumulador armado agora: o completo, ou [CarPlayWirelessAudioSettings.RESUME_MS] depois de secar. */
    private var armedPrerollBytes = prerollBytes
    private var armedStartBytes = effectivePrerollBytes
    /** Até quando pular o excesso acima do alvo depois de secar (só WCP); 0 = fora. */
    @Volatile private var catchUpUntilNs = 0L
    internal val tailSilenceFrames = AtomicLong()
    private val prerollLock = Any()
    @Volatile private var prerolling = false
    private var prerollWritten = 0L
    private var prerollGeneration = 0L
    private var prerollTimer: java.util.concurrent.ScheduledFuture<*>? = null
    private var lastSeenUnderruns = 0
    @Volatile private var rebufferCount = 0L

    private var audioTrack: AudioTrack? = null
    @Volatile private var aacDecoder: AacDecoder? = null
    private val lifecycleLock = Any()

    /** One bounded, generation-owned writer per active interval. */
    @Volatile private var drain: BoundedAudioDrain? = null

    private val active = AtomicBoolean(false)
    private val released = AtomicBoolean(false)
    private val testHooks = DebugAudioTestHooks(purpose, sampleRate, channelCount)
    private val pausedByFocusLoss = AtomicBoolean(false)

    val framesWritten = AtomicLong(0)
    val underrunCount = AtomicLong(0)
    private val staleBytesDropped = AtomicLong(0)

    // Diagnostic counters
    @Volatile var startedAtNs: Long = 0L
    @Volatile var lastFeedTimeNs: Long = 0L
    @Volatile var maxWriteMs: Long = 0L
    @Volatile var maxGapMs: Long = 0L
    @Volatile var totalWriteCalls: Long = 0L
    @Volatile var slowWriteCount: Long = 0L  // writes > 60ms
    @Volatile var hwUnderrunCount: Long = 0L

    /** Telemetria do acumulador (só MEDIA): ver [AudioFlowWindow]. */
    private val flowWindow = if (purpose == AudioPurpose.MEDIA || purpose == AudioPurpose.PHONE_CALL)
        AudioFlowWindow(sampleRate.toLong() * channelCount * 2L, publishLive = purpose == AudioPurpose.MEDIA) else null
    private var flowSampler: java.util.concurrent.ScheduledFuture<*>? = null
    /** Quadros escritos no AudioTrack desde o último flush (a posição de toque zera no flush). */
    @Volatile private var trackFramesSinceFlush = 0L
    @Volatile private var lastHeadFrames = 0L
    private val playbackProgress = PlaybackFrameProgress()
    @Volatile private var trackActualBytes = 0
    private val dropStatsLock = Any()
    @Volatile private var lastDropLogNs: Long = 0L
    @Volatile private var droppedChunksSinceLog: Long = 0L
    @Volatile private var droppedBytesSinceLog: Long = 0L

    fun initialize() {
        if (released.get()) return

        val channelMask = if (channelCount == 2)
            AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO

        val minBufSize = AudioTrack.getMinBufferSize(
            sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBufSize <= 0) {
            DiagnosticLog.w("audio", "getMinBufferSize=$minBufSize purpose=$purpose rate=$sampleRate " +
                "ch=$channelCount — audioserver da central indisponível; usando mínimo estimado")
        }
        // Música com acumulador usa a reserva configurada; tempo real respeita
        // o mínimo do dispositivo inclusive ao ajustar o tamanho em frames.
        val frameBytes = channelCount * 2
        val plan = AudioBufferPolicy.plan(purpose, bufferedMedia, sampleRate, channelCount,
            minBufSize, maxPendingAudioMs, boundedWirelessCarPlay, prerollMs, wirelessCeilingMs)
        minimumNativeFrames = plan.targetFrames
        val trackBufSize = testHooks.creationBytes(plan.trackBytes)

        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(buildAudioAttributes(purpose))
            .setAudioFormat(AudioFormat.Builder()
                .setSampleRate(sampleRate)
                .setChannelMask(channelMask)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build())
            .setBufferSizeInBytes(trackBufSize)
            .setPerformanceMode(if (usesPreroll) AudioTrack.PERFORMANCE_MODE_NONE else AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        // "Reforço de volume" da aba Geral; ver VolumeBoost.
        boostSessionId = audioTrack!!.audioSessionId
        VolumeBoost.attach(boostSessionId, purpose)

        if (boundedWirelessCarPlay) {
            // API 30 also supports effective buffer sizing. Its implicit start
            // threshold is capped by that size. The application separately waits
            // for its complete target, including queued and claimed PCM.
            val requestedFrames = AudioBufferPolicy.wirelessReserveFrames(plan, sampleRate)
            val resized = runCatching { audioTrack!!.setBufferSizeInFrames(requestedFrames) }.getOrNull()
            DiagnosticLog.i("audio", "WCP native reserve requestedFrames=$requestedFrames " +
                "effectiveFrames=$resized minBytes=$minBufSize capacityRequestedBytes=$trackBufSize")
        } else if (!bufferedMedia || !usesPreroll) {
            // O construtor pode ampliar o mínimo estimado para a rota real.
            // Não desfazer esse piso nativo na chamada seguinte.
            val createdFrames = runCatching { audioTrack!!.bufferSizeInFrames }
                .getOrDefault(plan.targetFrames)
            val targetFrames = maxOf(plan.targetFrames, createdFrames)
            val resized = runCatching { audioTrack!!.setBufferSizeInFrames(targetFrames) }.getOrNull()
            if (android.os.Build.VERSION.SDK_INT >= 31 && !usesPreroll) {
                runCatching { audioTrack!!.setStartThresholdInFrames(1) }
            }
            DiagnosticLog.i("audio", "Audio low latency purpose=$purpose minBytes=$minBufSize " +
                "createdFrames=$createdFrames targetFrames=$targetFrames effectiveFrames=$resized")
        }

        // O pedido é só um pedido: a central do C10 entrega ~170 ms (32 KB a 48 kHz
        // estéreo) mesmo pedindo 1,5 s. O pré-acúmulo tem de caber no que existe.
        testHooks.applyTrackLimit(audioTrack!!, trackBufSize)
        val actualBytes = runCatching { audioTrack!!.bufferSizeInFrames * frameBytes }.getOrDefault(trackBufSize)
        trackActualBytes = actualBytes
        if (usesPreroll) {
            effectivePrerollBytes = MediaPlaybackReserve.startBytes(prerollBytes, actualBytes, frameBytes)
            if (android.os.Build.VERSION.SDK_INT >= 31 && !testHooks.platformStartThreshold()) {
                configurableStartThreshold = runCatching {
                    audioTrack!!.setStartThresholdInFrames(effectivePrerollBytes / frameBytes) > 0
                }.getOrDefault(false)
            }
            if (!configurableStartThreshold && wholeMediaBudget) {
                // API 30's native start threshold can require the full platform buffer.
                effectivePendingBytes = maxOf(effectivePendingBytes, actualBytes.toLong())
            }
            DiagnosticLog.i("audio", "Audio reserve purpose=$purpose wired=${wiredMedia || wiredTransport} " +
                "boundedWcp=$boundedWirelessCarPlay catchUp=${boundedWirelessCarPlay && !wiredTransport} " +
                "desiredStartBytes=$prerollBytes startBytes=$effectivePrerollBytes " +
                "totalCapBytes=$effectivePendingBytes nativeThresholdConfigurable=$configurableStartThreshold")
        }
        Log.i(TAG, "Initialized $purpose: ${sampleRate}Hz ${channelCount}ch, track=${trackBufSize}B actual=${actualBytes}B bufferMs=$maxPendingAudioMs")
        DiagnosticLog.i("audio", "AudioTrack $purpose requested=${trackBufSize}B actual=${actualBytes}B " +
            "preroll=${if (usesPreroll) prerollBytes else 0}B bufferMs=$maxPendingAudioMs")
    }

    fun start() {
        synchronized(lifecycleLock) {
            if (released.get() || active.get()) return@synchronized
            if (audioTrack == null) initialize()
            val track = audioTrack ?: return@synchronized
            startedAtNs = System.nanoTime()
            applyPendingWirelessTarget(track)
            beginPlayback(track)
            startDrain(track)
            active.set(true)
            Log.d(TAG, "$purpose started (bounded per-purpose writer)")
        }
    }

    fun stop() {
        synchronized(lifecycleLock) {
            pausedByFocusLoss.set(false)
            if (!active.getAndSet(false)) return@synchronized
            startedAtNs = 0L
            lastFeedTimeNs = 0L
            retireDrain(reason = "stop")
            Log.d(TAG, "$purpose stopped")
        }
    }

    fun pause() {
        synchronized(lifecycleLock) {
            if (!active.getAndSet(false)) return@synchronized
            pausedByFocusLoss.set(true)
            retireDrain(reason = "focus-loss")
            Log.d(TAG, "$purpose paused")
        }
    }

    fun resume() {
        synchronized(lifecycleLock) {
            if (released.get() || active.get()) return@synchronized
            if (!pausedByFocusLoss.getAndSet(false)) return@synchronized
            val track = audioTrack ?: return@synchronized
            startedAtNs = System.nanoTime()
            lastFeedTimeNs = 0L
            beginPlayback(track)
            startDrain(track)
            active.set(true)
            Log.d(TAG, "$purpose resumed")
        }
    }

    val isPausedByFocus: Boolean get() = pausedByFocusLoss.get()

    /** Submit PCM without allowing stale pending audio to grow unbounded. */
    fun feedPcm(data: ByteArray) {
        if (!active.get()) return
        if (com.leaplink.app.BuildConfig.DEBUG) {
            val owner = drain ?: return
            if (testHooks.offerPcm(data) { delayed ->
                if (active.get() && drain === owner) enqueuePcm(delayed)
            }) return
        }
        enqueuePcm(data)
    }

    private fun enqueuePcm(data: ByteArray) {
        if (!active.get()) return
        // This is the phone-ingress clock. Updating it inside the delayed writer
        // made the idle timer wait for stale queued audio to finish first.
        val nowNs = System.nanoTime()
        DebugAudioCapture.received(purpose, sampleRate, channelCount, data)
        val prevNs = lastFeedTimeNs
        lastFeedTimeNs = nowNs
        if (prevNs > 0) {
            val gapMs = (nowNs - prevNs) / 1_000_000
            if (gapMs > maxGapMs) maxGapMs = gapMs
        }

        val result = drain?.offer(data) ?: return
        flowWindow?.recordIn(data.size)
        if (result.droppedChunks > 0) {
            recordStaleDrop(
                chunks = result.droppedChunks,
                bytes = result.droppedBytes,
                pendingBytes = result.queuedBytes,
                source = "queue",
                nowNs = nowNs,
            )
        }
        if (catchUpUntilNs != 0L) {
            if (nowNs >= catchUpUntilNs) catchUpUntilNs = 0L
            else if (!prerolling) {
                // O lote atrasado da pausa: fica o alvo mais a folga, o resto pula agora.
                val bytesPerMs = sampleRate.toLong() * channelCount * 2 / 1000
                val (chunks, bytes) = drain?.trimOldest(
                    bytesPerMs * (prerollMs + CarPlayWirelessAudioSettings.CATCH_UP_SLACK_MS)) ?: (0 to 0)
                if (bytes > 0) recordStaleDrop(chunks, bytes, drain?.pendingBytes ?: 0, "catch-up", nowNs)
            }
        }
    }

    private fun startDrain(track: AudioTrack) {
        // stopAndFlush waits for the preceding writer before a new interval starts.
        echoGeneration = echoReference?.claim(sampleRate)
        val bytesPerSecond = sampleRate.toLong() * channelCount * 2L
        val maxQueuedBytes = (if (wholeMediaBudget) effectivePendingBytes else bytesPerSecond * maxPendingAudioMs / 1000L)
            .coerceAtLeast(1L)
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()
        val newDrain = BoundedAudioDrain(
            maxQueuedBytes = maxQueuedBytes,
            threadName = "AudioWrite-$purpose",
            onWorkerStart = { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) },
            onWrite = { pcm -> writePcm(track, pcm) },
            onPause = { track.pause() },
            onFlush = { track.flush(); resetTrackPosition() },
            countInFlight = wholeMediaBudget,
            externalPendingBytes = { if (wholeMediaBudget) inTrackBytes(track) else 0L },
            preserveQueued = wholeMediaBudget,
        )
        drain = newDrain
        val generation = newDrain.start()
        startFlowSampler(track)
        DiagnosticLog.i(
            "audio",
            "Audio drain started: purpose=$purpose generation=$generation latencyCapMs=$maxPendingAudioMs",
        )
    }

    /** Toca já, ou (MEDIA) arma o acumulador e deixa o primeiro play para [writePcm]. */
    private fun beginPlayback(track: AudioTrack) {
        if (!usesPreroll) {
            track.play()
            return
        }
        armPreroll(track, reason = "start")
    }

    private fun armPreroll(track: AudioTrack, reason: String) {
        // WCP que secou volta com pouco: o atrasado da pausa chega em seguida.
        val resume = boundedWirelessCarPlay && reason == "underrun"
        // Cabo: volta com pouco também, mas sem pular o que chega depois — ver [wiredTransport].
        val catchUp = resume && !wiredTransport
        val frameBytes = channelCount * 2
        val resumeBytes = sampleRate * frameBytes * CarPlayWirelessAudioSettings.RESUME_MS / 1000 / frameBytes * frameBytes
        val startBytes = if (resume) minOf(effectivePrerollBytes, resumeBytes) else effectivePrerollBytes
        if (configurableStartThreshold && android.os.Build.VERSION.SDK_INT >= 31) runCatching {
            track.setStartThresholdInFrames(startBytes / frameBytes)
        }
        catchUpUntilNs = if (catchUp)
            System.nanoTime() + CarPlayWirelessAudioSettings.CATCH_UP_WINDOW_MS * 1_000_000L else 0L
        val generation = synchronized(prerollLock) {
            armedPrerollBytes = if (resume) minOf(prerollBytes, resumeBytes) else prerollBytes
            armedStartBytes = startBytes
            prerolling = true
            prerollWritten = inTrackBytes(track)
            ++prerollGeneration
        }
        if (reason != "start") {
            flowWindow?.recordRebuffer()
            rebufferCount++
            val armedMs = armedPrerollBytes * 1000L / (sampleRate.toLong() * frameBytes)
            DiagnosticLog.i("audio", "Audio rebuffer: purpose=$purpose reason=$reason prerollMs=$armedMs count=$rebufferCount")
        }
        // Se o som parar antes de encher (fim de faixa, pausa), toca o que tem:
        // sem isso a cauda curta ficaria presa no track até o próximo som.
        prerollTimer?.cancel(false)
        prerollTimer = PREROLL_TIMER.scheduleWithFixedDelay({
            synchronized(prerollLock) {
                val ingress = lastFeedTimeNs
                val sinceIngressMs = (System.nanoTime() - ingress) / 1_000_000
                val tailReady = if (boundedWirelessCarPlay)
                    MediaPlaybackReserve.accumulatedTailReady(inTrackBytes(track), sinceIngressMs)
                else MediaPlaybackReserve.shortTailReady(inTrackBytes(track), drain?.pendingBytes ?: 0, sinceIngressMs)
                if (prerolling && prerollGeneration == generation && active.get() && ingress > 0 && tailReady) {
                    val held = inTrackBytes(track)
                    if (configurableStartThreshold && android.os.Build.VERSION.SDK_INT >= 31) {
                        runCatching { track.setStartThresholdInFrames((held / (channelCount * 2)).toInt().coerceAtLeast(1)) }
                    } else if (wholeMediaBudget) {
                        val buffered = if (boundedWirelessCarPlay) levelBytes(track) else held
                        val missing = (trackActualBytes - buffered).coerceAtLeast(0).toInt()
                        if (missing > 0) {
                            if (drain?.offer(ByteArray(missing))?.accepted != true) return@synchronized
                            tailSilenceFrames.addAndGet(missing.toLong() / (channelCount * 2))
                            DiagnosticLog.i("audio", "Audio short tail native padding: purpose=$purpose silenceBytes=$missing")
                        }
                    }
                    releasePreroll(track, "tail")
                }
            }
        }, MediaPlaybackReserve.TAIL_TIMEOUT_MS, 50, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    /** Chamar com [prerollLock]. */
    private fun releasePreroll(track: AudioTrack, reason: String) {
        prerolling = false
        prerollTimer?.cancel(false)
        prerollTimer = null
        runCatching { track.play() }
        lastSeenUnderruns = runCatching { track.underrunCount }.getOrDefault(lastSeenUnderruns)
        Log.d(TAG, "$purpose preroll released ($reason) buffered=${prerollWritten}B")
    }

    /** Protocol threads request; only the owning writer changes a running AudioTrack. */
    fun requestWirelessMusicTarget(targetMs: Int) {
        if (boundedWirelessCarPlay && !released.get()) {
            pendingWirelessTarget.set(CarPlayWirelessAudioSettings.sanitize(targetMs))
        }
    }

    private fun applyPendingWirelessTarget(track: AudioTrack) {
        val target = pendingWirelessTarget.getAndSet(0)
        if (target == 0) return
        synchronized(prerollLock) {
            prerollMs = target
            prerollBytes = (sampleRate.toLong() * channelCount * 2 * target / 1000).toInt()
            val frameBytes = channelCount * 2
            val requestedFrames = maxOf(minimumNativeFrames, sampleRate * target / 1000)
            val resized = runCatching { track.setBufferSizeInFrames(requestedFrames) }.getOrNull()
            trackActualBytes = runCatching { track.bufferSizeInFrames * frameBytes }.getOrDefault(trackActualBytes)
            effectivePrerollBytes = MediaPlaybackReserve.startBytes(prerollBytes, trackActualBytes, frameBytes)
            if (configurableStartThreshold && android.os.Build.VERSION.SDK_INT >= 31) {
                runCatching { track.setStartThresholdInFrames(effectivePrerollBytes / frameBytes) }
            }
            val held = levelBytes(track)
            // A música nova toca já: o alvo novo vale para o tamanho e para o próximo
            // reacúmulo, que só acontece se o áudio secar. Antes a troca pausava para
            // reacumular o alvo inteiro, e cada troca pelo volante perdia até o alvo
            // escolhido do começo da música (teste103: 700 ms, 12 vezes em 2 minutos).
            // Um pré-acúmulo já em curso continua, com o alvo novo.
            if (active.get() && prerolling) armPreroll(track, reason = "track-change")
            DiagnosticLog.i("audio", "WCP target applied reason=track-change targetMs=$target " +
                "capMs=$maxPendingAudioMs heldBytes=$held requestedFrames=$requestedFrames effectiveFrames=$resized")
        }
    }

    /** Native capacity is a separate start threshold, never a replacement for the WCP target. */
    private fun reserveReady(track: AudioTrack): Boolean = if (boundedWirelessCarPlay) {
        MediaPlaybackReserve.accumulatedReady(inTrackBytes(track), levelBytes(track), armedPrerollBytes)
    } else prerollWritten >= armedStartBytes

    private fun writePcm(track: AudioTrack, data: ByteArray) {
        applyPendingWirelessTarget(track)
        if (usesPreroll && !prerolling) {
            // Secou desde a última escrita: pausa e acumula de novo em vez de tocar
            // aos pedaços, cada pedaço chegando atrasado em relação ao anterior.
            val underruns = runCatching { track.underrunCount }.getOrDefault(lastSeenUnderruns)
            if (MediaPlaybackReserve.shouldRecover(underruns > lastSeenUnderruns,
                    drain?.pendingBytes ?: 0, inTrackBytes(track), effectivePrerollBytes)) {
                underrunCount.addAndGet((underruns - lastSeenUnderruns).toLong())
                lastSeenUnderruns = underruns
                runCatching { track.pause() }
                armPreroll(track, reason = "underrun")
            }
        }
        // O AudioTrack é pequeno (ver [initialize]): o que não coube espera aqui e
        // entra assim que ele tocar um pouco. Antes o resto era descartado, ~130 ms
        // por vez, e o som saía picotado e fora de ordem. Quem limita o atraso é a
        // fila da [BoundedAudioDrain] (bufferMs), não este laço.
        val writeStartNs = System.nanoTime()
        var writtenBytes = 0
        var failure = 0
        while (writtenBytes < data.size) {
            applyPendingWirelessTarget(track)
            val n = track.write(
                data,
                writtenBytes,
                if (usesPreroll && prerolling) minOf(MediaPlaybackReserve.WRITE_CHUNK_BYTES, data.size - writtenBytes)
                    else data.size - writtenBytes,
                AudioTrack.WRITE_NON_BLOCKING,
            )
            if (n < 0) { failure = n; break }
            if (n > 0) {
                val offset = writtenBytes
                DebugAudioCapture.accepted(purpose, sampleRate, channelCount, data, offset, n)
                writtenBytes += n
                framesWritten.addAndGet(n.toLong() / (channelCount * 2))
                drain?.written(n) { trackFramesSinceFlush += n / (channelCount * 2) }
                echoReference?.append(data, offset, n, channelCount,
                    (trackFramesSinceFlush - headFrames(track)).coerceAtLeast(0), System.nanoTime(), echoGeneration)
                if (usesPreroll && prerolling) {
                    synchronized(prerollLock) {
                        prerollWritten += n
                        if (prerolling && reserveReady(track)) {
                            releasePreroll(track, "filled")
                        }
                    }
                }
            }
            if (writtenBytes >= data.size) break
            if (!active.get()) break
            // Track cheio acumulando: o resto do alvo junta na fila. Começa a tocar
            // quando track + fila + o que sobrou deste bloco chegarem ao alvo; se o
            // som parar antes, o prazo de [armPreroll] solta o que tiver.
            if (usesPreroll && prerolling) {
                synchronized(prerollLock) {
                    if (prerolling && reserveReady(track)) releasePreroll(track, "filled")
                }
            }
            if (!usesPreroll && (System.nanoTime() - writeStartNs) / 1_000_000 > maxPendingAudioMs) break
            try {
                Thread.sleep(if (usesPreroll) WRITE_RETRY_MS else 1L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        val writeMs = (System.nanoTime() - writeStartNs) / 1_000_000

        totalWriteCalls++
        if (writtenBytes < data.size) {
            val staleBytes = data.size - writtenBytes
            recordStaleDrop(
                chunks = 1,
                bytes = staleBytes,
                pendingBytes = drain?.pendingBytes ?: 0,
                source = "sink",
                nowNs = System.nanoTime(),
            )
        }
        val writeResult = if (failure < 0) failure else writtenBytes
        if (writeResult < 0) {
            DiagnosticLog.w("audio", "AudioTrack write failed: purpose=$purpose result=$writeResult")
        }
        flowWindow?.recordLevel(levelBytes(track))
        if (writeMs > maxWriteMs) maxWriteMs = writeMs
        if (writeMs > 60 && writtenBytes >= data.size) slowWriteCount++
        if (totalWriteCalls % 50 == 0L) {
            try {
                hwUnderrunCount = track.underrunCount.toLong()
            } catch (_: Exception) {}
        }
    }

    private fun recordStaleDrop(
        chunks: Int,
        bytes: Int,
        pendingBytes: Int,
        source: String,
        nowNs: Long,
    ) {
        if (bytes <= 0) return
        flowWindow?.recordDrop(bytes)
        staleBytesDropped.addAndGet(bytes.toLong())
        synchronized(dropStatsLock) {
            droppedChunksSinceLog += chunks
            droppedBytesSinceLog += bytes
            if (lastDropLogNs == 0L || nowNs - lastDropLogNs >= DROP_LOG_INTERVAL_NS) {
                val message = "Dropped stale PCM: purpose=$purpose source=$source " +
                    "chunks=$droppedChunksSinceLog bytes=$droppedBytesSinceLog " +
                    "pending=$pendingBytes latencyCapMs=$maxPendingAudioMs"
                Log.w(TAG, message)
                DiagnosticLog.w("audio", message)
                droppedChunksSinceLog = 0
                droppedBytesSinceLog = 0
                lastDropLogNs = nowNs
            }
        }
    }

    private fun retireDrain(reason: String) {
        synchronized(prerollLock) {
            prerolling = false
            prerollGeneration++
            prerollTimer?.cancel(false)
            prerollTimer = null
        }
        testHooks.retire()
        stopFlowSampler()
        val retiredDecoder = aacDecoder
        aacDecoder = null
        retiredDecoder?.let { DiagnosticLog.i("audio", "AAC input purpose=$purpose reason=$reason ${it.diagnosticSnapshot()}") }
        retiredDecoder?.stop()
        val retired = drain
        drain = null
        val result = if (retired != null) {
            retired.stopAndFlush()
        } else {
            audioTrack?.pause()
            audioTrack?.flush()
            resetTrackPosition()
            null
        }
        if (result != null && result.droppedBytes > 0) {
            staleBytesDropped.addAndGet(result.droppedBytes.toLong())
        }
        val message = "Audio stop applied: purpose=$purpose reason=$reason " +
            "generation=${result?.generation ?: -1} " +
            "droppedQueuedChunks=${result?.droppedChunks ?: 0} " +
            "droppedQueuedBytes=${result?.droppedBytes ?: 0} " +
            "aacRetired=${retiredDecoder != null} flushed=true"
        Log.i(TAG, message)
        DiagnosticLog.i("audio", message)
        dumpFlowWindow(reason)
    }

    /** Uma amostra por segundo enquanto o writer existe; o despejo é em [retireDrain]. */
    private fun startFlowSampler(track: AudioTrack) {
        val window = flowWindow ?: return
        flowSampler?.cancel(false)
        lastHeadFrames = headFrames(track)
        var samples = 0
        flowSampler = PREROLL_TIMER.scheduleAtFixedRate({
            runCatching {
                val head = headFrames(track)
                val played = ((head - lastHeadFrames) and 0xFFFFFFFFL) * channelCount * 2
                lastHeadFrames = head
                window.tick(playedBytes = played, levelBytes = levelBytes(track))
                if (++samples % 5 == 0 && purpose == AudioPurpose.MEDIA) {
                    aacDecoder?.let { DiagnosticLog.i("audio", "AAC input purpose=$purpose reason=periodic ${it.diagnosticSnapshot()}") }
                }
            }
        }, 1, 1, java.util.concurrent.TimeUnit.SECONDS)
    }

    private fun stopFlowSampler() {
        flowSampler?.cancel(false)
        flowSampler = null
    }

    private fun dumpFlowWindow(reason: String) {
        val window = flowWindow ?: return
        val bytesPerSecond = sampleRate.toLong() * channelCount * 2L
        val trackMs = if (bytesPerSecond > 0) trackActualBytes * 1000L / bytesPerSecond else 0
        window.drainLines(
            "Audio window: purpose=$purpose reason=$reason capMs=$maxPendingAudioMs " +
                "targetMs=$prerollMs trackMs=$trackMs"
        ).forEach { DiagnosticLog.i("audio", it) }
    }

    /** O flush zera a posição de toque; a contagem de escrita acompanha. */
    private fun resetTrackPosition() {
        echoReference?.reset(echoGeneration)
        trackFramesSinceFlush = 0L
        lastHeadFrames = 0L
        playbackProgress.reset()
    }

    private fun headFrames(track: AudioTrack): Long =
        runCatching { playbackProgress.sample(track.playbackHeadPosition) }.getOrElse { playbackProgress.current() }

    /** Som guardado agora: fila + o que está no AudioTrack ainda não tocado. */
    private fun inTrackBytes(track: AudioTrack): Long =
        (trackFramesSinceFlush - headFrames(track)).coerceAtLeast(0L) * channelCount * 2
    private fun levelBytes(track: AudioTrack): Long = if (wholeMediaBudget)
        drain?.totalPendingBytes ?: inTrackBytes(track)
        else inTrackBytes(track) + (drain?.pendingBytes ?: 0)
    internal val totalPendingAudioBytes: Long get() = audioTrack?.let(::levelBytes) ?: 0
    internal val musicRebuffers: Long get() = rebufferCount

    fun setVolume(volume: Float) {
        audioTrack?.setVolume(volume.coerceIn(0f, 1f))
    }

    /**
     * Feed an AAC-LC encoded frame. Creates an AacDecoder on first call
     * which decodes to PCM and routes through feedPcm().
     */
    fun feedAac(data: ByteArray) {
        if (!active.get()) return
        val existing = aacDecoder
        val decoder = if (existing != null) {
            existing
        } else {
            lateinit var decoder: AacDecoder
            decoder = AacDecoder(sampleRate, channelCount, maxPendingAudioMs) { pcm ->
                if (aacDecoder === decoder && active.get()) feedPcm(pcm)
            }
            aacDecoder = decoder
            decoder.start()
            Log.i(TAG, "$purpose: AAC decoder started (${sampleRate}Hz ${channelCount}ch)")
            decoder
        }
        decoder.queueAacFrame(data)
    }

    /** A sessão do `AudioTrack` com o reforço de volume preso; 0 sem. */
    private var boostSessionId = 0

    fun release() {
        synchronized(lifecycleLock) {
            if (released.getAndSet(true)) return@synchronized
            stop()
            aacDecoder?.stop()
            aacDecoder = null
            drain = null
            VolumeBoost.detach(boostSessionId)
            boostSessionId = 0
            audioTrack?.release()
            audioTrack = null
            Log.d(TAG, "$purpose released")
        }
    }

    val isActive: Boolean get() = active.get()
    internal val playbackHeadFrames: Long get() = audioTrack?.let(::headFrames) ?: 0L
    val pendingAudioBytes: Int get() = drain?.pendingBytes ?: 0
    val staleAudioBytesDropped: Long get() = staleBytesDropped.get()
    val ringBufferAvailable: Int get() = 0
    val ringBufferCapacity: Int get() = 0

    /**
     * How long this slot has been idle (no frames received) in ms.
     * Returns -1 if the slot is not active.
     */
    fun idleMs(): Long {
        if (!active.get()) return -1
        val now = System.nanoTime()
        val lastFeed = lastFeedTimeNs
        if (lastFeed > 0) return (now - lastFeed) / 1_000_000
        // Never received a frame — use start time
        val started = startedAtNs
        return if (started > 0) (now - started) / 1_000_000 else -1
    }

    private fun buildAudioAttributes(purpose: AudioPurpose): AudioAttributes {
        val usage = when (purpose) {
            AudioPurpose.MEDIA -> AudioAttributes.USAGE_MEDIA
            AudioPurpose.NAVIGATION -> AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE
            AudioPurpose.ASSISTANT -> AudioAttributes.USAGE_ASSISTANT
            AudioPurpose.PHONE_CALL -> AudioAttributes.USAGE_VOICE_COMMUNICATION
            AudioPurpose.ALERT -> AudioAttributes.USAGE_NOTIFICATION_RINGTONE
        }
        val contentType = when (purpose) {
            AudioPurpose.MEDIA -> AudioAttributes.CONTENT_TYPE_MUSIC
            AudioPurpose.PHONE_CALL -> AudioAttributes.CONTENT_TYPE_SPEECH
            AudioPurpose.ASSISTANT -> AudioAttributes.CONTENT_TYPE_SPEECH
            AudioPurpose.NAVIGATION -> AudioAttributes.CONTENT_TYPE_SPEECH
            AudioPurpose.ALERT -> AudioAttributes.CONTENT_TYPE_SONIFICATION
        }
        return AudioAttributes.Builder()
            .setUsage(usage)
            .setContentType(contentType)
            .build()
    }
}
