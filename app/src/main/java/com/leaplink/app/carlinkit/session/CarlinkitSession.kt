package com.leaplink.app.carlinkit.session

import android.content.Context
import android.hardware.usb.UsbDevice
import android.media.AudioManager
import android.hardware.usb.UsbManager
import com.leaplink.app.carlinkit.CarlinkitHandshake
import com.leaplink.app.carlinkit.CarlinkitHandshake.Outcome
import com.leaplink.app.carlinkit.CarlinkitHandshake.Stage
import com.leaplink.app.audio.AudioPlayerImpl
import com.leaplink.app.carlinkit.CarlinkitDeviceStore
import com.leaplink.app.carlinkit.CarlinkitOptions
import com.leaplink.app.carlinkit.CarlinkitSettings
import com.leaplink.app.carlinkit.car.CarlinkitMediaState
import com.leaplink.app.carlinkit.car.NowPlaying
import com.leaplink.app.media.OalMediaSessionManager
import com.leaplink.app.media.PanelThrottle
import com.leaplink.app.carlinkit.protocol.CarlinkitInitSequence
import com.leaplink.app.audio.MicCaptureManager
import com.leaplink.app.carlinkit.media.CarlinkitAudio
import com.leaplink.app.carlinkit.media.CarlinkitAudioBridge
import com.leaplink.app.carlinkit.media.CarlinkitMic
import com.leaplink.app.carlinkit.media.CarlinkitVideoBridge
import com.leaplink.app.carlinkit.protocol.CarlinkitConfig
import com.leaplink.app.carlinkit.protocol.CarlinkitDongleName
import com.leaplink.app.carlinkit.protocol.CarlinkitMessage
import com.leaplink.app.carlinkit.protocol.CarlinkitParser.intField
import com.leaplink.app.carlinkit.protocol.CarlinkitSerializer
import com.leaplink.app.carlinkit.protocol.Command
import com.leaplink.app.carlinkit.protocol.MessageType
import com.leaplink.app.carlinkit.protocol.PhoneType
import com.leaplink.app.carlinkit.transport.CarlinkitLink
import com.leaplink.app.carlinkit.transport.CarlinkitUsbAccess
import com.leaplink.app.carlinkit.transport.CarlinkitUsbPipe
import com.leaplink.app.diagnostics.OalLog
import com.leaplink.app.session.ProjectionArbiter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** O que a tela do AutoKit mostra. */
sealed class CarlinkitState {
    /** Sem sessão. */
    data object Idle : CarlinkitState()

    /** Abrindo e inicializando o dongle. */
    data class Starting(val status: String) : CarlinkitState()

    /** Dongle pronto, esperando um celular pareado conectar. */
    data object WaitingPhone : CarlinkitState()

    /** Celular conectado; a imagem está chegando. */
    data class PhoneConnected(val phone: PhoneType, val name: String?) : CarlinkitState()

    /** Imagem chegando do celular. */
    data class Streaming(val phone: PhoneType, val name: String?) : CarlinkitState()

    /** Outro protocolo tem a projeção. */
    data class Blocked(val holder: String) : CarlinkitState()

    /** A sessão caiu. */
    data class Failed(val reason: String) : CarlinkitState()

    /** O celular da sessão, quando há um conectado. */
    val connectedPhone: PhoneType?
        get() = when (this) {
            is PhoneConnected -> phone
            is Streaming -> phone
            else -> null
        }
}

/**
 * Uma sessão de projeção pelo dongle.
 *
 * Reserva a projeção no [ProjectionArbiter], abre o dongle, mantém o enlace
 * (batimento) e leva o vídeo ao [video]. Enquanto vive, o dongle não reinicia o
 * USB: o watchdog dele só age sem batimento.
 *
 * Tudo que bloqueia (permissão, abrir, inicializar, desmontar) roda na thread
 * própria da sessão; quem chama nunca espera.
 */
