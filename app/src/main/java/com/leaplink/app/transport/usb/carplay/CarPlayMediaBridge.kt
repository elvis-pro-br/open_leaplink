package com.leaplink.app.transport.usb.carplay

import com.leaplink.app.audio.AudioFrame
import com.leaplink.app.audio.AudioPlayer
import com.leaplink.app.diagnostics.OalLog
import com.leaplink.app.transport.AudioPurpose
import com.leaplink.app.transport.usb.carplay.airplay.AudioCodecKind
import com.leaplink.app.transport.usb.carplay.airplay.AudioFormat
import com.leaplink.app.transport.usb.carplay.airplay.AudioStreamId
import com.leaplink.app.transport.usb.carplay.airplay.CarPlayCodecRecords
import com.leaplink.app.transport.usb.carplay.airplay.CarPlayMediaSink
import com.leaplink.app.transport.usb.carplay.airplay.VideoCodec
import com.leaplink.app.transport.usb.carplay.airplay.MicrophoneConfig
import com.leaplink.app.video.MediaCodecDecoder
import com.leaplink.app.video.VideoDecoder
import com.leaplink.app.video.VideoFrame
import com.leaplink.app.video.CarPlayVideoSession
import com.leaplink.app.video.CarPlayVideoSettings
import com.leaplink.app.video.DecoderState
import java.io.Closeable
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * A ponte entre o CarPlay e o pipeline de mídia que o LeapLink já tem.
 *
 * Esta classe é a decisão de projeto do item 3 em código: **não** portamos o
 * `CarPlayMediaEngine` do upstream. O decoder (`MediaCodecDecoder`, com
 * `SeedIdrPolicy`, `SurfaceRecoveryPolicy` e o perfil do C10) e o `AudioPlayer`
 * (com foco, propósitos e `AacDecoder`) já existem, já rodam no Android Auto e já
 * sobreviveram a testes de campo nesta central. O que o upstream tinha **além** do
 * decoder — e a revisão de 09/10 mostrou que fazia falta — entra aqui, do lado do
 * CarPlay, sem mexer no caminho do AA:
 *
 * 1. **avcC/hvcC → `csd-0` Annex B** ([CarPlayCodecRecords]).
 * 2. **Fila de vídeo com cadeia de referência** ([CarPlayVideoQueue]): a leitura do
 *    TCP não espera o codec, quadro velho não vai para a tela, e perda fecha a porta
 *    dos dependentes até o próximo ponto de entrada (IDR, e CRA/BLA no H.265).
 * 3. **Recuperação independente de tráfego.** O pedido de `forceKeyFrame` sai de um
 *    relógio próprio, não da chegada do próximo quadro: uma tela parada esperando
 *    exatamente o quadro que pediria a recuperação nunca se recuperaria.
 * 4. **Áudio por fluxo, não por propósito** (ver "Dono por propósito").
 * 5. **Bytes de áudio no formato do Android**: LPCM do CarPlay é L16 de rede
 *    (big-endian) e o `AudioTrack` quer little-endian — sem a troca, todo PCM sai
 *    como ruído alto; e o AAC é o quadro cru (ver `CarPlayCodecRecords.aacAccessUnit`).
 *
 * ## Dono por propósito
 *
 * O `AudioPlayer` tem **um** slot por [AudioPurpose]; o CarPlay pode ter mais de um
 * fluxo que cai no mesmo propósito (a música no 102 e um `100/media`, por exemplo).
 * A política é explícita: **o fluxo iniciado por último é o dono** do propósito, os
 * pacotes dos outros são descartados (e contados), e quando o dono para, o mais
 * recente que ainda vive reassume — com o formato **dele**, reabrindo o slot se a
 * taxa ou os canais mudam. Parar um fluxo que não é dono não solta o propósito de
 * ninguém. Mixar dois fluxos num slot não é opção: formatos diferentes no mesmo
 * `AudioTrack` são ruído.
 *
 * ## O atalho declarado
 *
 * `MediaCodecDecoder.setNegotiatedCodec` recebe o código de codec **do Android
 * Auto** (3 = H.264, 7 = H.265). Em vez de refatorar 1.300 linhas testadas em campo
 * para um enum neutro, esta ponte traduz o codec do CarPlay para aquele código.
 *
 * ## Threads
 *
 * As chamadas de [CarPlayMediaSink] chegam das threads de recepção dos fluxos. O
 * vídeo tem **um** dono do decoder: a thread `leaplink-carplay-video`, que vive do
 * primeiro uso até o [close]. Configuração (com o codec), quadros e pausa entram na
 * fila e ela os executa em ordem — a recepção nunca mexe no decoder (R2-07). Ela
 * também é o relógio da recuperação.
 *
 * ## Falha do decoder (R2-06)
 *
 * Uma exceção numa entrega não mata o worker: a cadeia é invalidada, a última
 * configuração é reaplicada e um quadro-chave é pedido. Se falhar
 * [MAX_CONSECUTIVE_VIDEO_FAILURES] vezes seguidas, é falha terminal: o vídeo
 * para e [onFatalVideoError] avisa o dono da sessão — nunca fica `PROJECTING` sem
 * consumidor.
 */
