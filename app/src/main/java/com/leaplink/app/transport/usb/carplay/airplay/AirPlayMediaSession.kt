package com.leaplink.app.transport.usb.carplay.airplay

import com.leaplink.app.diagnostics.OalLog
import com.leaplink.app.transport.usb.carplay.network.TcpLiveness
import java.io.Closeable
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * O que a central faz com a mídia que chega do iPhone.
 *
 * É a **costura** entre o protocolo e o LeapLink: do lado de cá só há AirPlay; do
 * lado de lá, o `MediaCodecDecoder` e o `AudioPlayer` que já existem e já estão
 * ajustados neste C10 (ver `CarPlayMediaBridge`). O protocolo nunca fala de
 * `Surface`, `AudioTrack` ou DPI, e a central nunca fala de RTP ou ChaCha.
 *
 * Toda chamada chega de uma thread de recepção própria (uma por fluxo), nunca da
 * principal. Implementações não podem bloquear por muito tempo.
 *
 * Cada fluxo de áudio é identificado por [AudioStreamId] — tipo **e** `audioType` —,
 * porque vários fluxos simultâneos podem dividir o tipo 100 (música, orientação e
 * Siri, por exemplo). Quem decide o que fazer com dois fluxos que caem na mesma rota
 * é a implementação (ver "Dono por propósito" no `CarPlayMediaBridge`).
 */
interface CarPlayMediaSink {
    /** H.264 ou H.265, antes do primeiro `onVideoConfig`. */
    fun onVideoCodec(codec: VideoCodec) {}

    /** O avcC/hvcC: vira `csd-0` do MediaCodec. */
    fun onVideoConfig(codecData: ByteArray) {}

    /**
     * Um quadro já decifrado e em Annex B. [senderNanos] é o tempo do iPhone (do
     * cabeçalho do quadro) e [arrivalNanos] o `System.nanoTime()` de quando o corpo
     * terminou de chegar.
     */
    fun onVideoFrame(annexB: ByteArray, senderNanos: Long, arrivalNanos: Long) {}
    /**
     * O quadro em array do pool: quem sobrescreve fica com ele e chama [VideoPayload.release].
     * O padrão copia para [onVideoFrame].
     */
    fun onVideoPayload(payload: VideoPayload, senderNanos: Long, arrivalNanos: Long) =
        onVideoFrame(payload.detach(), senderNanos, arrivalNanos)

    /** O fluxo de tela caiu (TEARDOWN, fim do socket ou sessão encerrada). */
    fun onVideoStopped() {}

    /** O primeiro pacote decifrado do fluxo [id]; [firstSample] é o timestamp RTP dele. */
    fun onAudioStarted(id: AudioStreamId, format: AudioFormat, firstSample: Int) {}

    /**
     * Payload RTP já decifrado, sem o cabeçalho, como o iPhone o mandou: quadro AAC-LC
     * cru, ou LPCM L16 **big-endian**, conforme [format]. [sample] é o timestamp RTP.
     * O array é do receptor: pode ser alterado no lugar.
     */
    fun onAudioPacket(id: AudioStreamId, format: AudioFormat, payload: ByteArray, sample: Int) {}

    fun onAudioStopped(id: AudioStreamId) {}
    /** The retained NowPlaying item changed; artwork/progress updates do not trigger this. */
    fun onMediaTrackChanged() {}
    fun onMicrophoneStarted(id: AudioStreamId, config: MicrophoneConfig) {}
}

/**
 * Quem é a sessão de mídia **dona** do sink agora.
 *
 * O listener de controle aceita várias conexões, e cada uma que conclui o
 * pair-verify ganha uma [AirPlayMediaSession] — mas só uma pode falar com o decoder
 * e o `AudioPlayer`. A posse é tomada na primeira `SETUP` (é ela que diz "esta é a
 * sessão que vai tocar"), e a dona anterior, se houver, é aposentada: fecha os
 * fluxos e não entrega mais nada. Toda entrega ao sink confere a posse antes.
 */
class CarPlayMediaOwnership {
    private val owner = AtomicReference<AirPlayMediaSession?>()

    /**
     * A trava de entrega de vídeo é **do sink**, não de cada sessão: uma entrega da
     * dona aposentada que já passou da conferência termina antes de a nova dona
     * entregar a primeira configuração.
     */
    internal val videoDeliveryLock = Any()

    /**
     * O mesmo para o áudio (R2-04): conferir a posse e entregar ao sink são um passo
     * só, e a aposentadoria toma esta trava para avisar o sink do fim dos fluxos da
     * dona antiga sem que uma entrega dela cruze a troca.
     */
    internal val audioDeliveryLock = Object()
    /** Guarded by audioDeliveryLock; a late buffered closer cannot stop a newer renderer. */
    internal var bufferedRendererOwner: Any? = null

    fun owns(session: AirPlayMediaSession): Boolean = owner.get() === session

    /** Devolve a dona anterior (que quem chama deve aposentar), ou `null`. */
    internal fun claim(session: AirPlayMediaSession): AirPlayMediaSession? {
        val previous = owner.getAndSet(session)
        return previous?.takeIf { it !== session }
    }

    /** Solta a posse se [session] ainda for a dona. `true` se era. */
    internal fun release(session: AirPlayMediaSession): Boolean = owner.compareAndSet(session, null)

    val current: AirPlayMediaSession? get() = owner.get()
}

/** O que a pilha precisa saber da metade de mídia — tudo opcional. */
interface CarPlayMediaEvents {
    fun onMediaOwnershipAcquired(session: AirPlayMediaSession) {}
    /** Event channel authenticated and ready for resource requests. */
    fun onEventChannelReady(session: AirPlayMediaSession) {}
    fun onAudioStreamOpened(session: AirPlayMediaSession, id: AudioStreamId) {}
    fun onAudioFirstPacket(session: AirPlayMediaSession, id: AudioStreamId) {}
    /** Authenticated ingress time, independent of decoder/renderer queues. */
    fun onMediaPacket(session: AirPlayMediaSession, arrivalNanos: Long) {}
    /** A previously authenticated buffered frame was scheduled for playback, not newly received. */
    fun onBufferedAudioProgress(session: AirPlayMediaSession, playbackNanos: Long) {}
    /** `RECORD` recebido: o iPhone negociou e vai começar a mandar mídia. */
    fun onRecord(session: AirPlayMediaSession) {}

    /** Um `POST /command` do telefone, já decodificado. */
    fun onPhoneCommand(session: AirPlayMediaSession, type: String, params: Map<String, Any?>) {}

    /**
     * A sessão fechou. [cause] `null` é fechamento ordenado (TEARDOWN de tudo, o
     * controle fechou, ou a pilha mandou); não-nulo é perda: canal de eventos caiu,
     * tela caiu sem TEARDOWN. [wasOwner] diz se ela era a dona da mídia.
     */
    fun onClosed(session: AirPlayMediaSession, cause: Throwable?, wasOwner: Boolean) {}
}

/** A tela caiu sem TEARDOWN: o par sumiu ou o fluxo quebrou. */
class ScreenStreamLostException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** O canal de eventos (toque, comandos, `forceKeyFrame`) caiu. */
class EventChannelLostException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * A metade de mídia da sessão AirPlay — tela principal, vídeo e áudio,
 * por cabo ou sem fio.
 *
 * Entra pelo gancho `mediaFactory` da [AirPlayControlSession]: o canal de controle
 * continua sendo dono do pareamento, da cifra e do `/auth-setup`, e manda para cá o
 * que é de mídia — `SETUP`, `RECORD`, `TEARDOWN`, `/feedback`, `/command`.
 *
 * ## O que a primeira `SETUP` negocia, e a segunda abre
 *
 * O iPhone manda **duas** famílias de `SETUP`. A primeira não tem `streams`: ela
 * troca as portas de **tempo** (NTP) e de **eventos**, e a lista de recursos. A
 * segunda traz `streams`, e é aí que cada fluxo ganha uma porta nossa. Responder a
 * primeira com `streams` vazio faz o iPhone desistir sem pedir vídeo.
 *
 * ## Capacidade verdadeira
 *
 * O fluxo de áudio só ganha porta se o formato escolhido for um que a central toca
 * **e** que o perfil anunciou ([AirPlayAudioProfile]). Formato desconhecido, ou fora
 * do anúncio, é recusado no SETUP — devolver porta e descartar depois é silêncio com
 * sessão "saudável".
 *
 * ## Posse e geração
 *
 * Só a dona ([CarPlayMediaOwnership]) entrega ao sink, e só o fluxo **atual** de
 * cada tipo entrega: a thread de uma tela substituída pode ainda estar no meio de
 * uma entrega quando a nova começa. A conferência e a entrega acontecem sob a mesma
 * trava de vídeo, então uma entrega velha nunca intercala com a nova.
 *
 * ## `/feedback`
 *
 * Com áudio negociado, o `/feedback` devolve por fluxo a taxa, o
 * `streamConnectionID`, o tempo NTP sincronizado e o `sampleTime` estimado do que
 * está tocando (do primeiro sample, pelo tempo decorrido, menos a latência
 * declarada) — como o `CarPlayMediaEngine.onFeedback` do upstream. Sem áudio, 200
 * vazio.
 *
 * ## O que este recorte deliberadamente não faz
 *
 * A segunda tela (`altScreen`, 111) só como sondagem ([CarPlayClusterProbe]); vídeo no carro fica fora. Main Buffered Audio é opcional;
 * microfone depende das capacidades anunciadas pela plataforma.
 *
 * ## O túnel iAP (fluxo 130)
 *
 * O `iAPChannel` **é** habilitado, como no DiPlay, inclusive no cabo: o iPhone abre
 * então um fluxo de dados (tipo 130, `clientTypeUUID` do iAP) e manda por ele o iAP2.
 * No cabo o iAP2 de verdade já corre pelo carkit, então aqui o túnel só é aceito e
 * consumido, como o upstream faz (`onIapMessage` vazio). Até 11/10 o LeapLink recusava
 * o recurso, e essa era uma das diferenças com o DiPlay numa sessão em que o iPhone
 * não abriu nenhum fluxo de áudio no C10.
 */