class CarlinkitSession(
    context: Context,
    private val usbManager: UsbManager,
) {
    private val appContext = context.applicationContext
    private val access = CarlinkitUsbAccess(appContext, usbManager)
    private val worker = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "leaplink-carlinkit-session").apply { isDaemon = true }
    }
    private val cancelled = AtomicBoolean(false)

    /** O vídeo do dongle; quando o decoder perde a referência, pede quadro-chave ao dongle. */
    val video = CarlinkitVideoBridge(
        requestKeyframe = { worker.execute { if (phone != null) link?.send(CarlinkitSerializer.command(Command.FRAME)) } },
    )

    private val _state = MutableStateFlow<CarlinkitState>(CarlinkitState.Idle)
    val state: StateFlow<CarlinkitState> = _state.asStateFlow()

    private val _hostUiRequest = MutableStateFlow(0L)

    /**
     * Cresce quando o celular pede a tela da central — o ícone de saída do
     * CarPlay. A sessão continua; só a tela volta para o LeapLink.
     */
    val hostUiRequest: StateFlow<Long> = _hostUiRequest.asStateFlow()

    private val _adapterEvent = MutableStateFlow<CarlinkitAdapterEvent?>(null)

    /** O último aviso do dongle sobre o celular; volta a `null` a cada começo e com a imagem. */
    val adapterEvent: StateFlow<CarlinkitAdapterEvent?> = _adapterEvent.asStateFlow()

    @Volatile private var link: CarlinkitLink? = null
    @Volatile private var reservation: Long? = null
    @Volatile private var armed = false
    @Volatile private var phone: PhoneType? = null
    @Volatile private var phoneName: String? = null
    @Volatile private var phoneMac: String? = null

    /** MAC do celular conectado agora, quando o dongle já disse. */
    val connectedMac: String? get() = phoneMac.takeIf { phone != null }
    private val settings = CarlinkitSettings.get(appContext)
    private val devices = CarlinkitDeviceStore.get(appContext)

    /** Nome Bluetooth do próprio dongle, para o aviso de pareamento. */
    @Volatile var dongleName: String? = null
        private set
    private var keyframeTimer: ScheduledFuture<*>? = null
    private var phoneSearch: ScheduledFuture<*>? = null
    private var recorder: CarlinkitHandshake.Recorder? = null

    private val media = CarlinkitMediaState()

    /** Modo noturno da central, que vai ao celular a cada conexão e a cada troca. */
    @Volatile private var night: Boolean? = null

    /** Saída de som e microfone desta sessão; nascem na abertura e morrem no desmonte. */
    @Volatile private var audio: CarlinkitAudioBridge? = null
    private var player: AudioPlayerImpl? = null
    private var micCapture: MicCaptureManager? = null

    val isActive: Boolean get() = _state.value !is CarlinkitState.Idle && _state.value !is CarlinkitState.Failed &&
        _state.value !is CarlinkitState.Blocked

    /**
     * Começa a sessão em [device] com a moldura [frameWidth]×[frameHeight].
     * `false` se já há uma de pé.
     */
    fun start(device: UsbDevice, frameWidth: Int, frameHeight: Int, dpi: Int, target: String? = null): Boolean {
        if (isActive) return false
        cancelled.set(false)
        _adapterEvent.value = null
        _state.value = CarlinkitState.Starting("Abrindo o AutoKit…")
        val options = settings.options.value
        val config = CarlinkitConfig(
            width = frameWidth and 1.inv(),
            height = frameHeight and 1.inv(),
            dpi = dpi,
            fps = options.fps,
            // Com um celular escolhido, o dongle não procura outro sozinho.
            phoneAutoConnect = options.autoConnect && target == null,
            audioViaBluetooth = options.audioViaBluetooth,
            phoneMic = options.phoneMic,
            wifiBand = if (settings.wifiBandPending) {
                if (options.wifi24GHz) Command.WIFI_24G else Command.WIFI_5G
            } else {
                null
            },
        )
        lastStart = Triple(device, config, target)
        worker.execute { open(device, config, target) }
        return true
    }

    /** O último começo, para [restart]. */
    @Volatile private var lastStart: Triple<UsbDevice, CarlinkitConfig, String?>? = null

    /**
     * Desmonta e abre de novo com o mesmo dongle e a mesma moldura, sem passar
     * por [CarlinkitState.Idle] — a tela fica onde está.
     */
    fun restart(reason: String) {
        val (device, config, _) = lastStart ?: return
        worker.execute {
            OalLog.i(TAG, "reconectando: $reason")
            teardown(graceful = true)
            cancelled.set(false)
            _adapterEvent.value = null
            _state.value = CarlinkitState.Starting("Reconectando o AutoKit…")
            open(device, config.copy(phoneAutoConnect = settings.options.value.autoConnect), null)
        }
    }

    /**
     * Reabre com outra moldura. O dongle só recebe o tamanho na abertura, e
     * a imagem pedida maior que o quadro chegava encolhida, com tarjas.
     */
    fun resize(frameWidth: Int, frameHeight: Int, reason: String) {
        val (device, config, target) = lastStart ?: return
        val resized = config.copy(width = frameWidth and 1.inv(), height = frameHeight and 1.inv())
        if (resized == config) return
        lastStart = Triple(device, resized, target)
        restart("$reason: ${config.width}x${config.height} → ${resized.width}x${resized.height}")
    }

    /**
     * Reinicia o dongle — o "Reset" dos apps do fabricante. Serve quando o
     * celular ficou preso no Wi-Fi dele de uma sessão anterior (o app foi
     * fechado à força, por exemplo) e o dongle não responde à inicialização.
     * Ele sai do barramento e volta; a sessão nova nasce na varredura.
     *
     * @return `false` sem enlace aberto: não há como pedir nada ao dongle.
     */
    fun resetAdapter(reason: String): Boolean {
        val current = link?.takeIf { it.isRunning } ?: return false
        worker.execute { rebootNow(current, reason) }
        return true
    }

    private fun rebootNow(current: CarlinkitLink, reason: String) {
        if (link !== current) return
        OalLog.i(TAG, "reiniciando o dongle: $reason")
        current.send(CarlinkitSerializer.disconnectPhone())
        current.send(CarlinkitSerializer.rebootDongle())
        teardown(graceful = false)
        _adapterEvent.value = null
        _state.value = CarlinkitState.Starting("Reiniciando o AutoKit…")
        // Ao sair do barramento a sessão encerra pela varredura; se ele não sair,
        // a espera não pode ser para sempre.
        worker.schedule(
            {
                val now = _state.value
                if (link == null && now is CarlinkitState.Starting && now.status.startsWith("Reiniciando")) {
                    close("o dongle não reiniciou", graceful = false)
                }
            },
            REBOOT_WAIT_MS,
            TimeUnit.MILLISECONDS,
        )
    }

    /** Última vez que a sessão reiniciou o dongle sozinha, para não entrar em laço. */
    @Volatile private var lastAutoReboot = 0L

    /** Pede ao dongle para conectar o celular pareado [mac]. */
    fun connectTo(mac: String) {
        worker.execute { link?.send(CarlinkitSerializer.connectTo(mac)) }
    }

    /**
     * O usuário tocou no dongle com a sessão de pé e sem celular: chama o
     * celular agora, como o "conectar" manual do carlink_native.
     */
    fun callPhoneNow() {
        worker.execute {
            if (phone != null) return@execute
            val sent = link?.send(CarlinkitSerializer.command(Command.WIFI_CONNECT)) ?: false
            OalLog.i(TAG, "chamando o celular a pedido do usuário (enviado=$sent)")
        }
    }

    /**
     * Enquanto não há celular, chama de novo. O dongle só procura o celular por
     * um tempo depois do `WIFI_CONNECT` do início; sem repetir, um iPhone que
     * chega depois (fora do alcance, Bluetooth ligado mais tarde) fica de fora.
     * Aos [PAIR_AFTER_MS], o `WIFI_PAIR` do carlink_native; depois, um
     * `WIFI_CONNECT` a cada [CALL_PHONE_EVERY_MS].
     */
    private fun searchPhone() {
        phoneSearch?.cancel(false)
        var calls = 0
        phoneSearch = worker.scheduleWithFixedDelay(
            {
                val current = link
                if (phone != null || current == null || !settings.options.value.autoConnect) return@scheduleWithFixedDelay
                val command = if (calls++ == 0) Command.WIFI_PAIR else Command.WIFI_CONNECT
                OalLog.i(TAG, "sem celular ainda — $command")
                current.send(CarlinkitSerializer.command(command))
            },
            PAIR_AFTER_MS,
            CALL_PHONE_EVERY_MS,
            TimeUnit.MILLISECONDS,
        )
    }

    /** Esquece [mac] no dongle (se ele está aberto) e na memória do app. */
    fun forget(mac: String) {
        worker.execute {
            link?.send(CarlinkitSerializer.forget(mac))
            devices.forget(mac)
        }
    }

    /** Um comando do dongle (tecla do volante, comando de mídia do sistema). */
    fun sendCommand(command: Command) {
        // O dongle não tem como limpar a música que guarda; do nosso lado, o próximo
        // nome que chegar é de outra música.
        if (command == Command.NEXT || command == Command.PREV) media.expectNewTrack()
        worker.execute { link?.send(CarlinkitSerializer.command(command)) }
    }

    /** A central mudou para noite ou dia. */
    fun setNightMode(isNight: Boolean) {
        if (night == isNight) return
        night = isNight
        worker.execute { if (phone != null) sendNightMode() }
    }

    private fun sendNightMode() {
        val isNight = night ?: return
        link?.send(CarlinkitSerializer.command(if (isNight) Command.ENABLE_NIGHT_MODE else Command.DISABLE_NIGHT_MODE))
    }

    /** O dongle tem um celular projetando: as teclas e a mídia do sistema são dele. */
    val hasPhone: Boolean get() = phone != null

    /** Aplica na hora o que dá para mudar com a sessão de pé. */
    fun apply(options: CarlinkitOptions) {
        worker.execute {
            val current = link ?: return@execute
            current.send(CarlinkitSerializer.command(CarlinkitInitSequence.audioCommand(options.audioViaBluetooth)))
            current.send(CarlinkitSerializer.command(CarlinkitInitSequence.micCommand(options.phoneMic)))
            if (settings.wifiBandPending) {
                current.send(CarlinkitSerializer.command(if (options.wifi24GHz) Command.WIFI_24G else Command.WIFI_5G))
                settings.markWifiBandSent()
            }
        }
    }

    /**
     * Encerra a projeção mas deixa o dongle **em repouso** no enlace: solta o
     * celular, para os processos dele e segue só com o batimento. Sem o
     * batimento o watchdog do dongle reinicia o USB a cada ~12 s, e ele
     * entra e sai do cabo em laço enquanto a projeção estiver encerrada.
     * Um [start] depois fecha o repouso e abre do zero.
     */
    fun park(reason: String) {
        cancelled.set(true)
        worker.execute {
            val current = link
            if (current == null || !current.isRunning) {
                close(reason, graceful = true)
                return@execute
            }
            OalLog.i(TAG, "dongle em repouso: $reason")
            current.send(CarlinkitSerializer.disconnectPhone())
            current.send(CarlinkitSerializer.closeDongle())
            parked = true
            armed = false
            releaseSession()
            _adapterEvent.value = null
            _state.value = CarlinkitState.Idle
        }
    }

    /** O enlace segue aberto só com o batimento ([park]). */
    @Volatile private var parked = false

    val isParked: Boolean get() = parked

    /** Encerra. [graceful] avisa o dongle para soltar o celular. */
    fun stop(reason: String, graceful: Boolean = true) {
        cancelled.set(true)
        worker.execute { close(reason, graceful) }
    }

    /** Uma mensagem de toque já montada. Fora da thread de UI. */
    fun sendTouch(message: ByteArray) {
        worker.execute { link?.send(message) }
    }

    private fun open(device: UsbDevice, config: CarlinkitConfig, target: String?) {
        if (parked) {
            OalLog.i(TAG, "saindo do repouso")
            parked = false
            link?.stop()
            link = null
        }
        val rec = CarlinkitHandshake.Recorder().also { recorder = it }
        val held = ProjectionArbiter.tryAcquire(ProjectionArbiter.Owner.CARLINKIT)
        if (held == null) {
            val holder = ProjectionArbiter.heldBy()?.name ?: "outro protocolo"
            OalLog.i(TAG, "projeção ocupada por $holder — sessão não começa")
            _state.value = CarlinkitState.Blocked(holder)
            return
        }
        reservation = held
        if (!access.ensurePermission(device, cancelled::get)) {
            rec.record(Stage.USB_OPENED, Outcome.FAILED, "sem permissão USB")
            return fail("Sem permissão para usar o AutoKit")
        }
        val pipe = try {
            CarlinkitUsbPipe.open(usbManager, device)
        } catch (e: CarlinkitUsbPipe.OpenException) {
            rec.record(Stage.USB_OPENED, Outcome.FAILED, e.message)
            return fail("Não foi possível abrir o AutoKit")
        }
        rec.record(Stage.USB_OPENED, Outcome.OK, "${pipe.description} frame=${config.width}x${config.height}")
        _state.value = CarlinkitState.Starting("Iniciando o AutoKit…")
        armed = false
        val newLink = CarlinkitLink(
            pipe = pipe,
            onMessage = ::onMessage,
            onClosed = { reason ->
                worker.execute {
                    if (parked) {
                        OalLog.i(TAG, "enlace em repouso caiu: $reason")
                        parked = false
                        link = null
                    } else {
                        fail("O AutoKit parou de responder", reason)
                    }
                }
            },
            log = { OalLog.i(TAG, it) },
            trafficExpected = { phone != null },
        )
        link = newLink
        openAudio(newLink)
        val failures = newLink.start(config)
        if (cancelled.get()) return
        rec.record(Stage.INIT_SENT, if (failures == 0) Outcome.OK else Outcome.FAILED, "falhas=$failures")
        watchInitAnswer(newLink)
        if (config.wifiBand != null && failures == 0) settings.markWifiBandSent()
        armed = true
        target?.let {
            OalLog.i(TAG, "conectando o celular escolhido $it")
            newLink.send(CarlinkitSerializer.connectTo(it))
        }
        if (_state.value is CarlinkitState.Starting) _state.value = CarlinkitState.WaitingPhone
        if (config.phoneAutoConnect) searchPhone()
    }

    /**
     * Um dongle sadio responde à inicialização em menos de um segundo. Mudo,
     * ele está preso numa sessão anterior — visto depois de fechar o app à
     * força com o iPhone conectado: ficou 100 s calado, até o watchdog dele
     * reiniciar o USB. Reiniciar já poupa essa espera; no máximo uma vez a
     * cada [AUTO_REBOOT_EVERY_MS], para um dongle sem conserto não reiniciar
     * em laço.
     */
    private fun watchInitAnswer(opened: CarlinkitLink) {
        worker.schedule(
            {
                if (link !== opened || cancelled.get() || opened.messagesReceived > 0) return@schedule
                val now = System.currentTimeMillis()
                if (now - lastAutoReboot < AUTO_REBOOT_EVERY_MS) {
                    OalLog.w(TAG, "o dongle não respondeu à inicialização; reinício automático recente, esperando")
                    return@schedule
                }
                lastAutoReboot = now
                rebootNow(opened, "não respondeu à inicialização em ${INIT_ANSWER_MS / 1000}s")
            },
            INIT_ANSWER_MS,
            TimeUnit.MILLISECONDS,
        )
    }

    private fun onMessage(message: CarlinkitMessage) {
        if (parked) {
            // Em repouso o dongle não projeta: um celular que conectar sozinho sai.
            if (message is CarlinkitMessage.Plugged) link?.send(CarlinkitSerializer.disconnectPhone())
            return
        }
        _adapterEvent.value = CarlinkitAdapterEvent.next(_adapterEvent.value, message)
        when (message) {
            is CarlinkitMessage.Plugged -> if (armed) onPhonePlugged(message.phoneType)
            is CarlinkitMessage.Unplugged -> onPhoneGone("unplugged")
            is CarlinkitMessage.Phase -> {
                if (message.phase == 0) onPhoneGone("fase 0")
                if (message.phase == 13) OalLog.w(TAG, "o celular recusou a negociação (fase 13)")
            }
            is CarlinkitMessage.BoxSettings -> if (message.isPhoneInfo) {
                val name = (message.json["btName"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: (message.json["MDModel"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                (message.json["btMacAddr"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?.let { phoneMac = it }
                if (name != null && name != phoneName) {
                    phoneName = name
                    publishPhone()
                }
                recordConnection()
            } else {
                OalLog.i(TAG, "dongle: ${message.json.intField("WiFiChannel")?.let { "canal $it, " } ?: ""}" +
                    "${message.devices.size} celulares pareados")
                if ("DevList" in message.json) devices.onPairedList(message.devices)
                (message.json["btName"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }?.let { name ->
                    dongleName = name
                    settings.updateDongle { it.copy(bluetoothName = name) }
                    renameIfNeeded()
                }
            }
            is CarlinkitMessage.PeerAddress -> {
                phoneMac = message.mac
                recordConnection()
            }
            is CarlinkitMessage.Info -> onDongleInfo(message)
            is CarlinkitMessage.SoftwareVersion -> recorder?.record(Stage.ADAPTER_INFO, Outcome.OK, "fw=${message.version}")
            is CarlinkitMessage.Video -> onVideo(message)
            is CarlinkitMessage.Audio -> if (phone != null) {
                CarlinkitAudio.parse(message.payload, message.length)?.let { audio?.onAudio(it) }
            }
            is CarlinkitMessage.CommandMessage -> {
                OalLog.i(TAG, "← ${message.command}")
                when (message.command) {
                    Command.REQUEST_HOST_UI -> _hostUiRequest.value = _hostUiRequest.value + 1
                    else -> Unit
                }
            }
            is CarlinkitMessage.Media -> onMedia(message)
            else -> Unit
        }
    }

    /** Nome e MAC do próprio dongle: guarda para a aba e, se preciso, renomeia. */
    private fun onDongleInfo(message: CarlinkitMessage.Info) {
        val value = message.value.ifBlank { null } ?: return
        when (message.type) {
            MessageType.BLUETOOTH_DEVICE_NAME -> {
                dongleName = value
                settings.updateDongle { it.copy(bluetoothName = value) }
            }
            MessageType.WIFI_DEVICE_NAME -> settings.updateDongle { it.copy(wifiName = value) }
            MessageType.BLUETOOTH_ADDRESS -> settings.updateDongle {
                // Outro dongle: o nome gravado no anterior não vale para este.
                if (it.address.equals(value, ignoreCase = true)) it else it.copy(address = value, renamedTo = null)
            }
            else -> return
        }
        renameIfNeeded()
    }

    /**
     * Grava "LeapLink 1A2B" no Wi-Fi e no Bluetooth do dongle, uma vez: só quando
     * o MAC e um dos nomes já chegaram, o nome difere e ainda não foi gravado
     * neste dongle. O firmware só anuncia o nome novo depois de reiniciar.
     */
    private fun renameIfNeeded() {
        val info = settings.dongle.value
        val wanted = info.address?.let(CarlinkitDongleName::forAddress) ?: return
        if (info.bluetoothName == null && info.wifiName == null) return
        val reported = listOfNotNull(info.bluetoothName, info.wifiName)
        if (reported.all { CarlinkitDongleName.matches(it, wanted) }) {
            if (info.renamedTo != null) settings.updateDongle { it.copy(renamedTo = null) }
            return
        }
        if (info.renamedTo == wanted) return
        val current = link ?: return
        OalLog.i(TAG, "renomeando o dongle: ${reported.joinToString(" / ")} → $wanted")
        current.send(CarlinkitSerializer.deviceName(wanted))
        settings.updateDongle { it.copy(renamedTo = wanted) }
    }

    /** Metadados para o player da central (a `MediaSession` única do app). */
    private fun onMedia(message: CarlinkitMessage.Media) {
        if (message.subtype == CarlinkitMessage.Media.SONG) traceSong(message)
        val change = when (message.subtype) {
            CarlinkitMessage.Media.SONG -> message.fields?.let(media::onSong)
            CarlinkitMessage.Media.COVER_AA, CarlinkitMessage.Media.COVER_CARPLAY -> message.image?.let(media::onCover)
            CarlinkitMessage.Media.NAVI_JSON, CarlinkitMessage.Media.NAVI_IMAGE -> {
                // Painel de instrumentos: ainda não (ver docs/PORTING-CARLINKIT.md, fase 5).
                if (!naviLogged) {
                    naviLogged = true
                    OalLog.i(TAG, "navegação recebida do celular; painel ainda não é alimentado pelo dongle")
                }
                null
            }
            else -> null
        } ?: return
        val session = OalMediaSessionManager.getInstance(appContext)
        when (change) {
            is CarlinkitMediaState.Change.Metadata -> {
                val now = change.now
                synchronized(this) {
                    val at = android.os.SystemClock.elapsedRealtime()
                    if (media.track != panelTrack) {
                        panelTrack = media.track
                        trackStartedAt = at
                    }
                    latestSong = now
                    // Na hora, e o que chegar logo depois numa atualização só ([PanelThrottle]).
                    panelWait?.cancel(false)
                    panelWait = worker.schedule(::publishSong, panelThrottle.delayFor(), TimeUnit.MILLISECONDS)
                    // Sem a capa desta música, a anterior fica até [COVER_WAIT_MS]; aí sai.
                    coverWait?.cancel(false)
                    coverWait = if (now.cover == null) {
                        worker.schedule(::publishSong, (trackStartedAt + COVER_WAIT_MS - at).coerceAtLeast(0L), TimeUnit.MILLISECONDS)
                    } else {
                        null
                    }
                }
            }
            is CarlinkitMediaState.Change.Playback -> session.updatePlaybackState(change.playing, change.positionMs)
            CarlinkitMediaState.Change.None -> Unit
        }
    }

    /** Quando a música vai ao painel; ver [PanelThrottle]. */
    private val panelThrottle = PanelThrottle(android.os.SystemClock::elapsedRealtime)
    private var panelWait: ScheduledFuture<*>? = null
    private var coverWait: ScheduledFuture<*>? = null
    private var latestSong: NowPlaying? = null
    private var panelTrack = -1
    private var trackStartedAt = 0L

    private fun publishSong() {
        val (now, keepPreviousArt) = synchronized(this) {
            val now = latestSong ?: return
            now to (now.cover == null && android.os.SystemClock.elapsedRealtime() - trackStartedAt < COVER_WAIT_MS)
        }
        val session = OalMediaSessionManager.getInstance(appContext)
        session.updateMetadata(
            title = now.title,
            artist = now.artist,
            album = now.album,
            durationMs = now.durationMs.takeIf { it > 0 },
            albumArtBase64 = now.cover?.let { android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP) },
            // A capa da música nova chega ~0,7 s depois do título: até lá, a anterior,
            // em vez de nenhuma.
            keepPreviousArt = keepPreviousArt,
            source = "carlinkit",
        )
        session.updatePlaybackState(now.playing, now.positionMs)
    }

    /**
     * Quais campos cada pacote de música trouxe (sem os valores), menos os de só
     * posição: mostra no log se o dongle mandou o título ou se o pacote veio
     * quebrado.
     */
    private fun traceSong(message: CarlinkitMessage.Media) {
        val keys = message.fields?.keys ?: run {
            OalLog.w(TAG, "carlinkit música: pacote ilegível")
            return
        }
        if (!message.loose && keys.all { it == "MediaSongPlayTime" || it == "MediaPlayStatus" }) return
        // Texto com hash curto e tamanho, como os "painel:" do OalMediaSession: dá para
        // ver se o Lyrics traz o título que faltou, sem pôr nomes no log.
        val names = keys.joinToString(",") { key ->
            val name = key.removePrefix("Media")
            val text = (message.fields?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            if (text == null) name
            else "$name(${Integer.toHexString(text.hashCode()).takeLast(4)}/${text.length}${if ('\n' in text) "/linhas=${text.lines().size}" else ""})"
        }
        OalLog.i(TAG, "carlinkit música: campos=$names${if (message.loose) " (JSON inválido, lido assim mesmo)" else ""}")
    }

    @Volatile private var naviLogged = false

    private fun onPhonePlugged(type: PhoneType) {
        recorder?.record(Stage.PHONE_PLUGGED, Outcome.OK, "phone=$type")
        if (phone != type) video.reset()
        video.androidAuto = !type.isCarPlay
        phone = type
        phoneSearch?.cancel(false)
        _state.value = CarlinkitState.PhoneConnected(type, phoneName)
        recordConnection()
        sendNightMode()
        if (type.isCarPlay) scheduleCarPlayKeyframes()
    }

    /** Com o celular conectado e o MAC conhecido, vai para a memória da tela inicial. */
    private fun recordConnection() {
        val type = phone ?: return
        val mac = phoneMac ?: return
        val entry = Triple(mac, phoneName, type)
        if (entry == lastRecorded) return
        lastRecorded = entry
        devices.onConnected(mac, phoneName, type)
    }

    /** O último registrado: o dongle repete a ficha do celular a cada poucos segundos. */
    @Volatile private var lastRecorded: Triple<String, String?, PhoneType>? = null

    private fun onPhoneGone(why: String) {
        if (phone == null) return
        OalLog.i(TAG, "celular saiu do dongle ($why)")
        phone = null
        phoneName = null
        phoneMac = null
        lastRecorded = null
        keyframeTimer?.cancel(false)
        video.reset()
        audio?.release()
        clearMedia()
        _adapterEvent.value = CarlinkitAdapterEvent.PHONE_LEFT
        if (isActive) _state.value = CarlinkitState.WaitingPhone
        if (isActive && settings.options.value.autoConnect) searchPhone()
    }

    private fun onVideo(message: CarlinkitMessage.Video) {
        val type = phone ?: return
        video.onVideo(message.payload, message.length)
        if (_state.value !is CarlinkitState.Streaming) {
            recorder?.record(Stage.FIRST_FRAME, Outcome.OK, video.lastHeader?.let { "${it.width}x${it.height}" })
            _adapterEvent.value = null
            _state.value = CarlinkitState.Streaming(type, phoneName)
        }
    }

    private fun publishPhone() {
        val type = phone ?: return
        _state.value = when (_state.value) {
            is CarlinkitState.Streaming -> CarlinkitState.Streaming(type, phoneName)
            else -> CarlinkitState.PhoneConnected(type, phoneName)
        }
    }

    /**
     * CarPlay: um quadro-chave 2,5 s depois de conectar e um a cada 30 s — a
     * rede de segurança do carlink_native para início a frio e decoders que se
     * perdem no meio da sessão.
     */
    private fun scheduleCarPlayKeyframes() {
        keyframeTimer?.cancel(false)
        keyframeTimer = worker.scheduleAtFixedRate(
            { link?.send(CarlinkitSerializer.command(Command.FRAME)) },
            CARPLAY_FIRST_KEYFRAME_MS,
            CARPLAY_KEYFRAME_PERIOD_MS,
            TimeUnit.MILLISECONDS,
        )
    }

    /**
     * Um `AudioPlayer` próprio (biblioteca do LeapLink, instância do dongle) e o
     * microfone da central, que sai pelo dongle.
     */
    private fun openAudio(target: CarlinkitLink) {
        val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val newPlayer = AudioPlayerImpl(audioManager).also { it.initialize() }
        var bridge: CarlinkitAudioBridge? = null
        val capture = MicCaptureManager(appContext, label = "Carlinkit mic") { frame -> bridge?.onMicPcm(frame.data) }
        bridge = CarlinkitAudioBridge(
            player = newPlayer,
            mic = object : CarlinkitMic {
                override fun start(sampleRate: Int) = capture.start(sampleRate)
                override fun stop() = capture.stop()
            },
            send = { message -> target.send(message) },
        )
        player = newPlayer
        micCapture = capture
        audio = bridge
    }

    private fun closeAudio() {
        audio?.release()
        audio = null
        micCapture?.release()
        micCapture = null
        player?.release()
        player = null
    }

    /** Sem celular, o player da central não fica mostrando a última música dele. */
    private fun clearMedia() {
        synchronized(this) {
            panelWait?.cancel(false)
            coverWait?.cancel(false)
            latestSong = null
            panelThrottle.reset()
        }
        if (media.current.title == null && media.current.cover == null) return
        media.reset()
        OalMediaSessionManager.instanceOrNull()?.resetToIdle()
    }

    private fun fail(status: String, detail: String? = null) {
        OalLog.w(TAG, "sessão falhou: $status${detail?.let { " ($it)" } ?: ""}")
        teardown(graceful = false)
        _state.value = CarlinkitState.Failed(status)
    }

    private fun close(reason: String, graceful: Boolean) {
        if (_state.value is CarlinkitState.Idle && !parked) return
        parked = false
        OalLog.i(TAG, "encerrando sessão: $reason")
        teardown(graceful)
        _state.value = CarlinkitState.Idle
    }

    private fun teardown(graceful: Boolean) {
        link?.let { current ->
            if (graceful && current.isRunning) {
                current.send(CarlinkitSerializer.disconnectPhone())
                current.send(CarlinkitSerializer.closeDongle())
            }
            current.stop()
        }
        link = null
        releaseSession()
    }

    /** Tudo da sessão menos o enlace: celular, mídia, reserva. */
    private fun releaseSession() {
        keyframeTimer?.cancel(false)
        phoneSearch?.cancel(false)
        phone = null
        phoneName = null
        video.reset()
        closeAudio()
        clearMedia()
        reservation?.let(ProjectionArbiter::release)
        reservation = null
        recorder?.finish(Stage.FIRST_FRAME.takeIf { _state.value is CarlinkitState.Streaming } ?: Stage.INIT_SENT)
        recorder = null
    }

    private companion object {
        const val TAG = "CarlinkitSession"
        const val CARPLAY_FIRST_KEYFRAME_MS = 2_500L
        const val INIT_ANSWER_MS = 8_000L
        const val AUTO_REBOOT_EVERY_MS = 5 * 60_000L
        const val REBOOT_WAIT_MS = 20_000L
        const val CARPLAY_KEYFRAME_PERIOD_MS = 30_000L
        /** Sem celular nesse prazo após a inicialização, o `WIFI_PAIR` (o mesmo do carlink_native). */
        const val PAIR_AFTER_MS = 15_000L
        /** Antes, a sessão caía a cada ~35 s e cada volta chamava o celular — e ele vinha em segundos. */
        const val CALL_PHONE_EVERY_MS = 30_000L
        /** Quanto a capa da música anterior segura o lugar da nova que não chegou. */
        const val COVER_WAIT_MS = 2_000L
    }
}