class CarPlayMediaBridge(
    private val decoder: VideoDecoder,
    private val audio: AudioPlayer,
    private val widthPixels: Int,
    private val heightPixels: Int,
    private val onDiagnostic: (String) -> Unit = {},
    /** Pede `forceKeyFrame` pelo canal de eventos; a sessão de mídia liga isto. */
    private val requestKeyFrame: () -> Boolean = { false },
    /** O primeiro quadro **desenhado** — não decifrado, não entregue: desenhado. */
    private val onFirstFrameRendered: () -> Unit = {},
    /** O decoder falhou de vez: o vídeo parou e não se recupera nesta sessão. */
    private val onFatalVideoError: (Throwable) -> Unit = {},
    private val nowNanos: () -> Long = System::nanoTime,
    /**
     * `false` nos testes: sem thread de vídeo, quem drena a fila e roda o relógio é
     * [pumpVideo], na thread do teste.
     */
    private val threaded: Boolean = true,
    /**
     * Um decodificador Opus por fluxo. As rotas de voz podem vir em Opus quando o
     * `/info` o anuncia (como no DiPlay); o reprodutor só toca PCM e AAC.
     */
    private val opusDecoderFactory: (AudioFormat) -> CarPlayOpusDecoder = { format ->
        MediaCodecOpusDecoder(format.sampleRate, format.channels, format.rtpClockRate)
    },
    private val onFatalAudioError: (Throwable) -> Unit = {},
    private val microphoneContext: android.content.Context? = null,
    private val wireless: Boolean = false,
    /** Snapshot for this session; changing the diagnostic switch never restarts live media. */
    private val smoothVideo: Boolean = CarPlayVideoSettings.smoothVideo.value,
) : CarPlayMediaSink, Closeable {

    /** O codec anunciado pelo fluxo de tela; só vale para a próxima configuração. */
    @Volatile private var codec: VideoCodec = VideoCodec.H264
    private val queue = CarPlayVideoQueue(nowNanos = nowNanos,
        maxFrames = if (wireless) CarPlayVideoQueue.WIRELESS_MAX_FRAMES else CarPlayVideoQueue.DEFAULT_MAX_FRAMES)
    private val videoReceived = AtomicLong()
    private var lastVideoReportNanos = nowNanos()
    private var lastVideoReceiveCount = 0L
    private var lastSurfaceSubmissionCount = (decoder as? MediaCodecDecoder)?.surfaceFramesSubmitted ?: 0L
    private val videoLock = Any()
    @Volatile private var videoThread: Thread? = null
    @Volatile private var videoActive = false
    @Volatile private var closing = false
    private val closed = AtomicBoolean(false)
    private val videoSession = CarPlayVideoSession(smoothVideo, com.leaplink.app.video.CarPlayVideoSettings.fps.value, wireless, nowNanos()) {
        closing || closed.get()
    }

    /** A última configuração aplicada, para reaplicar depois de uma falha do decoder. */
    @Volatile private var lastConfig: CarPlayVideoQueue.Item.Config? = null
    private var consecutiveVideoFailures = 0 // só o worker escreve
    private val videoFailures = AtomicLong()

    @Volatile private var lastKeyFrameRequestNanos = 0L
    @Volatile private var keyFrameRequested = false
    @Volatile private var awaitingFirstRender = false
    private var firstRenderSubmissionBaseline = 0L
    private val keyFrameRequests = AtomicLong()
    private val keyFrameRequestLock = Any()
    private val keyFrameTaskPending = AtomicBoolean(false)
    private val keyFrameExecutor = if (wireless && threaded) java.util.concurrent.Executors.newSingleThreadExecutor {
        Thread(it, "leaplink-carplay-video-recovery").apply { isDaemon = true }
    } else null
    private val videoTickNanos = if (wireless) WIRELESS_TICK_NANOS else TICK_NANOS

    // ---- vídeo ----

    override fun onVideoCodec(codec: VideoCodec) {
        // Só registra: quem aplica o codec ao decoder é o worker, junto da
        // configuração que o usa (R2-07).
        this.codec = codec
        onDiagnostic("carplay video codec=$codec")
    }

    override fun onVideoConfig(codecData: ByteArray) {
        val codec = this.codec
        val csd = CarPlayCodecRecords.codecSpecificData(codec, codecData)
        if (csd.isEmpty()) {
            onDiagnostic("carplay video config inválido codec=$codec bytes=${codecData.size}")
            return
        }
        onDiagnostic("carplay video config codec=$codec record=${codecData.size} csd=${csd.size}")
        // Novo fluxo: o retrato dos NAL recomeça.
        synchronized(nalHistogram) { nalHistogram.clear() }
        framesTraced = 0
        droppedWithoutEntry = 0
        videoActive = true
        queue.offerConfig(csd, codec)
        ensureWorker()
    }

    // Retrato dos NAL de cada fluxo, para o log (ver CarPlayCodecRecords.nalTypes).
    private val nalHistogram = sortedMapOf<Int, Int>()
    @Volatile private var framesTraced = 0
    @Volatile private var droppedWithoutEntry = 0

    override fun onVideoFrame(annexB: ByteArray, senderNanos: Long, arrivalNanos: Long) =
        onVideoPayload(com.leaplink.app.transport.usb.carplay.airplay.VideoPayload.of(annexB), senderNanos, arrivalNanos)

    /**
     * O quadro no array do pool (item 7 de docs/CABO-GC-USB-20261028.md): quadro comum vai para a
     * fila com o tamanho útil e volta ao pool depois do decoder ([process]) ou do descarte da fila.
     * Ponto de entrada ganha array exato: o decoder o guarda para repor a imagem.
     */
    override fun onVideoPayload(
        payload: com.leaplink.app.transport.usb.carplay.airplay.VideoPayload,
        senderNanos: Long,
        arrivalNanos: Long,
    ) {
        if (closing || closed.get()) {
            payload.release()
            return
        }
        videoReceived.incrementAndGet()
        videoSession.metrics.received(payload.length, arrivalNanos)
        val randomAccess = CarPlayCodecRecords.isRandomAccess(codec, payload.data, payload.length)
        val nanos = if (senderNanos > 0) senderNanos else arrivalNanos
        val frame = if (randomAccess || !payload.pooled) {
            val exact = payload.detach()
            CarPlayVideoQueue.Item.Frame(exact, randomAccess, nanos / 1_000_000L, arrivalNanos, senderNanos)
        } else {
            CarPlayVideoQueue.Item.Frame(payload.data, false, nanos / 1_000_000L, arrivalNanos, senderNanos,
                length = payload.length, payload = payload)
        }
        val annexB = frame.data
        val annexBSize = frame.length
        // Diagnóstico abaixo: só olha o quadro antes de a fila poder devolvê-lo ao pool.
        // Amostra os do começo e os que serão recusados por falta de ponto de entrada (só nessa espera).
        val traceTypes = if (framesTraced < TRACED_FRAMES || (!randomAccess && queue.awaitingRandomAccess))
            CarPlayCodecRecords.nalTypes(codec, annexB, size = annexBSize) else null
        val accepted = queue.offerFrame(frame)
        // Inspect startup and rejected frames; avoid allocating NAL lists on every healthy frame.
        if (traceTypes != null || !accepted) {
            val types = traceTypes ?: emptyList()
            synchronized(nalHistogram) { types.forEach { nalHistogram[it] = (nalHistogram[it] ?: 0) + 1 } }
            if (framesTraced < TRACED_FRAMES) {
                framesTraced++
                onDiagnostic("carplay video quadro #$framesTraced nal=$types bytes=$annexBSize entrada=$randomAccess")
            }
        }
        if (!accepted) {
            droppedWithoutEntry++
            if (droppedWithoutEntry % DROP_TRACE_EVERY == 0) {
                val histogram = synchronized(nalHistogram) { nalHistogram.toString() }
                onDiagnostic("carplay video sem ponto de entrada: descartados=$droppedWithoutEntry nalAmostrado(tipo=qtd)=$histogram")
            }
            maybeRequestKeyFrame("waiting-random-access")
        }
    }

    /**
     * O fluxo de tela acabou. Não toca no decoder daqui: a pausa entra na fila e o
     * dono a executa depois da entrega em curso — nunca em paralelo com ela.
     */
    override fun onVideoStopped() {
        onDiagnostic(
            "carplay video stream stopped dropped=${queue.droppedFrames} chainBreaks=${queue.chainBreaks} " +
                "maxAgeMs=${queue.maxObservedAgeMs} keyFrameRequests=${keyFrameRequests.get()} " +
                "decoderFailures=${videoFailures.get()}",
        )
        videoActive = false
        queue.offerPause()
        ensureWorker()
    }

    /** O worker é um só, do primeiro uso até o [close]. */
    private fun ensureWorker() {
        if (!threaded || closed.get()) return
        synchronized(videoLock) {
            if (videoThread != null) return
            videoThread = Thread({ runVideo() }, "leaplink-carplay-video").apply {
                isDaemon = true
                priority = Thread.MAX_PRIORITY - 1
                start()
            }
        }
    }

    private fun runVideo() {
        if (wireless) runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY) }
        try {
            while (!closed.get() && !Thread.currentThread().isInterrupted) {
                val item = queue.take(videoTickNanos)
                if (item != null) {
                    process(item)
                    // Fechando: a pausa final foi a última coisa a fazer no decoder.
                    if (closing && item is CarPlayVideoQueue.Item.Pause) return
                } else if (closing) {
                    return
                }
                tick()
            }
        } catch (_: InterruptedException) {
            // close()
        }
    }

    /**
     * Uma operação no decoder, sempre nesta thread. Uma exceção aqui não mata o
     * worker: ver "Falha do decoder" no KDoc da classe.
     */
    private fun process(item: CarPlayVideoQueue.Item) {
        try {
            deliver(item)
            consecutiveVideoFailures = 0
        } catch (error: Exception) {
            processFailed(item, error)
        } finally {
            // O decoder copia o quadro comum para o buffer dele antes de voltar: o array volta ao pool.
            (item as? CarPlayVideoQueue.Item.Frame)?.release()
        }
    }

    private fun processFailed(item: CarPlayVideoQueue.Item, error: Exception) {
        run {
            if (item is CarPlayVideoQueue.Item.Pause) {
                // Pausar falhando não tem o que recuperar: o fluxo já acabou.
                onDiagnostic("carplay video pause failed failureClass=${error.javaClass.simpleName}")
                return
            }
            val total = videoFailures.incrementAndGet()
            videoSession.metrics.recovery()
            consecutiveVideoFailures++
            OalLog.w(TAG, "carplay video decoder failure #$total (seguidas=$consecutiveVideoFailures) " +
                "item=${item.javaClass.simpleName} failureClass=${error.javaClass.simpleName}")
            if (consecutiveVideoFailures >= MAX_CONSECUTIVE_VIDEO_FAILURES) {
                videoActive = false
                onDiagnostic("carplay video decoder falhou de vez; avisando a sessão")
                runCatching { onFatalVideoError(error) }
                return
            }
            // Recupera: a cadeia que o decoder tinha acabou; a configuração volta e um
            // ponto de entrada é pedido.
            queue.invalidateChain()
            lastConfig?.let { queue.offerConfig(it.data, it.codec) }
            maybeRequestKeyFrame("decoder-error")
        }
    }

    private fun deliver(item: CarPlayVideoQueue.Item) {
        if ((closing || closed.get()) && item !is CarPlayVideoQueue.Item.Pause) return
        when (item) {
            is CarPlayVideoQueue.Item.Config -> {
                val aaType = if (item.codec == VideoCodec.H265) AA_CODEC_H265 else AA_CODEC_H264
                // Ver "O atalho declarado" no KDoc da classe.
                (decoder as? MediaCodecDecoder)?.apply {
                    beginCarPlayVideo(videoSession)
                    setNegotiatedCodec(aaType)
                }
                lastConfig = item
                awaitingFirstRender = true
                firstRenderSubmissionBaseline = (decoder as? MediaCodecDecoder)?.surfaceFramesSubmitted ?: 0L
                decoder.onFrame(
                    VideoFrame(
                        width = widthPixels,
                        height = heightPixels,
                        ptsMs = 0,
                        flags = VideoFrame.FLAG_CODEC_CONFIG,
                        data = item.data,
                    ),
                )
                if (decoder.decoderState.value == DecoderState.ERROR) {
                    throw IllegalStateException("CarPlay video decoder configuration failed")
                }
            }
            is CarPlayVideoQueue.Item.Frame -> decoder.onFrame(
                VideoFrame(
                    width = widthPixels,
                    height = heightPixels,
                    ptsMs = item.ptsMs,
                    flags = if (item.randomAccess) VideoFrame.FLAG_KEYFRAME else 0,
                    data = item.data,
                    arrivalNanos = item.arrivalNanos,
                    senderNanos = item.senderNanos,
                    length = item.length,
                ),
            )
            CarPlayVideoQueue.Item.Pause -> decoder.pause()
        }
    }

    /** Só para testes ([threaded] = `false`): entrega o que está na fila e roda o relógio. */
    internal fun pumpVideo() {
        while (true) {
            val item = queue.take(0L) ?: break
            process(item)
        }
        tick()
    }

    /**
     * O relógio da recuperação: roda a cada [TICK_NANOS] com ou sem quadro chegando.
     * Pede IDR se o decoder ou a fila esperam um, e anuncia o primeiro quadro na tela.
     */
    private fun tick() {
        if (!videoActive || closed.get()) return
        val now = nowNanos()
        if (videoSession.takeCodecRecovery()) {
            videoSession.metrics.recovery()
            queue.invalidateChain()
            lastConfig?.let { queue.offerConfig(it.data, it.codec) }
            maybeRequestKeyFrame("codec-recovery")
        }
        if (now - lastVideoReportNanos >= 5_000_000_000L) {
            val received = videoReceived.get()
            val submitted = (decoder as? MediaCodecDecoder)?.surfaceFramesSubmitted ?: 0L
            val elapsedMs = (now - lastVideoReportNanos) / 1_000_000L
            onDiagnostic("carplay video window wireless=$wireless windowMs=$elapsedMs " +
                "received=${received - lastVideoReceiveCount} surfaceSubmitted=${submitted - lastSurfaceSubmissionCount} " +
                "queued=${queue.pendingItems} dropped=${queue.droppedFrames} capacityBreaks=${queue.capacityBreaks} " +
                "ageBreaks=${queue.ageBreaks} decoderBreaks=${queue.decoderBreaks} resetDrops=${queue.resetDrops} " +
                "waitingDrops=${queue.waitingForKeyFrameDrops} maxAgeMs=${queue.maxObservedAgeMs} " +
                "keyFrameRequests=${keyFrameRequests.get()}")
            lastVideoReportNanos = now
            lastVideoReceiveCount = received
            lastSurfaceSubmissionCount = submitted
        }
        videoSession.metrics.report(now)?.let(onDiagnostic)
        when {
            // Com a tela fora o quadro-chave é descartado: o C10 pediu 42 em 48 s com o
            // LeapLink em segundo plano (23/10/2026). Na volta, a troca de superfície
            // já pede um (RESUME_AND_REQUEST_KEYFRAME), e esse sai na hora.
            decoder.isInputPaused -> Unit
            decoder.needsKeyframe.value -> maybeRequestKeyFrame("decoder")
            queue.awaitingRandomAccess -> maybeRequestKeyFrame("queue")
        }
        val mediaCodec = decoder as? MediaCodecDecoder
        if (awaitingFirstRender && mediaCodec != null && mediaCodec.hasRenderedFrame &&
            mediaCodec.surfaceFramesSubmitted > firstRenderSubmissionBaseline) {
            awaitingFirstRender = false
            onDiagnostic("carplay video first frame rendered")
            runCatching { onFirstFrameRendered() }
        }
    }

    /**
     * Um pedido por segundo, no máximo: insistir mais rápido não produz quadro, só log.
     * O primeiro sai na hora — atrasar a recuperação inicial seria tela preta gratuita.
     */
    private fun maybeRequestKeyFrame(reason: String) {
        val now = nowNanos()
        synchronized(keyFrameRequestLock) {
            if (closed.get() || closing || keyFrameTaskPending.get()) return
            if (keyFrameRequested && now - lastKeyFrameRequestNanos < KEY_FRAME_REQUEST_INTERVAL_NANOS) return
            keyFrameRequested = true
            lastKeyFrameRequestNanos = now
            if (keyFrameExecutor != null) keyFrameTaskPending.set(true)
        }
        val send = {
            if (!closed.get() && !closing) {
                val sent = runCatching { requestKeyFrame() }.getOrDefault(false)
                val count = keyFrameRequests.incrementAndGet()
                onDiagnostic("carplay video forceKeyFrame reason=$reason sent=$sent count=$count")
            }
        }
        val executor = keyFrameExecutor
        if (executor == null) send()
        else runCatching { executor.execute {
            try { send() } finally { keyFrameTaskPending.set(false) }
        } }.onFailure { keyFrameTaskPending.set(false) }
    }

    // ---- áudio ----

    private class AudioStreamState(
        val id: AudioStreamId,
        val purpose: AudioPurpose,
        val format: AudioFormat,
        val startedOrder: Long,
        /** Só nos fluxos Opus; liberado quando o fluxo para. */
        val opus: CarPlayOpusDecoder? = null,
        /** Só nos fluxos ALAC (cabo, experimental); liberado quando o fluxo para. */
        val alac: AlacDecoderNative? = null,
    ) {
        var callMode: java.io.Closeable? = null
        var dropped = 0L
    }

    private val audioLock = Any()
    private val audioStreams = HashMap<AudioStreamId, AudioStreamState>()
    private val purposeOwner = HashMap<AudioPurpose, AudioStreamState>()
    /**
     * Qual fluxo o slot de cada propósito está tocando agora. Continuidade é
     * **o mesmo fluxo** — não "mesma taxa e canais" (R2-05): AAC 48 kHz estéreo
     * seguido de LPCM 48 kHz estéreo de outro fluxo deixava o decoder AAC e o buffer
     * do primeiro vivos no slot.
     */
    private val openPurposeFor = HashMap<AudioPurpose, AudioStreamState>()
    private var audioInitialized = false
    private var audioOrder = 0L
    private var microphoneOwner: AudioStreamId? = null
    private var microphone: CarPlayMicrophoneUplink? = null
    private val microphoneStartLock = Any()

    override fun onMicrophoneStarted(id: AudioStreamId, config: MicrophoneConfig) {
        synchronized(microphoneStartLock) {
            val old = synchronized(audioLock) {
                if (closed.get() || closing || audioStreams[id] == null) return
                microphone.also { microphone = null; microphoneOwner = null }
            }
            old?.close()
            // Do not block all output streams on a recorder's native teardown.
            if (old != null && !old.awaitStopped(400)) {
                onDiagnostic("carplay mic start deferred type=${config.audioType} reason=previous-capture-still-closing")
                return
            }
            synchronized(audioLock) {
                if (closed.get() || closing || audioStreams[id] == null) return
                microphoneOwner = id
                microphone = CarPlayMicrophoneUplink(config, onDiagnostic, microphoneContext,
                    audio.callEchoReference.takeIf { config.audioType.equals("telephony", ignoreCase = true) })
            }
        }
    }

    override fun onAudioStarted(id: AudioStreamId, format: AudioFormat, firstSample: Int) {
        val purpose = purposeFor(id)
        synchronized(audioLock) {
            if (closed.get() || closing) return
            lateinit var state: AudioStreamState
            val opus = if (format.codec == AudioCodecKind.OPUS) {
                try {
                    if (!threaded) opusDecoderFactory(format) else QueuedCarPlayOpusDecoder(
                        factory = { opusDecoderFactory(format) },
                        onPcm = { pcm -> synchronized(audioLock) {
                            if (!closed.get() && !closing && audioStreams[id] === state &&
                                purposeOwner[purpose] === state && openPurposeFor[purpose] === state) {
                                if (purpose == AudioPurpose.PHONE_CALL) com.leaplink.app.audio.CallAudioCapture.received(format.sampleRate, format.channels, pcm)
                                audio.onAudioFrame(AudioFrame(AudioFrame.DIRECTION_PLAYBACK, purpose,
                                    format.sampleRate, format.channels, pcm, isAac = false))
                            }
                        } },
                        onFailure = { error ->
                            onDiagnostic("carplay audio Opus falhou id=${describe(id)} failureClass=${error.javaClass.simpleName}")
                            val wasCurrent = synchronized(audioLock) {
                                if (!closed.get() && !closing && audioStreams[id] === state) {
                                    onAudioStopped(id)
                                    true
                                } else false
                            }
                            if (wasCurrent) runCatching { onFatalAudioError(error) }
                        },
                    )
                } catch (error: Exception) {
                    onDiagnostic("carplay audio Opus sem decodificador (${error.javaClass.simpleName}); fluxo ignorado id=${describe(id)}")
                    return
                }
            } else null
            val alac = if (format.codec == AudioCodecKind.ALAC) {
                AlacDecoderNative.create(format.framesPerPacket, format.sampleRate, format.channels) ?: run {
                    onDiagnostic("carplay audio ALAC sem decodificador; fluxo ignorado id=${describe(id)} spf=${format.framesPerPacket}")
                    return
                }
            } else null
            if (!audioInitialized) {
                audio.initialize()
                audioInitialized = true
            }
            state = AudioStreamState(id, purpose, format, ++audioOrder, opus, alac)
            audioStreams.put(id, state)?.let { old ->
                runCatching { old.opus?.close() }; runCatching { old.alac?.close() }; runCatching { old.callMode?.close() }
            }
            val previous = purposeOwner[purpose]
            purposeOwner[purpose] = state
            onDiagnostic(
                "carplay audio start id=${describe(id)} purpose=$purpose codec=${format.codec} " +
                    "rate=${format.sampleRate} channels=${format.channels} firstSample=$firstSample" +
                    (previous?.let { " replacesOwner=${describe(it.id)}" } ?: ""),
            )
            openPurposeFor(state)
        }
    }

    override fun onAudioPacket(id: AudioStreamId, format: AudioFormat, payload: ByteArray, sample: Int) {
        // Conferir o dono e entregar sob a mesma trava: uma entrega já em curso não
        // cruza a troca de dono do propósito (R2-04).
        synchronized(audioLock) {
            if (closed.get() || closing) return
            val state = audioStreams[id] ?: return
            if (purposeOwner[state.purpose] !== state || openPurposeFor[state.purpose] !== state) {
                if (state.dropped++ == 0L) {
                    onDiagnostic("carplay audio not owner; packets dropped id=${describe(id)} purpose=${state.purpose}")
                }
                return
            }
            val data = when (state.format.codec) {
                AudioCodecKind.AAC_LC -> CarPlayCodecRecords.aacAccessUnit(payload)
                AudioCodecKind.LPCM -> swapToLittleEndian16(payload)
                AudioCodecKind.ALAC -> state.alac?.decode(payload)?.also {
                    if (it.isEmpty() && state.dropped++ == 0L) {
                        onDiagnostic("carplay audio ALAC decode falhou id=${describe(id)} bytes=${payload.size}")
                    }
                } ?: return
                // O MediaCodec já devolve PCM 16 bits little-endian.
                AudioCodecKind.OPUS -> state.opus?.let { decoder ->
                    try {
                        decoder.decode(payload, sample)
                    } catch (error: Exception) {
                        if (state.dropped++ == 0L) {
                            onDiagnostic("carplay audio Opus decode falhou id=${describe(id)} failureClass=${error.javaClass.simpleName}")
                        }
                        return
                    }
                } ?: return
            }
            if (data.isEmpty()) return
            if (state.purpose == AudioPurpose.PHONE_CALL && state.format.codec != AudioCodecKind.AAC_LC)
                com.leaplink.app.audio.CallAudioCapture.received(state.format.sampleRate, state.format.channels, data)
            audio.onAudioFrame(
                AudioFrame(
                    direction = AudioFrame.DIRECTION_PLAYBACK,
                    purpose = state.purpose,
                    sampleRate = state.format.sampleRate,
                    channels = state.format.channels,
                    data = data,
                    isAac = state.format.codec == AudioCodecKind.AAC_LC,
                ),
            )
        }
    }

    override fun onMediaTrackChanged() {
        synchronized(audioLock) {
            if (!wireless || closing || closed.get() || purposeOwner[AudioPurpose.MEDIA] == null ||
                purposeOwner[AudioPurpose.MEDIA]?.id?.type == 103) return
            val target = com.leaplink.app.audio.CarPlayWirelessAudioSettings.targetMs
            audio.onWirelessCarPlayTrackChanged(target)
            onDiagnostic("carplay wireless music track changed targetMs=$target capMs=" +
                com.leaplink.app.audio.CarPlayWirelessAudioSettings.MAX_PENDING_MS)
        }
    }

    override fun onAudioStopped(id: AudioStreamId) {
        synchronized(audioLock) {
            if (microphoneOwner == id) {
                closeMicrophone()
            }
            val state = audioStreams.remove(id) ?: return
            state.opus?.let { runCatching { it.close() } }
            state.alac?.let { runCatching { it.close() } }
            try {
                stopAudioStream(state)
            } finally {
                // Por último: com o som da ligação parado e o microfone liberado.
                runCatching { state.callMode?.close() }
            }
        }
    }

    /**
     * Fecha o microfone sem esperar o gravador (sob a trava do áudio, não segura os
     * outros fluxos). O modo de ligação é contado por donos: o do microfone só sai
     * depois que o gravador foi liberado, então o modo não volta ao normal antes disso.
     */
    private fun closeMicrophone() {
        val uplink = microphone ?: return
        microphone = null; microphoneOwner = null
        uplink.close()
    }

    private fun stopAudioStream(state: AudioStreamState) {
        onDiagnostic(
            "carplay audio stop id=${describe(state.id)} purpose=${state.purpose} droppedAsNonOwner=${state.dropped}",
        )
        if (purposeOwner[state.purpose] !== state) return
        // O dono saiu: o mais recente que ainda vive no mesmo propósito reassume.
        val heir = audioStreams.values
            .filter { it.purpose == state.purpose }
            .maxByOrNull { it.startedOrder }
        if (heir == null) {
            purposeOwner.remove(state.purpose)
            openPurposeFor.remove(state.purpose)
            audio.stopPurpose(state.purpose)
        } else {
            purposeOwner[state.purpose] = heir
            onDiagnostic("carplay audio owner handed back id=${describe(heir.id)} purpose=${heir.purpose}")
            openPurposeFor(heir)
        }
    }

    /**
     * Abre o slot do propósito para [state]. Se ele estava tocando **outro** fluxo —
     * mesmo com taxa e canais iguais —, para antes: o `stopPurpose` aposenta o decoder
     * AAC e esvazia o buffer do dono anterior, e nada dele toca depois da troca.
     */
    private fun openPurposeFor(state: AudioStreamState) {
        val current = openPurposeFor[state.purpose]
        if (current === state) return
        if (current != null) audio.stopPurpose(state.purpose)
        if (state.purpose == AudioPurpose.MEDIA) {
            if (state.id.type == 103) audio.setMainBufferedCarPlayMedia()
            else if (wireless) audio.setWirelessCarPlayMedia(com.leaplink.app.audio.CarPlayWirelessAudioSettings.targetMs)
            // Cabo (canal 100): alvo salvo do CarPlay por cabo, perfil de cabo (28/10/2026).
            else audio.setWiredMedia(com.leaplink.app.audio.CarPlayWiredAudioSettings.targetMs)
        }
        if (state.purpose == AudioPurpose.PHONE_CALL && state.callMode == null)
            state.callMode = com.leaplink.app.audio.CallCommunicationMode.acquire(microphoneContext, onDiagnostic)
        audio.startPurpose(state.purpose, state.format.sampleRate, state.format.channels)
        openPurposeFor[state.purpose] = state
    }

    /**
     * Encerra tudo o que esta ponte abriu. Idempotente; chamado pela pilha quando a
     * sessão com fio termina. Não solta o `AudioPlayer` — ele é do app, não do CarPlay.
     */
    override fun close() {
        if (closed.get() || closing) return
        // O dono do decoder faz a última coisa: a pausa, depois do que estiver em
        // curso. Só então a fila fecha.
        closing = true
        keyFrameExecutor?.shutdownNow()
        videoActive = false
        queue.offerPause()
        val worker = synchronized(videoLock) { videoThread }
        if (worker == null) {
            if (!threaded) pumpVideo()
        } else if (worker !== Thread.currentThread()) {
            try {
                worker.join(VIDEO_JOIN_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            if (worker.isAlive) {
                // Uma entrega presa (chamada nativa que não responde) não é prova de
                // saída: o worker fica registrado como aposentado e o log diz.
                OalLog.w(TAG, "carplay video worker still alive after ${VIDEO_JOIN_MS}ms; retiring it")
                worker.interrupt()
            }
        }
        closed.set(true)
        queue.close()
        (decoder as? MediaCodecDecoder)?.endCarPlayVideo(videoSession)
        videoSession.metrics.report(nowNanos(), force = true)?.let(onDiagnostic)
        synchronized(audioLock) {
            for (purpose in openPurposeFor.keys.toList()) audio.stopPurpose(purpose)
            closeMicrophone()
            openPurposeFor.clear()
            purposeOwner.clear()
            audioStreams.values.forEach { state ->
                runCatching { state.opus?.close() }; runCatching { state.alac?.close() }; runCatching { state.callMode?.close() }
            }
            audioStreams.clear()
        }
    }

    /** O worker de vídeo ainda está vivo (para o log e os testes). */
    internal val videoWorkerAlive: Boolean get() = synchronized(videoLock) { videoThread }?.isAlive == true

    /** Timing of a successful HID write; correlated only with the next received frame. */
    internal fun onTouchSent(startNs: Long, endNs: Long) {
        if (!closing && !closed.get()) videoSession.metrics.touchSent(startNs, endNs)
    }

    private fun describe(id: AudioStreamId) = "${id.type}/${id.audioType}"

    internal companion object {
        private const val TAG = "CarPlayMedia"
        /** Quadros de cada fluxo com os tipos de NAL no log. */
        private const val TRACED_FRAMES = 20
        /** A cada quantos descartes sem ponto de entrada o retrato dos NAL vai ao log. */
        private const val DROP_TRACE_EVERY = 100
        const val AA_CODEC_H264 = 3
        const val AA_CODEC_H265 = 7
        const val STREAM_TYPE_MAIN_HIGH_AUDIO = 102
        const val KEY_FRAME_REQUEST_INTERVAL_NANOS = 1_000_000_000L
        val TICK_NANOS: Long = TimeUnit.MILLISECONDS.toNanos(250)
        val WIRELESS_TICK_NANOS: Long = TimeUnit.MILLISECONDS.toNanos(50)
        const val VIDEO_JOIN_MS = 1_000L

        /** Falhas seguidas do decoder antes de desistir do vídeo desta sessão. */
        const val MAX_CONSECUTIVE_VIDEO_FAILURES = 5

        /**
         * O mapa de rota do áudio, alinhado ao `AudioChannelMapper` do upstream (modo
         * barramento automotivo, que é o da central):
         *
         * - `telephony` → chamada; `speechrecognition` → assistente;
         * - `media` e `compatibility` → mídia;
         * - `alert` → alerta;
         * - `default` → **navegação**. É por ele que a voz do Mapas chega. Mandá-lo
         *   para mídia (como o porte fazia) dividia o slot com a música do 102 e
         *   tirava a orientação da rota de navegação da central.
         * - desconhecido: o 102 é música; o resto, navegação — como o upstream.
         */
        internal fun purposeFor(id: AudioStreamId): AudioPurpose = when (id.audioType.lowercase()) {
            "telephony" -> AudioPurpose.PHONE_CALL
            "speechrecognition" -> AudioPurpose.ASSISTANT
            "media", "compatibility" -> AudioPurpose.MEDIA
            "alert" -> AudioPurpose.ALERT
            "default", "guidance", "navigation" -> AudioPurpose.NAVIGATION
            else -> if (id.type == STREAM_TYPE_MAIN_HIGH_AUDIO) AudioPurpose.MEDIA else AudioPurpose.NAVIGATION
        }

        /**
         * LPCM do CarPlay é L16 de rede (big-endian), como o upstream trata
         * (`byteSwapS16`); o `AudioTrack` PCM_16BIT quer a ordem nativa (little-endian).
         * Troca no lugar: o payload já é cópia própria deste pacote. Um byte ímpar no
         * fim é metade de amostra e sai.
         */
        internal fun swapToLittleEndian16(payload: ByteArray): ByteArray {
            val even = payload.size and 1.inv()
            var index = 0
            while (index < even) {
                val high = payload[index]
                payload[index] = payload[index + 1]
                payload[index + 1] = high
                index += 2
            }
            return if (even == payload.size) payload else payload.copyOf(even)
        }
    }
}