class AirPlayMediaSession(
    private val config: AirPlayConfig,
    private val sharedSecret: ByteArray,
    private val peerAddress: InetAddress?,
    private val sink: CarPlayMediaSink,
    private val onDiagnostic: (String) -> Unit = {},
    private val events: CarPlayMediaEvents = object : CarPlayMediaEvents {},
    private val ownership: CarPlayMediaOwnership = CarPlayMediaOwnership(),
    /**
     * Só no sem fio: quem assume o iAP2 que vem pelo fluxo 130. Recebe o canal de ida
     * e volta e devolve `true` se o assumiu. Nulo (cabo): o túnel é aceito e consumido.
     */
    private val iapTunnelHandler: ((com.leaplink.app.transport.usb.carplay.BlockingDuplexByteStream) -> Boolean)? = null,
    private val wirelessMedia: Boolean = false,
) : Closeable {
    private val closed = AtomicBoolean(false)
    private val mediaBindAddress = InetAddress.getByName(if (peerAddress is java.net.Inet4Address) "0.0.0.0" else "::")
    private val ntp = NtpClock()
    private val screens = ConcurrentHashMap<Int, ScreenStream>()
    /**
     * Sem fio: o começo da projeção só é entregue depois de [StartupStabilityGate.STABLE_MS]
     * sem perda — um portão para o vídeo e um para a música, valendo a sessão inteira.
     */
    private val videoStartGate = if (wirelessMedia) StartupStabilityGate("video",
        StartupStabilityGate.VIDEO_STALL_MS, onDiagnostic) else null
    private val musicStartGate = if (wirelessMedia) StartupStabilityGate("audio type=102",
        StartupStabilityGate.AUDIO_STALL_MS, onDiagnostic) else null
    /** A segunda tela (painel), só medida: fora de [screens] para não tocar o sink. */
    @Volatile private var clusterScreen: ScreenStream? = null
    private val audios = ConcurrentHashMap<AudioStreamId, AudioEntry>()
    @Volatile private var bufferedAudio: BufferedEntry? = null
    private var bufferedReplacing = false // guarded by audioDeliveryLock; includes reentrant callbacks
    private val threads = CopyOnWriteArrayList<Thread>()
    private val eventWriteLock = Any()

    /** Serializa a conferência de posse com a entrega de vídeo (ver "Posse e geração"). */
    private val videoDeliveryLock get() = ownership.videoDeliveryLock
    private val audioDeliveryLock get() = ownership.audioDeliveryLock

    @Volatile private var eventServer: ServerSocket? = null
    @Volatile private var eventSocket: Socket? = null
    @Volatile private var eventCipher: ControlCipher? = null
    @Volatile private var keepAliveSocket: DatagramSocket? = null
    private var eventCseq = 0
    private var pendingNightMode: Boolean? = null
    private val firstTouchDropLogged = AtomicBoolean(false)
    @Volatile private var recordSeen = false
    private var recordStartedNanos = 0L
    private var lastAudioWaitDiagnosticNanos = 0L
    private val closeListeners = CopyOnWriteArrayList<() -> Unit>()
    @Volatile private var iapTunnel: IapTunnel? = null

    /** Um fluxo de áudio aberto e o que o `/feedback` precisa saber dele. */
    private class AudioEntry(
        val stream: AudioStream,
        val format: AudioFormat,
        val connectionId: Any?,
        val playoutLatencyMs: Int,
        val microphone: MicrophoneConfig?,
    ) {
        @Volatile var firstSample: Int? = null
        @Volatile var originNanos: Long? = null
    }

    private class BufferedEntry(
        val stream: BufferedAudioStream,
        val connectionId: Any?,
    )

    val isClosed: Boolean get() = closed.get()

    /**
     * Roda quando esta sessão fecha, por qualquer motivo. A [AirPlayControlSession]
     * usa isto para fechar a conexão de controle junto — como o upstream, que fecha
     * a sessão AirPlay inteira quando a tela cai: é o controle fechado que faz o
     * iPhone reconectar, em vez de seguir mandando pedidos a uma mídia que acabou.
     */
    fun addCloseListener(listener: () -> Unit) {
        closeListeners += listener
        if (closed.get()) runCatching(listener)
    }

    /** Esta sessão é a que fala com o decoder e o `AudioPlayer` agora. */
    val isOwner: Boolean get() = !closed.get() && ownership.owns(this)
    private val receivedAudio = AtomicBoolean(false)
    val hasReceivedAudio: Boolean get() = receivedAudio.get()

    /** Um `POST /command` pelo canal de eventos. `false` se o canal não está de pé. */
    fun sendCommand(command: Map<String, Any?>): Boolean = synchronized(eventWriteLock) {
        sendCommandLocked(command)
    }

    /** This session's advertised audio capability is immutable until reconnect. */
    fun requestWirelessAudioRoute(): Boolean = sendCommand(AirPlayAudioRoute.command(config.disableAudioOutput))

    private fun sendCommandLocked(command: Map<String, Any?>): Boolean {
        val socket = eventSocket ?: return false
        val cipher = eventCipher ?: return false
        eventCseq++
        val body = BplistCodec.encode(command)
        val head = "POST /command RTSP/1.0\r\n" +
            "Content-Type: $PLIST_CONTENT_TYPE\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "CSeq: $eventCseq\r\n\r\n"
        return try {
            val output = socket.getOutputStream()
            output.write(cipher.encrypt(head.toByteArray(Charsets.US_ASCII) + body))
            output.flush()
            true
        } catch (error: Exception) {
            OalLog.w(TAG, "airplay event command failed type=${command["type"]} " +
                "failureClass=${error.javaClass.simpleName}")
            closeWith(EventChannelLostException("escrita no canal de eventos falhou", error))
            false
        }
    }

    /**
     * iAP2 da central para o iPhone no sem fio: um `iAPSendMessage` pelo canal de
     * eventos. O canal pode ainda não estar de pé logo depois do SETUP, então espera
     * até [timeoutMillis] por ele, como o `AirPlaySession.sendIapMessage` do upstream.
     */
    fun sendIapMessage(data: ByteArray, timeoutMillis: Long): Boolean {
        val command = linkedMapOf<String, Any?>(
            "type" to "iAPSendMessage",
            "params" to linkedMapOf("data" to data),
        )
        val deadlineNanos = System.nanoTime() + timeoutMillis * 1_000_000L
        while (true) {
            val sent = synchronized(eventWriteLock) {
                if (eventSocket == null || eventCipher == null) null else sendCommandLocked(command)
            }
            if (sent != null) return sent
            if (closed.get()) return false
            if (System.nanoTime() >= deadlineNanos) return false
            try {
                Thread.sleep(EVENT_READY_POLL_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
    }

    /** Pede um quadro-chave da tela principal — o caminho de recuperação do decoder. */
    fun requestKeyFrame(): Boolean = sendCommand(mapOf("type" to "forceKeyFrame"))

    /**
     * O toque, em coordenadas **normalizadas** (0..1): quem chama não precisa saber a
     * resolução anunciada, e é a sessão que multiplica pelo tamanho declarado no
     * `/info`. Mandar pixel aqui erraria em silêncio na primeira troca de escala.
     *
     * O relatório HID é de **estado**, não de evento: ele descreve onde os dedos
     * estão agora. Um dedo que levanta aparece como o mesmo contato com `down=false`,
     * e só depois desaparece da lista.
     *
     * Escreve no socket: **nunca** chamar da thread de UI (ver `CarPlayTouchForwarder`).
     */
    fun sendTouch(contacts: List<AirPlayContact>): Boolean {
        val scaled = contacts.map {
            it.copy(x = it.x * config.main.widthPixels, y = it.y * config.main.heightPixels)
        }
        val sent = sendHidReport(AirPlayHid.TOUCH_HID_UID, AirPlayHid.touchReport(scaled))
        if (!sent && firstTouchDropLogged.compareAndSet(false, true)) {
            onDiagnostic("airplay touch dropped: canal de eventos não está pronto")
        }
        return sent
    }

    /** Knob/encoder da central. [momentary] solta o botão em seguida, como o upstream. */
    fun sendKnob(state: AirPlayKnobState, momentary: Boolean = true) {
        sendHidReport(AirPlayHid.KNOB_HID_UID, AirPlayHid.knobReport(state))
        if (momentary) sendHidReport(AirPlayHid.KNOB_HID_UID, AirPlayHid.knobReport(AirPlayKnobState()))
    }

    fun sendKnobSelect(down: Boolean): Boolean =
        sendHidReport(AirPlayHid.KNOB_HID_UID, AirPlayHid.knobReport(AirPlayKnobState(select = down)))

    /**
     * Quem tem o áudio principal agora, pelo último `modesChanged` ([AirPlayAudioRoute.ENTITY_CONTROLLER]
     * o iPhone, [AirPlayAudioRoute.ENTITY_ACCESSORY] a central); `null` antes do primeiro.
     */
    @Volatile var mainAudioEntity: Int? = null
        private set

    /** Tecla de mídia do volante. Pressiona e solta: o iPhone espera os dois. */
    fun sendMedia(index: Int) {
        val pressSent = sendHidReport(AirPlayHid.MEDIA_HID_UID, AirPlayHid.mediaReport(index))
        val releaseSent = sendHidReport(AirPlayHid.MEDIA_HID_UID, AirPlayHid.mediaReport(0))
        onDiagnostic("carplay HID media index=$index pressSent=$pressSent releaseSent=$releaseSent " +
            "mainAudio=${mainAudioEntity ?: "?"} atNs=${System.nanoTime()}")
    }

    fun sendTelephony(index: Int) {
        sendHidReport(AirPlayHid.TELEPHONY_HID_UID, AirPlayHid.telephonyReport(index))
        sendHidReport(AirPlayHid.TELEPHONY_HID_UID, AirPlayHid.telephonyReport(0))
    }

    /** Siri por toque longo no volante: acionar e liberar, como o upstream faz. */
    fun invokeSiri() {
        sendCommand(linkedMapOf("type" to "requestSiri", "params" to linkedMapOf("siriAction" to 2)))
        sendCommand(linkedMapOf("type" to "requestSiri", "params" to linkedMapOf("siriAction" to 3)))
    }

    /**
     * Modo noturno do CarPlay. Guarda o último valor pedido e o reenvia quando o canal
     * de eventos ficar pronto: a LeapOS avisa a troca dia/noite quando quer, e perder
     * esse aviso deixaria a tela do iPhone clara à noite até o próximo.
     */
    fun setNightMode(night: Boolean): Boolean = synchronized(eventWriteLock) {
        pendingNightMode = night
        lastNightMode = night
        sendPendingNightModeLocked()
    }

    /** O último tema pedido pela central, para repetir quando a tela do painel abrir. */
    @Volatile private var lastNightMode: Boolean? = null

    private fun sendPendingNightModeLocked(): Boolean {
        val night = pendingNightMode ?: return true
        val sent = sendCommandLocked(
            linkedMapOf("type" to "setNightMode", "params" to linkedMapOf("nightMode" to night)),
        )
        if (sent) pendingNightMode = null
        onDiagnostic("carplay setNightMode nightMode=$night sent=$sent")
        return sent
    }

    private fun sendHidReport(uid: Int, report: ByteArray): Boolean = sendCommand(
        linkedMapOf(
            "type" to "hidSendReport",
            "uuid" to uid.toString(16),
            "hidReport" to report,
        ),
    )

    fun handle(request: RtspMessage.Request): RtspMessage.Response {
        if (closed.get()) return RtspMessage.Response(status = 503, statusText = "Service Unavailable")
        val path = request.path.substringBefore('?').lowercase(Locale.ROOT)
        return when {
            request.method == "SETUP" -> setup(request)
            config.bufferedAudioOutputEnabled && request.method in BUFFERED_AUDIO_METHODS -> bufferedControl(request)
            request.method == "TEARDOWN" -> teardown(request)
            request.method == "RECORD" -> {
                onDiagnostic("airplay RECORD screens=${screens.keys} audioStreams=${audios.keys.map { "${it.type}/${it.audioType}" }} bufferedAudio=${bufferedAudio != null}")
                if (!recordSeen) {
                    recordSeen = true
                    recordStartedNanos = System.nanoTime()
                    runCatching { events.onRecord(this) }
                }
                RtspMessage.Response()
            }
            path.endsWith("/feedback") -> feedback()
            path.endsWith("/command") -> {
                val body = decode(request.body)
                val type = (body?.get("type") as? String).orEmpty()
                @Suppress("UNCHECKED_CAST")
                val params = (body?.get("params") as? Map<String, Any?>).orEmpty()
                onDiagnostic("airplay command rx type=$type bytes=${request.body.size}")
                // Quem é dono da tela e do áudio: sem isto não dá para saber por que o iPhone
                // não abre fluxo de áudio (C10, 11/10). Só estados e recursos, sem identificadores.
                if (type == "modesChanged") {
                    onDiagnostic("airplay modesChanged params=$params")
                    AirPlayAudioRoute.mainAudioEntity(params)?.let {
                        mainAudioEntity = it
                        com.leaplink.app.transport.usb.carplay.iap2.Iap2MediaRemote.mainAudioEntity = it
                    }
                }
                runCatching { events.onPhoneCommand(this, type, params) }
                RtspMessage.Response()
            }
            // FLUSH, GET_PARAMETER, SET_PARAMETER: 200, como no upstream.
            else -> RtspMessage.Response()
        }
    }

    private fun setup(request: RtspMessage.Request): RtspMessage.Response {
        val dict = decode(request.body) ?: return RtspMessage.Response(status = 400)
        claimOwnership()
        (dict["streams"] as? List<*>)?.let { streams ->
            val responses = openStreams(streams)
            return plist(linkedMapOf("streams" to responses))
        }
        val peerTimingPort = (dict["timingPort"] as? Number)?.toInt() ?: 0
        val response = linkedMapOf<String, Any?>(
            "timingPort" to openTiming(peerTimingPort),
            "eventPort" to openEvent(),
        )
        if (dict["keepAliveLowPower"] == true || dict["keepAliveLowPower"] == 1L) {
            response["keepAlivePort"] = openKeepAlive()
        }
        val features = enabledFeatures(dict["features"] as? List<*>)
        response["enabledFeatures"] = features
        onDiagnostic(
            "airplay SETUP session timingPort=${response["timingPort"]} " +
                "eventPort=${response["eventPort"]} keepAlivePort=${response["keepAlivePort"] ?: "none"} " +
                "features=$features proposed=${(dict["features"] as? List<*>)?.size ?: 0}",
        )
        return plist(response)
    }

    /** A primeira `SETUP` diz "é esta a sessão que vai tocar": ela toma o sink. */
    private fun claimOwnership() {
        if (ownership.owns(this)) return
        val previous = ownership.claim(this)
        if (previous != null) {
            onDiagnostic("airplay media ownership moved; retiring previous session")
            previous.retire()
        }
        runCatching { events.onMediaOwnershipAcquired(this) }
    }

    /**
     * Perdeu a posse: fecha os fluxos **e avisa o sink** de cada um que ela tinha
     * aberto (R2-04). Roda na thread da SETUP da nova dona, antes de ela abrir
     * qualquer fluxo — então nenhum `onAudioStopped` daqui alcança um fluxo novo com
     * o mesmo id. As travas de entrega garantem que nada da dona antiga ainda esteja
     * a caminho do sink.
     */
    private fun retire() {
        closeBufferedAudio()
        closeClusterProbe()
        synchronized(videoDeliveryLock) {
            val hadScreen = screens.isNotEmpty()
            screens.values.toList().forEach { safeClose(it) }
            screens.clear()
            if (hadScreen) sink.onVideoStopped()
        }
        synchronized(audioDeliveryLock) {
            audios.keys.toList().forEach { id ->
                audios.remove(id)?.let {
                    safeClose(it.stream)
                    sink.onAudioStopped(id)
                }
            }
        }
        closeWith(null)
    }

    private fun openStreams(streams: List<*>): List<Any?> {
        val accepted = arrayListOf<Any?>()
        for (entry in streams) {
            val stream = asMap(entry) ?: continue
            val type = (stream["type"] as? Number)?.toInt() ?: continue
            when (type) {
                STREAM_TYPE_MAIN_SCREEN -> openScreen(type, stream)?.let(accepted::add)
                STREAM_TYPE_ALT_SCREEN -> if (config.cluster != null) {
                    openClusterProbe(stream)?.let(accepted::add)
                } else onDiagnostic("airplay stream declined type=$type (segunda tela não declarada)")
                STREAM_TYPE_MAIN_AUDIO, STREAM_TYPE_ALT_AUDIO, STREAM_TYPE_MAIN_HIGH_AUDIO ->
                    openAudio(type, stream)?.let(accepted::add)
                BufferedAudioStream.STREAM_TYPE -> openBufferedAudio(stream)?.let(accepted::add)
                STREAM_TYPE_DATA -> openIapTunnel(stream)?.let(accepted::add)
                else -> onDiagnostic("airplay stream declined type=$type (fora deste recorte)")
            }
        }
        onDiagnostic("airplay SETUP streams asked=${streams.size} accepted=${accepted.size}")
        return accepted
    }

    /**
     * O túnel iAP do fluxo 130, como o `CarPlayMediaEngine.onDataStream` do upstream:
     * chave do HKDF com o `seed` (não o `streamConnectionID`), porta própria, e a
     * resposta com `streamID` 1. Outro `clientTypeUUID` (vídeo no carro) fica recusado.
     */
    private fun openIapTunnel(stream: Map<String, Any?>): Map<String, Any?>? {
        val uuid = (stream["clientTypeUUID"] as? String)?.uppercase()
        if (uuid != IAP_DATASTREAM_UUID) {
            onDiagnostic("airplay data stream declined uuid=${uuid ?: "none"}")
            return null
        }
        val seed = unsignedPlistDecimal(stream["seed"]) ?: run {
            onDiagnostic("airplay iAP tunnel declined (sem seed)")
            return null
        }
        val key = AirPlayCrypto.hkdfSha512(
            sharedSecret,
            "DataStream-Salt$seed".toByteArray(Charsets.US_ASCII),
            DATASTREAM_OUTPUT_KEY.toByteArray(Charsets.US_ASCII),
            32,
        )
        val tunnel = IapTunnel(
            readKey = key,
            bindAddress = if (peerAddress is java.net.Inet4Address) {
                InetAddress.getByName("0.0.0.0")
            } else {
                InetAddress.getByName("::")
            },
        )
        val handler = iapTunnelHandler
        if (handler != null) {
            // Sem fio: este túnel é o iAP2 da sessão inteira. Quem o assume roda numa
            // thread própria — o primeiro envio espera o iPhone conectar na porta, o que
            // só acontece depois que esta resposta de SETUP sair.
            val bridge = AirPlayIapTunnelStream(
                tunnel = tunnel,
                sendIap = ::sendIapMessage,
                onDiagnostic = onDiagnostic,
                onFailed = { cause -> closeWith(cause) },
            )
            val port = try {
                bridge.listen()
            } catch (error: Exception) {
                safeClose(bridge)
                onDiagnostic("airplay iAP tunnel declined failureClass=${error.javaClass.simpleName}")
                return null
            }
            iapTunnel?.let(::safeClose)
            iapTunnel = tunnel
            onDiagnostic("airplay iAP tunnel listening port=$port (duplex)")
            spawn("leaplink-airplay-iap-handoff") {
                val attached = runCatching { handler(bridge) }.getOrDefault(false)
                if (!attached) {
                    onDiagnostic("airplay iAP tunnel sem dono; fechando")
                    safeClose(bridge)
                }
            }
            return linkedMapOf<String, Any?>("type" to STREAM_TYPE_DATA, "streamID" to 1L, "dataPort" to port).apply {
                stream["streamConnectionID"]?.let { this["streamConnectionID"] = unsignedPlistInteger(it) }
            }
        }
        val port = try {
            tunnel.listen(object : IapTunnel.Listener {
                private var packages = 0

                override fun onOpen(remoteAddress: String?) = onDiagnostic("airplay iAP tunnel connected")

                override fun onIap(bytes: ByteArray) {
                    // O iAP2 do cabo é o do carkit; aqui só se conta o que passou.
                    packages++
                    if (packages == 1 || packages % 100 == 0) {
                        onDiagnostic("airplay iAP tunnel packages=$packages last=${bytes.size}B")
                    }
                }

                override fun onClosed(cause: Throwable?) {
                    onDiagnostic("airplay iAP tunnel ended reason=${cause?.javaClass?.simpleName ?: "peer EOF"}")
                    // Como o upstream: o túnel quebrado encerra a sessão AirPlay.
                    closeWith(cause ?: IOException("túnel iAP encerrado"))
                }
            })
        } catch (error: Exception) {
            safeClose(tunnel)
            onDiagnostic("airplay iAP tunnel declined failureClass=${error.javaClass.simpleName}")
            return null
        }
        iapTunnel?.let(::safeClose)
        iapTunnel = tunnel
        onDiagnostic("airplay iAP tunnel listening port=$port")
        return linkedMapOf<String, Any?>("type" to STREAM_TYPE_DATA, "streamID" to 1L, "dataPort" to port).apply {
            stream["streamConnectionID"]?.let { this["streamConnectionID"] = unsignedPlistInteger(it) }
        }
    }

    /**
     * A segunda tela como sondagem ([CarPlayClusterProbe]): recebe o vídeo do painel e
     * só registra codec, tamanho do config e taxa. Se ela cair, a sessão continua.
     */
    private fun openClusterProbe(stream: Map<String, Any?>): Map<String, Any?>? {
        val type = STREAM_TYPE_ALT_SCREEN
        val key = streamKey(stream) ?: run {
            onDiagnostic("airplay cluster declined (sem streamConnectionID)")
            return null
        }
        val screen = ScreenStream(key, onDiagnostic, bindAddress = mediaBindAddress) { socket ->
            TcpLiveness.configure(socket, "cluster", onDiagnostic)
        }
        val meter = CarPlayClusterProbe.Meter()
        // "Mapa no painel do motorista": além de medir, o vídeo vai para o display 2.
        val render = config.clusterRender
        val panel = com.leaplink.app.cluster.panel.PanelMapController
        if (render) {
            val requester: () -> Boolean = { requestKeyFrame() }
            clusterKeyFrameRequester = requester
            panel.keyFrameRequester = requester
        }
        val port = try {
            screen.listen(object : ScreenStream.Listener {
                override fun onCodec(codec: VideoCodec) {
                    onDiagnostic("carplay cluster probe codec=$codec")
                    if (render) panel.onCodec(codec)
                    // A tela do painel nasce depois do setNightMode do começo da sessão
                    // (21/10: mini-mapa escuro com a central clara); repete o tema da central.
                    lastNightMode?.let { night ->
                        onDiagnostic("carplay setNightMode repetido para a tela do painel")
                        setNightMode(night)
                    }
                }

                override fun onConfig(codecData: ByteArray) {
                    onDiagnostic("carplay cluster probe config bytes=${codecData.size}")
                    if (render) panel.onConfig(codecData)
                }

                override fun onFrame(naluBytes: ByteArray, senderNanos: Long, arrivalNanos: Long) {
                    if (meter.totalFrames == 0L) onDiagnostic("carplay cluster probe primeiro quadro bytes=${naluBytes.size}")
                    meter.onFrame(naluBytes.size)?.let(onDiagnostic)
                    if (render) panel.onFrame(naluBytes, arrivalNanos)
                }

                override fun onClosed(cause: Throwable?) {
                    onDiagnostic("carplay cluster probe ended frames=${meter.totalFrames} " +
                        "reason=${cause?.javaClass?.simpleName ?: "peer EOF"}")
                    if (render) panel.onStreamClosed("fluxo do painel terminou (${cause?.javaClass?.simpleName ?: "fim normal"})")
                    if (clusterScreen === screen) clusterScreen = null
                }
            })
        } catch (error: Exception) {
            OalLog.w(TAG, "airplay cluster listen failed failureClass=${error.javaClass.simpleName}")
            screen.close()
            return null
        }
        clusterScreen?.let(::safeClose)
        clusterScreen = screen
        onDiagnostic("carplay cluster probe stream type=$type dataPort=$port " +
            "size=${config.cluster?.widthPixels}x${config.cluster?.heightPixels} url=${config.cluster?.initialUrl}")
        return linkedMapOf("type" to type, "dataPort" to port)
    }

    /** O pedido de quadro-chave desta sessão no [com.leaplink.app.cluster.panel.PanelMapController]. */
    private var clusterKeyFrameRequester: (() -> Boolean)? = null

    private fun closeClusterProbe() {
        clusterScreen?.let(::safeClose)
        clusterScreen = null
        // O controlador é do processo: não pode segurar esta sessão depois de fechada.
        clusterKeyFrameRequester?.let(com.leaplink.app.cluster.panel.PanelMapController::releaseKeyFrameRequester)
        clusterKeyFrameRequester = null
        if (config.clusterRender) com.leaplink.app.cluster.panel.PanelMapController.onStreamClosed("sessão CarPlay encerrou a segunda tela")
    }

    private fun openScreen(type: Int, stream: Map<String, Any?>): Map<String, Any?>? {
        val key = streamKey(stream) ?: run {
            onDiagnostic("airplay screen declined type=$type (sem streamConnectionID)")
            return null
        }
        val screen = ScreenStream(key, onDiagnostic, bindAddress = mediaBindAddress,
            // Cabo também desde 28/10/2026 (docs/CABO-GC-USB-20261028.md, item 6).
            preferDisplayPriority = true) { socket ->
            TcpLiveness.configure(socket, "screen", onDiagnostic)
        }
        fun current() = !closed.get() && ownership.owns(this) && screens[type] === screen
        val port = try {
            screen.listen(object : ScreenStream.Listener {
                override fun onCodec(codec: VideoCodec) {
                    synchronized(videoDeliveryLock) { if (current()) sink.onVideoCodec(codec) }
                }

                override fun onConfig(codecData: ByteArray) {
                    synchronized(videoDeliveryLock) { if (current()) sink.onVideoConfig(codecData) }
                }

                override fun onFrame(payload: VideoPayload, senderNanos: Long, arrivalNanos: Long) {
                    // Portão do começo: descarta até firmar; ao liberar, o decoder espera
                    // um quadro-chave, que é pedido aqui (fora da trava de entrega).
                    val gate = videoStartGate
                    val wasReleased = gate?.released ?: true
                    if (gate != null && !gate.admit(arrivalNanos)) {
                        payload.release()
                        return
                    }
                    var delivered = false
                    synchronized(videoDeliveryLock) {
                        if (current()) {
                            if (payload.length > 0) events.onMediaPacket(this@AirPlayMediaSession, arrivalNanos)
                            delivered = true
                            sink.onVideoPayload(payload, senderNanos, arrivalNanos)
                        }
                    }
                    // Quem recebe fica com o array; sem entrega ele volta ao pool aqui.
                    if (!delivered) payload.release()
                    if (!wasReleased && current()) requestKeyFrame()
                }

                override fun onClosed(cause: Throwable?) {
                    onDiagnostic("airplay screen ended type=$type " +
                        "reason=${cause?.javaClass?.simpleName ?: "peer EOF"}")
                    val wasCurrent = synchronized(videoDeliveryLock) {
                        screens.remove(type, screen).also { removed ->
                            if (removed && ownership.owns(this@AirPlayMediaSession)) sink.onVideoStopped()
                        }
                    }
                    // A tela só cai sem TEARDOWN quando o par sumiu ou o fluxo quebrou;
                    // como o upstream, isso encerra a sessão — e a pilha decide o resto.
                    if (wasCurrent) {
                        closeWith(ScreenStreamLostException("tela caiu sem TEARDOWN", cause))
                    }
                }
            })
        } catch (error: Exception) {
            OalLog.w(TAG, "airplay screen listen failed failureClass=${error.javaClass.simpleName}")
            screen.close()
            return null
        }
        // Registrada antes de a resposta sair: o iPhone só conecta depois do SETUP, então
        // a primeira entrega já encontra esta tela como a atual.
        synchronized(videoDeliveryLock) {
            screens.put(type, screen)?.let { previous ->
                safeClose(previous)
                if (ownership.owns(this)) sink.onVideoStopped()
            }
        }
        onDiagnostic("airplay screen stream type=$type dataPort=$port")
        return linkedMapOf("type" to type, "dataPort" to port)
    }

    /** Type 103 has its own authenticated TCP preload; normal audio and microphone stay on UDP. */
    private fun openBufferedAudio(stream: Map<String, Any?>): Map<String, Any?>? {
        if (!config.bufferedAudioOutputEnabled || !isOwner) return null
        if (synchronized(audioDeliveryLock) { bufferedReplacing }) return null
        val type = BufferedAudioStream.STREAM_TYPE
        val id = AudioStreamId(type, "media")
        val key = stream["shk"] as? ByteArray
        val bits = (stream["audioFormat"] as? Number)?.toLong() ?: 0L
        val format = AudioStreamCodec.fromFormatBits(bits, type, "media")
        val advertised = AirPlayInfoPlist.advertisedOutputFormats(config, type, "media")
        val peer = peerAddress ?: return null
        if (key?.size != 32 || format?.codec != AudioCodecKind.AAC_LC || bits == 0L ||
            bits and advertised != bits ||
            stream["audioType"]?.toString()?.equals("media", ignoreCase = true) == false ||
            stream["ct"]?.let { it !is Number || it.toDouble() != 4.0 } == true ||
            stream["spf"]?.let { it !is Number || it.toDouble() != 1024.0 } == true) {
            onDiagnostic("airplay buffered audio declined: requires advertised AAC-LC, shk32 and 1024 samples")
            return null
        }
        lateinit var entry: BufferedEntry
        fun current() = isOwner && bufferedAudio === entry
        val guardedSink = object : CarPlayMediaSink {
            override fun onAudioStarted(id: AudioStreamId, format: AudioFormat, firstSample: Int) {
                synchronized(audioDeliveryLock) {
                    if (!current()) return
                    ownership.bufferedRendererOwner = entry
                    sink.onAudioStarted(id, format, firstSample)
                }
            }

            override fun onAudioPacket(id: AudioStreamId, format: AudioFormat, payload: ByteArray, sample: Int) {
                synchronized(audioDeliveryLock) {
                    if (!current() || ownership.bufferedRendererOwner !== entry) return
                    sink.onAudioPacket(id, format, payload, sample)
                    events.onBufferedAudioProgress(this@AirPlayMediaSession, System.nanoTime())
                }
            }

            override fun onAudioStopped(id: AudioStreamId) {
                synchronized(audioDeliveryLock) {
                    if (ownership.bufferedRendererOwner !== entry) return
                    ownership.bufferedRendererOwner = null
                    sink.onAudioStopped(id)
                }
            }
        }
        val buffered = try {
            BufferedAudioStream(key.copyOf(), format, guardedSink, onDiagnostic,
                expectedPeer = peer, bindAddress = mediaBindAddress, lock = audioDeliveryLock,
                onAuthenticatedPacket = { arrival ->
                    synchronized(audioDeliveryLock) {
                        if (current()) {
                            events.onMediaPacket(this@AirPlayMediaSession, arrival)
                            if (receivedAudio.compareAndSet(false, true))
                                runCatching { events.onAudioFirstPacket(this@AirPlayMediaSession, id) }
                        }
                    }
                }, networkTime = ntp::syncedNtp)
        } catch (error: Exception) {
            onDiagnostic("airplay buffered listener failed failureClass=${error.javaClass.simpleName}")
            return null
        }
        entry = BufferedEntry(buffered, stream["streamConnectionID"])
        synchronized(audioDeliveryLock) {
            if (!isOwner || bufferedReplacing) { buffered.close(); return null }
            // The stream shares this exact lock with delivery and close: old cleanup finishes
            // before a replacement can start, without opposite-order nested stream locks.
            bufferedReplacing = true
            try {
                bufferedAudio?.stream?.close()
                if (!isOwner) { buffered.close(); return null }
                bufferedAudio = entry
            } finally { bufferedReplacing = false }
        }
        buffered.start()
        if (!current()) return null
        onDiagnostic("airplay buffered audio accepted type=$type rate=${format.sampleRate} " +
            "channels=${format.channels} dataPort=${buffered.port} capBytes=${BufferedAudioStream.AUDIO_BUFFER_BYTES}")
        runCatching { events.onAudioStreamOpened(this, id) }
        return linkedMapOf("type" to type, "dataPort" to buffered.port,
            "audioBufferSize" to BufferedAudioStream.AUDIO_BUFFER_BYTES)
    }

    private fun bufferedControl(request: RtspMessage.Request): RtspMessage.Response {
        if (!config.bufferedAudioOutputEnabled || !isOwner) return RtspMessage.Response(status = 400)
        val body = if (request.body.isEmpty() && request.method == "GETANCHOR") emptyMap()
            else decode(request.body) ?: return RtspMessage.Response(status = 400)
        val response = synchronized(audioDeliveryLock) {
            val entry = bufferedAudio ?: return RtspMessage.Response(status = 400)
            when (request.method) {
                "SETRATE", "SETRATEANCHORTIME" -> {
                    val rate = when ((body["rate"] as? Number)?.toDouble()) {
                        0.0 -> 0
                        1.0 -> 1
                        else -> return RtspMessage.Response(status = 400)
                    }
                    val rtp = (body["rtpTime"] as? Number)?.toLong()
                    if (body.containsKey("rtpTime") && rtp == null) return RtspMessage.Response(status = 400)
                    onDiagnostic("airplay buffered rate=$rate")
                    entry.stream.setRate(rtp, rate, ntp.syncedNtp())
                }
                "GETANCHOR" -> entry.stream.anchor()
                "FLUSHBUFFERED" -> {
                    val until = (body["flushUntilTS"] as? Number)?.toLong()
                        ?: return RtspMessage.Response(status = 400)
                    entry.stream.flush(until)
                    onDiagnostic("airplay buffered flush")
                    null
                }
                else -> null
            }
        }
        return response?.let(::plist) ?: RtspMessage.Response()
    }

    private fun closeBufferedAudio() = synchronized(audioDeliveryLock) {
        val entry = bufferedAudio ?: return@synchronized
        bufferedAudio = null
        safeClose(entry.stream)
    }

    private fun openAudio(type: Int, stream: Map<String, Any?>): Map<String, Any?>? {
        val audioType = stream["audioType"]?.toString()?.lowercase(Locale.ROOT) ?: "default"
        val id = AudioStreamId(type, audioType)
        // O mesmo (tipo, audioType) substitui o anterior; tipos iguais com audioType
        // diferente coexistem.
        synchronized(audioDeliveryLock) {
            audios.remove(id)?.let { previous ->
                safeClose(previous.stream)
                if (ownership.owns(this)) sink.onAudioStopped(id)
            }
        }
        val formatBits = (stream["audioFormat"] as? Number)?.toLong() ?: 0L
        val format = AudioStreamCodec.fromFormatBits(formatBits, type, audioType)?.let { parsed ->
            if (parsed.codec != AudioCodecKind.ALAC) parsed
            else parsed.copy(framesPerPacket = (stream["spf"] as? Number)?.toInt()
                ?: (stream["framesPerPacket"] as? Number)?.toInt() ?: 0)
        }
        val bitsHex = java.lang.Long.toHexString(formatBits)
        if (format == null) {
            onDiagnostic("airplay audio declined id=$type/$audioType formatBits=0x$bitsHex (formato desconhecido)")
            return null
        }
        // O formato escolhido tem de estar no que o /info anunciou para esta rota —
        // a mesma tabela, não uma segunda lista (R2-09). Isso também cobre o Opus
        // fora do perfil sem fio.
        val advertised = AirPlayInfoPlist.advertisedOutputFormats(config, type, audioType)
        if (formatBits == 0L || formatBits and advertised != formatBits) {
            val reason = if (format.codec == AudioCodecKind.OPUS) "Opus não anunciado" else "não anunciado nesta rota"
            onDiagnostic("airplay audio declined id=$type/$audioType formatBits=0x$bitsHex " +
                "advertised=0x${java.lang.Long.toHexString(advertised)} ($reason)")
            return null
        }
        val key = streamKey(stream) ?: run {
            onDiagnostic("airplay audio declined id=$type/$audioType (sem streamConnectionID)")
            return null
        }
        val connectionId = stream["streamConnectionID"]
        val latencyMs = (stream["audioLatencyMs"] as? Number)?.toInt() ?: 0
        val queuedMusic = wirelessMedia && type == 102 && format.codec == AudioCodecKind.AAC_LC &&
            audioType.lowercase() in setOf("media", "compatibility")
        val senderControlPort = (stream["controlPort"] as? Number)?.toInt()
        val audio = AudioStream(key, type, onDiagnostic, queuedMusic = queuedMusic, senderControlPort = senderControlPort,
            startGate = if (queuedMusic) musicStartGate else null)
        lateinit var entry: AudioEntry
        fun current() = !closed.get() && ownership.owns(this) && audios[id] === entry
        entry = AudioEntry(audio, format, connectionId, latencyMs, microphoneConfig(type, stream, format))
        synchronized(audioDeliveryLock) {
            if (closed.get() || !ownership.owns(this)) { audio.close(); return null }
            audios[id] = entry
        }
        val ports = try {
            audio.listen(object : AudioStream.Listener {
                override fun onAuthenticatedPacket(arrivalNanos: Long) {
                    if (current()) events.onMediaPacket(this@AirPlayMediaSession, arrivalNanos)
                }
                override fun onStarted(firstSample: Int) {
                    entry.firstSample = firstSample
                    entry.originNanos = System.nanoTime()
                    synchronized(audioDeliveryLock) {
                        if (current()) {
                            if (receivedAudio.compareAndSet(false, true))
                                runCatching { events.onAudioFirstPacket(this@AirPlayMediaSession, id) }
                            sink.onAudioStarted(id, format, firstSample)
                            entry.microphone?.let { sink.onMicrophoneStarted(id, it) }
                        }
                    }
                }

                override fun onPayload(payload: ByteArray, sample: Int) {
                    if (payload.isEmpty()) return
                    synchronized(audioDeliveryLock) {
                        if (current()) sink.onAudioPacket(id, format, payload, sample)
                    }
                }

                override fun onFailure(error: Throwable) {
                    // A failed audio endpoint must not tear down working video and
                    // unrelated audio streams. Retire only this exact generation.
                    synchronized(audioDeliveryLock) {
                        if (!current()) return
                        audios.remove(id, entry)
                        safeClose(entry.stream)
                        runCatching { sink.onAudioStopped(id) }
                        onDiagnostic("airplay audio retired id=$type/$audioType failureClass=${error.javaClass.simpleName}; video/control preserved")
                    }
                }
            }, mediaBindAddress)
        } catch (error: Exception) {
            OalLog.w(TAG, "airplay audio listen failed failureClass=${error.javaClass.simpleName}")
            audio.close()
            audios.remove(id, entry)
            return null
        }
        onDiagnostic(
            "airplay audio stream id=$type/$audioType codec=${format.codec} " +
                "rate=${format.sampleRate} clock=${format.rtpClockRate} channels=${format.channels} formatBits=0x$bitsHex " +
                "latencyMs=$latencyMs dataPort=${ports.first} controlPort=${ports.second} " +
                "senderControlPort=${senderControlPort ?: "-"} " +
                // Só os nomes: mostra se o iPhone manda a própria porta de controle.
                "keys=${stream.keys.sorted().joinToString(",")}",
        )
        runCatching { events.onAudioStreamOpened(this, id) }
        return linkedMapOf(
            "type" to type,
            "dataPort" to ports.first,
            "controlPort" to ports.second,
            "streamConnectionID" to unsignedPlistInteger(connectionId ?: 0L),
        )
    }

    /**
     * O `/feedback` com áudio vivo: por fluxo, a taxa e — depois do primeiro pacote —
     * o `streamConnectionID`, o tempo NTP sincronizado, o tempo monotônico e o
     * `sampleTime` do que deveria estar tocando. É a conta do upstream: o primeiro
     * timestamp RTP mais o tempo decorrido, descontada a latência que o próprio
     * iPhone declarou, com o wrap de 32 bits do RTP.
     */
    private fun feedback(): RtspMessage.Response {
        val active = audios.values.toList()
        val buffered = bufferedAudio
        val nowNanos = System.nanoTime()
        if (!hasReceivedAudio && recordSeen && nowNanos - recordStartedNanos >= 10_000_000_000L &&
            nowNanos - lastAudioWaitDiagnosticNanos >= 10_000_000_000L) {
            val waiting = active.filter { it.firstSample == null }
            if ((active.isEmpty() && buffered == null) || waiting.isNotEmpty()) {
                lastAudioWaitDiagnosticNanos = nowNanos
                onDiagnostic(if (active.isEmpty()) "airplay audio waiting: iPhone has not opened an audio SETUP"
                    else "airplay audio waiting: SETUP accepted, no authenticated RTP types=${waiting.map { it.format.payloadType }}")
            }
        }
        if (active.isEmpty() && buffered == null) return RtspMessage.Response()
        val streams = active.map { entry ->
            val item = linkedMapOf<String, Any?>(
                "type" to entry.format.payloadType,
                "sampleRate" to entry.format.rtpClockRate,
            )
            val first = entry.firstSample
            val origin = entry.originNanos
            if (first != null && origin != null) {
                item["streamConnectionID"] = unsignedPlistInteger(entry.connectionId ?: 0L)
                item["timestamp"] = ntp.syncedNtp()
                item["timestampRawNs"] = nowNanos
                item["sampleTime"] = feedbackSampleTime(
                    firstSample = first,
                    elapsedNanos = nowNanos - origin,
                    playoutLatencyMs = entry.playoutLatencyMs,
                    sampleRate = entry.format.rtpClockRate, // relógio RTP, não a decodificação (DiPlay 817ff3fa, #473)
                )
            }
            item
        }
        return plist(linkedMapOf("streams" to (streams + listOfNotNull(
            buffered?.let { it.stream.feedback(ntp.syncedNtp(), it.connectionId) },
        ))))
    }

    private fun teardown(request: RtspMessage.Request): RtspMessage.Response {
        val types = teardownStreamTypes(decode(request.body))
        onDiagnostic("airplay TEARDOWN types=${types ?: "all"} screens=${screens.keys} " +
            "audios=${audios.keys.map { "${it.type}/${it.audioType}" }}")
        if (types == null) {
            closeStreams()
            return RtspMessage.Response()
        }
        for (type in types) {
            if (type == BufferedAudioStream.STREAM_TYPE) closeBufferedAudio()
            if (type == STREAM_TYPE_ALT_SCREEN) closeClusterProbe()
            if (type == STREAM_TYPE_DATA) {
                iapTunnel?.let(::safeClose)
                iapTunnel = null
            }
            synchronized(videoDeliveryLock) {
                screens.remove(type)?.let {
                    safeClose(it)
                    if (ownership.owns(this)) sink.onVideoStopped()
                }
            }
            // TEARDOWN traz só o tipo: solta toda variante de audioType dele.
            synchronized(audioDeliveryLock) {
                audios.keys.filter { it.type == type }.forEach { id ->
                    audios.remove(id)?.let {
                        safeClose(it.stream)
                        if (ownership.owns(this)) sink.onAudioStopped(id)
                    }
                }
            }
        }
        return RtspMessage.Response()
    }

    /**
     * A derivação por fluxo do upstream: HKDF-SHA512 do segredo do pair-verify com
     * `DataStream-Salt<connectionID>` e o rótulo de saída. O id é **sem sinal** —
     * ler como Long com sinal dá outra chave e o vídeo chega como lixo.
     */
    private fun microphoneConfig(type: Int, stream: Map<String, Any?>, format: AudioFormat): MicrophoneConfig? {
        // Sem `config.microphone` também: o fluxo de voz vai mudo (CarPlayMicrophoneUplink manda silêncio).
        if (type != 100 || format.audioType !in listOf("telephony", "speechrecognition")) return null
        if (format.codec == AudioCodecKind.AAC_LC || format.channels != 1) return null
        if (format.codec == AudioCodecKind.OPUS && !config.microphoneOpus) return null
        val port = (stream["dataPort"] as? Number)?.toInt()?.takeIf { it in 1..65535 } ?: return null
        val host = peerAddress ?: return null
        val key = streamKey(stream, "DataStream-Input-Encryption-Key") ?: return null
        val frames = (stream["framesPerPacket"] as? Number)?.toInt() ?: 0
        val millis = if (format.codec == AudioCodecKind.OPUS || frames <= 0) 20
            else Math.round(frames * 1000.0 / format.sampleRate).toInt().coerceIn(5, 60)
        val bits = (stream["audioFormat"] as? Number)?.toLong() ?: 0L
        return MicrophoneConfig(format.audioType, format.sampleRate, format.channels, type, millis, host, port, key,
            format.codec, if (bits and 0x40000000L != 0L) 96_000 else if (bits and 0x20000000L != 0L) 64_000 else 48_000,
            MicrophoneConfig.opusClockRate(bits))
    }

    private fun streamKey(stream: Map<String, Any?>, label: String = DATASTREAM_OUTPUT_KEY): ByteArray? {
        val connectionId = unsignedPlistDecimal(stream["streamConnectionID"]) ?: return null
        return AirPlayCrypto.hkdfSha512(
            sharedSecret,
            "DataStream-Salt$connectionId".toByteArray(Charsets.US_ASCII),
            label.toByteArray(Charsets.US_ASCII),
            32,
        )
    }

    /**
     * Recursos que a central habilita, na ordem do `setupEnabledFeatures` do upstream:
     * `hevc` só se configurado, `iAPChannel` sempre (ver o KDoc da classe) e `viewAreas`
     * porque o `/info` declara área de desenho. `mainBuffered` só se configurado
     * e proposto pelo iPhone. `altScreen` com a segunda tela declarada; sem vídeo no carro.
     */
    private fun enabledFeatures(proposed: List<*>?): List<String> {
        val features = mutableListOf<String>()
        if (config.hevc) features.add("hevc")
        features.add("iAPChannel")
        features.add("viewAreas")
        // Como o upstream: com a segunda tela declarada, o `altScreen` vai sempre.
        if (config.cluster != null) features.add("altScreen")
        if (config.bufferedAudioOutputEnabled && proposed.orEmpty().contains("mainBuffered"))
            features.add("mainBuffered")
        if (proposed != null) {
            val ignored = proposed.mapNotNull { it as? String }.filterNot { it in features }
            if (ignored.isNotEmpty()) onDiagnostic("airplay SETUP features ignored=$ignored")
        }
        return features
    }

    private fun openTiming(peerPort: Int): Int {
        val port = ntp.listen(mediaBindAddress)
        if (peerPort > 0 && peerAddress != null) ntp.start(peerAddress, peerPort)
        return port
    }

    private fun openEvent(): Int {
        val server = ServerSocket(0, EVENT_BACKLOG, mediaBindAddress)
        eventServer = server
        spawn("leaplink-airplay-event-accept") { acceptEvent(server) }
        return server.localPort
    }

    private fun openKeepAlive(): Int {
        val socket = DatagramSocket(null)
        socket.reuseAddress = true
        socket.bind(InetSocketAddress(mediaBindAddress, 0))
        keepAliveSocket = socket
        spawn("leaplink-airplay-keepalive") {
            val buffer = ByteArray(KEEP_ALIVE_BYTES)
            while (!closed.get()) {
                try {
                    socket.receive(DatagramPacket(buffer, buffer.size))
                } catch (_: Exception) {
                    if (closed.get()) return@spawn
                }
            }
        }
        return socket.localPort
    }

    private fun acceptEvent(server: ServerSocket) {
        try {
            val socket = server.accept()
            socket.setSoLinger(true, 0)
            // Canal interativo: escrita pequena de evento/HID não espera ACK anterior.
            socket.tcpNoDelay = true
            TcpLiveness.configure(socket, "events", onDiagnostic)
            eventSocket = socket
            val writeKey = AirPlayCrypto.hkdfSha512(
                sharedSecret, EVENTS_SALT.asciiBytes(), EVENTS_WRITE_KEY.asciiBytes(), 32,
            )
            val readKey = AirPlayCrypto.hkdfSha512(
                sharedSecret, EVENTS_SALT.asciiBytes(), EVENTS_READ_KEY.asciiBytes(), 32,
            )
            eventCipher = ControlCipher(readKey, writeKey)
            synchronized(eventWriteLock) { sendPendingNightModeLocked() }
            onDiagnostic("airplay event channel up")
            runCatching { events.onEventChannelReady(this) }
            runEventRead(socket)
        } catch (error: Exception) {
            if (!closed.get()) {
                OalLog.w(TAG, "airplay event accept failed failureClass=${error.javaClass.simpleName}")
                closeWith(EventChannelLostException("accept do canal de eventos falhou", error))
            }
        }
    }

    private fun runEventRead(socket: Socket) {
        val encrypted = GrowableBuffer()
        val plaintext = GrowableBuffer()
        val buffer = ByteArray(READ_CHUNK_BYTES)
        var failure: Throwable? = null
        try {
            val input = socket.getInputStream()
            val output = socket.getOutputStream()
            while (!closed.get()) {
                val count = input.read(buffer)
                if (count < 0) break
                val cipher = eventCipher ?: break
                encrypted.append(buffer, count)
                check(encrypted.size <= MAX_EVENT_BUFFER_BYTES) { "buffer de eventos excedeu limite" }
                val decrypted = cipher.decrypt(encrypted.toByteArray())
                encrypted.replaceWith(decrypted.rest)
                plaintext.append(decrypted.data, decrypted.data.size)
                check(plaintext.size <= MAX_EVENT_BUFFER_BYTES) { "buffer de eventos excedeu limite" }
                val parsed = RtspMessage.parseMessages(plaintext.toByteArray())
                plaintext.replaceWith(parsed.rest)
                for (message in parsed.messages) {
                    // Respostas às nossas próprias requisições não são requisições.
                    if (message.method.startsWith("RTSP/") || message.method.startsWith("HTTP/")) continue
                    onDiagnostic("airplay event rx ${message.method} ${message.path} " +
                        "bytes=${message.body.size}")
                    val response = RtspMessage.buildResponse(message, RtspMessage.Response())
                    synchronized(eventWriteLock) {
                        output.write(cipher.encrypt(response))
                        output.flush()
                    }
                }
            }
        } catch (error: Exception) {
            failure = error
            if (!closed.get()) {
                onDiagnostic("airplay event stopped failureClass=${error.javaClass.simpleName}")
            }
        } finally {
            if (eventSocket === socket) {
                eventSocket = null
                eventCipher = null
            }
            runCatching { socket.close() }
            if (!closed.get()) closeWith(EventChannelLostException("canal de eventos terminou", failure))
        }
    }

    private fun spawn(name: String, body: () -> Unit) {
        val thread = Thread(body, name).apply { isDaemon = true }
        threads.add(thread)
        thread.start()
    }

    private fun closeStreams() {
        closeBufferedAudio()
        closeClusterProbe()
        iapTunnel?.let(::safeClose)
        iapTunnel = null
        synchronized(videoDeliveryLock) {
            screens.keys.toList().forEach { type ->
                screens.remove(type)?.let {
                    safeClose(it)
                    if (ownership.owns(this)) sink.onVideoStopped()
                }
            }
        }
        synchronized(audioDeliveryLock) {
            audios.keys.toList().forEach { id ->
                audios.remove(id)?.let {
                    safeClose(it.stream)
                    if (ownership.owns(this)) sink.onAudioStopped(id)
                }
            }
        }
    }

    /** Fechamento ordenado: o controle fechou, ou a pilha mandou. */
    override fun close() = closeWith(null)

    /**
     * Fecha uma vez, com a [cause] da primeira chamada. A ordem importa: os fluxos
     * avisam o sink **enquanto** esta sessão ainda é dona, e só depois a posse é
     * solta — senão o sink ficaria com um fluxo que ninguém vai parar.
     */
    private fun closeWith(cause: Throwable?) {
        if (!closed.compareAndSet(false, true)) return
        val wasOwner = ownership.owns(this)
        // `closed` já é verdadeiro: as entregas em curso deixam de passar pela posse,
        // mas os avisos de parada abaixo conferem só a posse, que ainda é desta sessão.
        closeStreams()
        ownership.release(this)
        runCatching { ntp.close() }
        runCatching { eventServer?.close() }
        eventServer = null
        runCatching { eventSocket?.close() }
        eventSocket = null
        eventCipher = null
        runCatching { keepAliveSocket?.close() }
        keepAliveSocket = null
        threads.filter { it !== Thread.currentThread() }.forEach { it.interrupt() }
        threads.clear()
        if (cause != null) {
            OalLog.w(TAG, "airplay media session lost owner=$wasOwner failureClass=${cause.javaClass.simpleName}")
        }
        runCatching { events.onClosed(this, cause, wasOwner) }
        closeListeners.forEach { runCatching(it) }
    }

    private fun plist(body: Map<String, Any?>) = RtspMessage.Response(
        headers = mapOf("Content-Type" to PLIST_CONTENT_TYPE),
        body = BplistCodec.encode(body),
    )

    private fun decode(body: ByteArray): Map<String, Any?>? {
        if (body.isEmpty()) return null
        return try {
            asMap(BplistCodec.decode(body))
        } catch (error: Exception) {
            onDiagnostic("airplay plist decode failed bytes=${body.size} " +
                "failureClass=${error.javaClass.simpleName}")
            null
        }
    }

    private fun asMap(value: Any?): Map<String, Any?>? {
        val map = value as? Map<*, *> ?: return null
        val result = LinkedHashMap<String, Any?>(map.size)
        for ((key, entry) in map) result[key.toString()] = entry
        return result
    }

    private companion object {
        const val TAG = "CarPlayMedia"
        const val EVENT_READY_POLL_MS = 50L
        const val PLIST_CONTENT_TYPE = "application/x-apple-binary-plist"
        const val DATASTREAM_OUTPUT_KEY = "DataStream-Output-Encryption-Key"
        const val EVENTS_SALT = "Events-Salt"
        const val EVENTS_WRITE_KEY = "Events-Write-Encryption-Key"
        const val EVENTS_READ_KEY = "Events-Read-Encryption-Key"

        const val STREAM_TYPE_MAIN_SCREEN = 110
        const val STREAM_TYPE_ALT_SCREEN = 111
        const val STREAM_TYPE_MAIN_AUDIO = 100
        const val STREAM_TYPE_ALT_AUDIO = 101
        const val STREAM_TYPE_MAIN_HIGH_AUDIO = 102
        const val STREAM_TYPE_DATA = 130
        val BUFFERED_AUDIO_METHODS = setOf("SETRATE", "SETRATEANCHORTIME", "GETANCHOR", "FLUSHBUFFERED")
        const val IAP_DATASTREAM_UUID = "E9459FD0-BCAD-4C45-820F-1E72447EF2F2"

        const val READ_CHUNK_BYTES = 16 * 1024
        const val MAX_EVENT_BUFFER_BYTES = 1024 * 1024
        const val EVENT_BACKLOG = 4
        const val KEEP_ALIVE_BYTES = 512
    }
}

/**
 * O `sampleTime` do `/feedback`: o timestamp RTP do primeiro pacote mais as amostras
 * do tempo decorrido, menos a latência que o iPhone declarou, em 32 bits sem sinal
 * (o RTP dá a volta). Tempo negativo — antes de a latência se esgotar — vale zero.
 */
internal fun feedbackSampleTime(firstSample: Int, elapsedNanos: Long, playoutLatencyMs: Int, sampleRate: Int): Long {
    val elapsedSeconds = maxOf(0.0, elapsedNanos / 1e9 - playoutLatencyMs / 1000.0)
    val first = firstSample.toLong() and 0xffff_ffffL
    return (first + Math.round(elapsedSeconds * sampleRate)) and 0xffff_ffffL
}

/**
 * Buffer que cresce por dobra, para o canal de eventos não reconcatenar arrays a
 * cada leitura (`a + b` copiava tudo o que estava pendente, a cada pedaço).
 */
internal class GrowableBuffer {
    private var data = ByteArray(1024)
    var size = 0
        private set

    fun append(source: ByteArray, count: Int) {
        if (count <= 0) return
        if (size + count > data.size) {
            var capacity = data.size
            while (capacity < size + count) capacity *= 2
            data = data.copyOf(capacity)
        }
        System.arraycopy(source, 0, data, size, count)
        size += count
    }

    fun replaceWith(rest: ByteArray) {
        size = 0
        append(rest, rest.size)
    }

    fun toByteArray(): ByteArray = data.copyOf(size)
}

/**
 * Os tipos que um TEARDOWN fecha, ou `null` quando ele não nomeia nenhum — e aí é a
 * sessão inteira. Portado de `AirPlaySession.teardownStreamTypes` (GPL-3.0).
 */
internal fun teardownStreamTypes(body: Map<String, Any?>?): List<Int>? {
    val entries = (body?.get("streams") as? List<*>).orEmpty().mapNotNull { entry ->
        val stream = entry as? Map<*, *> ?: return@mapNotNull null
        (stream["type"] as? Number)?.toInt()
    }
    return entries.ifEmpty { null }
}

/** O `streamConnectionID` é um inteiro **sem sinal** de 64 bits no plist. */
internal fun unsignedPlistDecimal(value: Any?): String? = when (value) {
    is Long -> java.lang.Long.toUnsignedString(value)
    is Int -> Integer.toUnsignedString(value)
    is Short -> (value.toInt() and 0xffff).toString()
    is Byte -> (value.toInt() and 0xff).toString()
    is java.math.BigInteger -> if (value.signum() >= 0) value.toString() else null
    else -> (value as? Number)?.toLong()?.let(java.lang.Long::toUnsignedString)
}

/** Devolve o mesmo id ao iPhone sem transformar um negativo em outro número. */
internal fun unsignedPlistInteger(value: Any?): Any = when (value) {
    is Long -> if (value < 0) java.math.BigInteger(java.lang.Long.toUnsignedString(value)) else value
    is Int -> if (value < 0) java.math.BigInteger(Integer.toUnsignedString(value)) else value
    else -> value ?: 0L
}

/** Fecho de melhor esforço, como o `safeClose` do upstream (GPL-3.0). */
internal fun safeClose(closeable: java.io.Closeable?) {
    try {
        closeable?.close()
    } catch (_: Exception) {
        // Melhor esforço: quem chama já está desmontando.
    }
}
