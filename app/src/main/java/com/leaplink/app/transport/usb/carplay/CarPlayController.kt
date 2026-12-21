package com.leaplink.app.transport.usb.carplay

import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import com.leaplink.app.audio.AudioPlayer
import com.leaplink.app.diagnostics.OalLog
import com.leaplink.app.input.TouchForwarder
import com.leaplink.app.transport.usb.carplay.network.CarPlayVpnService
import com.leaplink.app.video.VideoDecoder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * O CarPlay com fio como protocolo do app — a ponta da fase 6 que o resto do
 * LeapLink enxerga.
 *
 * Um por processo (mora no `SessionManager`). Recebe do `UsbConnectionManager` "há
 * um iPhone no cabo", monta a sessão com o [CarPlaySessionCoordinator] e a
 * [CarPlayUsbWiredStack], e entrega à UI o estado, o toque e o pedido de
 * consentimento de VPN. A mídia usa o **mesmo** decoder e o **mesmo**
 * `AudioPlayer` do Android Auto — por isso os dois protocolos nunca rodam juntos.
 *
 * ## Quando tenta, quando desiste
 *
 * - [onIphonePresent] é chamado a cada varredura com o iPhone no cabo. Ele só
 *   monta se não há sessão rodando, e respeita três freios:
 *   1. **parada limpa com o iPhone ainda no cabo** (o usuário desligou o CarPlay
 *      no telefone, ou a sessão terminou em ordem): não remonta sozinho — só com
 *      o iPhone saindo do barramento ou um toque na lista ([userRequested]);
 *   2. **falha**: até [MAX_AUTO_RETRIES] novas tentativas por plugada, com
 *      [RETRY_COOLDOWN_MS] entre elas; depois disso, só com toque ou replugada;
 *   3. **consentimento de VPN pendente**: espera a UI ([onVpnConsentResult]).
 * - [onIphoneAbsent] zera os freios: tirar e pôr o cabo é o gesto universal de
 *   "tenta de novo". **Não** encerra a sessão — o `0x52` faz o iPhone sumir e
 *   voltar no meio da montagem, e quem detecta o cabo puxado de verdade é a
 *   própria sessão (o iAP2 e o NCM caem).
 */
class CarPlayController(
    context: Context,
    private val decoder: () -> VideoDecoder?,
    private val audio: () -> AudioPlayer?,
    /** O Android Auto está em sessão ou subindo? Então o CarPlay não entra. */
    private val androidAutoActive: () -> Boolean,
    /** O quadro de projeção medido pela UI (largura, altura) e a densidade do painel. */
    private val renderSize: () -> Triple<Int, Int, Int>,
    private val onDiagnostic: (String) -> Unit = { OalLog.i(TAG, it) },
) {
    private val appContext = context.applicationContext

    init {
        // O usuário escolheu outro protocolo com o CarPlay projetando: para como
        // numa parada limpa, que não remonta sozinha com o iPhone no cabo.
        com.leaplink.app.session.ProjectionArbiter.onYieldRequested(
            com.leaplink.app.session.ProjectionArbiter.Owner.CARPLAY,
        ) { stop() }
        // Uma sessão anterior pode ter morrido com o rádio do carro desligado por nós.
        CarPlayCarBluetooth.restoreIfLeftOff(appContext, onDiagnostic)
    }
    private val usbManager = appContext.getSystemService(Context.USB_SERVICE) as UsbManager
    private val lock = Any()

    private val _state = MutableStateFlow<CarPlaySessionState>(CarPlaySessionState.Idle)
    val state: StateFlow<CarPlaySessionState> = _state.asStateFlow()

    /** Pedido de consentimento de VPN pendente: a UI lança este Intent e devolve o resultado. */
    private val _vpnConsent = MutableStateFlow<Intent?>(null)
    val vpnConsent: StateFlow<Intent?> = _vpnConsent.asStateFlow()

    // Guardados por `lock`.
    private var coordinator: CarPlaySessionCoordinator? = null
    private var stack: CarPlayUsbWiredStack? = null
    private var wirelessStack: CarPlayWirelessStack? = null
    private var wirelessTrackControlOwned = false
    private data class WirelessRestart(
        val owner: CarPlaySessionCoordinator,
        val address: String?,
        val status: (String) -> Unit,
        val reason: String,
    )
    private var pendingWirelessRestart: WirelessRestart? = null
    private val restartExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
        Thread(task, "leaplink-carplay-reconnect").apply { isDaemon = true }
    }
    private val _wirelessAudioStatus = MutableStateFlow("Áudio sem fio: nenhuma sessão ativa.")
    val wirelessAudioStatus: StateFlow<String> = _wirelessAudioStatus.asStateFlow()
    private var wirelessAudioPacketsSeen = false
    private var lastDevice: UsbDevice? = null
    private var lastStatus: (String) -> Unit = {}
    private var failuresThisPlug = 0
    private var stoppedCleanWhilePresent = false
    private var notBeforeMs = 0L

    @Volatile private var nightMode: Boolean? = null
    private val nightModePending = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var restartRequested = false

    /**
     * Tudo o que escreve no canal de eventos — teclas, Siri, modo noturno — sai
     * daqui: nunca na thread de UI (R2-03; o modo noturno chega de callbacks da
     * Activity), e em ordem. A sessão viva é lida **dentro** da tarefa, não ao
     * enfileirar: uma tarefa atrasada nunca escreve numa sessão que já foi trocada.
     */
    private val commandExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
        Thread(task, "leaplink-carplay-commands").apply { isDaemon = true }
    }
    @Volatile private var drawRect: TouchContentRect? = null

    /**
     * Há sessão CarPlay montando ou montada: o Android Auto não pode entrar.
     *
     * Lê a referência sob o monitor deste objeto e consulta o coordenador **fora**
     * dele — os dois monitores nunca ficam aninhados nesta ordem (R2-01).
     */
    val isRunning: Boolean get() {
        val (reconnecting, current) = synchronized(lock) { (pendingWirelessRestart != null) to coordinator }
        return reconnecting || current?.isRunning == true
    }

    /** O toque da sessão viva, ou `null`. A UI manda para cá em vez do AA. */
    val touchForwarder: TouchForwarder?
        get() = if (isProjectingOrActive()) stack?.liveTouchForwarder() ?: wirelessStack?.liveTouchForwarder() else null

    /** A sessão viva, do cabo ou do sem fio. */
    /** A sessão de agora é a sem fio (sem a do cabo de pé). */
    val isWireless: Boolean get() = stack == null && wirelessStack != null

    private fun liveSession(): CarPlayWiredStack.Session? = stack?.liveSession() ?: wirelessStack?.liveSession()

    /** Onde a tela desenha o vídeo, em pixels do alvo de toque. Ver [CarPlayTouchForwarder]. */
    fun setDrawRect(rect: TouchContentRect?) {
        drawRect = rect
    }

    @Volatile private var fullscreen = false

    /**
     * O tamanho de vídeo a pedir e as áreas de visualização da próxima sessão
     * ([com.leaplink.app.video.CarPlayViewAreas]): com o painel medido, o vídeo é do
     * painel inteiro e a tela cheia vira uma troca de área; sem ele, o quadro de agora.
     */
    private fun planVideo(rectW: Int, rectH: Int, wireless: Boolean): Pair<Int, Int> {
        val resolution = com.leaplink.app.video.CarPlayVideoSettings.resolution.value
        val panel = com.leaplink.app.video.CarPlayViewAreas.panelSize()
        if (panel != null) {
            val (w, h) = CarPlayAccessory.videoSizeFor(panel.first, panel.second, wireless, resolution)
            val plan = com.leaplink.app.video.CarPlayViewAreas.plan(w, h, fullscreen)
            if (plan != null) {
                CarPlayAccessory.viewAreaPlan = plan
                com.leaplink.app.video.CarPlayViewAreas.activate(plan)
                onDiagnostic("carplay viewAreas video=${w}x$h areas=${plan.areas} initial=${plan.initialArea}")
                return w to h
            }
        }
        CarPlayAccessory.viewAreaPlan = null
        com.leaplink.app.video.CarPlayViewAreas.activate(null)
        return CarPlayAccessory.videoSizeFor(rectW, rectH, wireless, resolution)
    }

    /**
     * Tela cheia ligada ou desligada na central. Com áreas de visualização na sessão
     * viva, pede ao iPhone a área correspondente (`updateViewArea`), sem reconectar.
     * Pode vir da thread de UI: o envio vai para o executor de comandos.
     */
    fun setFullscreen(full: Boolean) {
        if (fullscreen == full) return
        fullscreen = full
        val plan = com.leaplink.app.video.CarPlayViewAreas.active.value ?: return
        val index = if (full) com.leaplink.app.video.CarPlayViewAreas.AREA_FULLSCREEN
            else com.leaplink.app.video.CarPlayViewAreas.AREA_WITH_BARS
        runCatching {
            commandExecutor.execute {
                onDiagnostic("carplay updateViewArea index=$index of=${plan.areas.size}")
                runCatching { liveSession()?.updateViewArea(index, plan.areas.size) }
            }
        }
    }

    /**
     * Modo noturno da LeapOS. Pode vir da thread de UI: só guarda o valor e agenda o
     * envio. Vários avisos seguidos viram um só — vale o último.
     */
    fun setNightMode(night: Boolean) {
        nightMode = night
        scheduleNightMode()
    }

    private fun scheduleNightMode() {
        if (!nightModePending.compareAndSet(false, true)) return
        runCatching {
            commandExecutor.execute {
                nightModePending.set(false)
                val night = nightMode ?: return@execute
                runCatching { liveSession()?.setNightMode(night) }
            }
        }.onFailure { nightModePending.set(false) }
    }

    /**
     * Para a sessão e **espera** o desmonte terminar (USB, túnel e sink soltos), até
     * [timeoutMs]. É o que o encerramento global usa antes de soltar decoder e áudio
     * (R2-02). `true` se terminou; `false` deixa o chamador saber que algo ficou vivo.
     * Bloqueia: nunca chamar da thread de UI.
     */
    fun stopAndAwait(timeoutMs: Long): Boolean {
        val current = synchronized(lock) {
            pendingWirelessRestart = null
            // Parar o sem fio não freia o cabo: o iPhone plugado depois monta (teste57).
            if (stack != null) stoppedCleanWhilePresent = true
            coordinator
        } ?: return true
        current.stop()
        val stopped = current.awaitStopped(timeoutMs)
        onDiagnostic("carplay: parada global stopped=$stopped")
        return stopped
    }

    /**
     * O decoder e o áudio de quando a mídia começa, não os da montagem. Ao abrir o
     * app a conexão automática montou com um decoder que a tela de projeção trocou
     * 130 ms depois; o vídeo foi para o descartado, sem superfície, e a tela ficou
     * preta até reconectar (carro, 16/10 18:11).
     */
    private fun currentDecoder(mounted: VideoDecoder): VideoDecoder =
        (decoder() ?: mounted).also { if (it !== mounted) onDiagnostic("carplay: decoder trocado desde a montagem; usando o atual") }

    private fun currentAudio(mounted: AudioPlayer): AudioPlayer =
        (audio() ?: mounted).also { if (it !== mounted) onDiagnostic("carplay: áudio trocado desde a montagem; usando o atual") }

    /**
     * Há um iPhone no cabo. `true` se uma montagem começou agora.
     *
     * @param onStatus a linha de status da tela inicial do USB.
     */
    fun onIphonePresent(device: UsbDevice, userRequested: Boolean = false, onStatus: (String) -> Unit = {}): Boolean {
        if (!com.leaplink.app.access.VinAccess.allowed) { onDiagnostic("carplay blocked: VIN not authorized"); return false }
        val decoder = decoder()
        val audio = audio()
        if (decoder == null || audio == null) {
            onDiagnostic("carplay: sem decoder/áudio do SessionManager ainda; adiando")
            return false
        }
        return synchronized(lock) {
            // Dentro do monitor: duas varreduras simultâneas não podem criar dois
            // coordenadores e reservar CP em dobro (R3-07). Conferir o coordenador sob o
            // lock é seguro desde o R2-01 (o coordenador publica fora do monitor dele).
            if (coordinator?.isRunning == true) return false
            if (_vpnConsent.value != null && !userRequested) return refuseCable("aguardando o consentimento de VPN")
            val now = System.currentTimeMillis()
            if (!userRequested) {
                if (stoppedCleanWhilePresent) return refuseCable("sessão encerrada com o iPhone plugado; replugue ou toque nele")
                if (failuresThisPlug > MAX_AUTO_RETRIES) return refuseCable("falhou $failuresThisPlug vezes nesta plugada")
                if (now < notBeforeMs) return false
            } else {
                failuresThisPlug = 0
                stoppedCleanWhilePresent = false
            }
            lastCableRefusal = null
            lastDevice = device
            lastStatus = onStatus
            val (rectW, rectH, panelDpi) = renderSize()
            val dpi = com.leaplink.app.video.CarPlayVideoSettings.effectiveDpi(panelDpi)
            com.leaplink.app.video.ProjectionDensity.publish(dpi)
            val (videoW, videoH) = planVideo(rectW, rectH, wireless = false)
            // Lido a cada montagem: a opção vale para a próxima conexão por cabo.
            CarPlayUsbCompat.legacyUsbIo = com.leaplink.app.transport.usb.carplay.wireless
                .CarPlayWirelessPreferences(appContext).usbCompatibilityMode
            onDiagnostic("carplay: montando para ${device.deviceName} video=${videoW}x$videoH dpi=$dpi " +
                "userRequested=$userRequested failuresThisPlug=$failuresThisPlug io=${CarPlayUsbCompat.label()}")
            val newStack = CarPlayUsbWiredStack(
                context = appContext,
                usbManager = usbManager,
                device = device,
                implicitPermissionGraceMs = IMPLICIT_PERMISSION_GRACE_MS,
                displayWidthPixels = videoW,
                displayHeightPixels = videoH,
                panelDpi = dpi,
                sinkFactory = { requestKeyFrame, onFirstFrame, onFatalVideo ->
                    CarPlayMediaBridge(
                        decoder = currentDecoder(decoder),
                        audio = currentAudio(audio),
                        widthPixels = videoW,
                        heightPixels = videoH,
                        onDiagnostic = onDiagnostic,
                        requestKeyFrame = requestKeyFrame,
                        onFirstFrameRendered = onFirstFrame,
                        onFatalVideoError = onFatalVideo,
                        onFatalAudioError = onFatalVideo,
                        microphoneContext = appContext,
                    )
                },
                androidAutoActive = androidAutoActive,
                onStatus = onStatus,
                onDiagnostic = onDiagnostic,
                touchRect = { drawRect },
            )
            // A reserva de protocolo é atômica e vale até o desmonte acabar (R2-14):
            // sem ela não se monta, não se reenumera e não se abre endpoint.
            val reservation = com.leaplink.app.session.ProjectionArbiter.tryAcquire(
                com.leaplink.app.session.ProjectionArbiter.Owner.CARPLAY,
                othersActive = androidAutoActive,
            ) ?: run {
                onDiagnostic("carplay: o Android Auto tem a projeção; não monta")
                return false
            }
            stack = newStack
            pendingWirelessRestart = null
            _wirelessAudioStatus.value = "Conexão por cabo: áudio USB."
            wirelessStack = null
            val created = CarPlaySessionCoordinator(
                stack = newStack,
                onState = ::onState,
                onDiagnostic = onDiagnostic,
                onFinished = { com.leaplink.app.session.ProjectionArbiter.release(reservation) },
            ).also { this.coordinator = it }
            // start() dentro do lock: o Starting/estado publica por onState, que reentra
            // neste mesmo monitor (reentrante). Fecha a janela entre criar e iniciar em
            // que uma segunda chamada ainda via "nada rodando".
            created.start().also { started ->
                if (!started) created.releaseIfIdle()
            }
        }
    }

    /**
     * CarPlay sem fio: hotspot local + Bluetooth com o iPhone já pareado. Mesmo
     * coordenador, mesma mídia e mesma reserva de protocolo do cabo; só a pilha muda
     * ([CarPlayWirelessStack]). `true` se uma montagem começou agora.
     */
    fun startWireless(onStatus: (String) -> Unit = {}, bluetoothAddress: String? = null,
                      trace: com.leaplink.app.diagnostics.WirelessConnectionTrace? = null): Boolean =
        startWirelessInternal(onStatus, bluetoothAddress, trace, expectedRestart = null)

    private fun startWirelessInternal(onStatus: (String) -> Unit, bluetoothAddress: String?,
        trace: com.leaplink.app.diagnostics.WirelessConnectionTrace?, expectedRestart: WirelessRestart?): Boolean {
        if (expectedRestart != null && synchronized(lock) { pendingWirelessRestart !== expectedRestart }) return false
        if (!com.leaplink.app.access.VinAccess.allowed) { onDiagnostic("carplay wireless blocked: VIN not authorized"); return false }
        val preferences = com.leaplink.app.transport.usb.carplay.wireless.CarPlayWirelessPreferences(appContext)
        val prerequisite = com.leaplink.app.transport.usb.carplay.wireless.WirelessPrerequisites.message(appContext, preferences.manualHotspot, preferences.localHotspot)
        if (prerequisite != null) {
            synchronized(lock) {
                if (coordinator?.isRunning != true) _state.value = CarPlaySessionState.Blocked(prerequisite)
            }
            onStatus(prerequisite)
            onDiagnostic(prerequisite)
            return false
        }
        val decoder = decoder()
        val audio = audio()
        if (decoder == null || audio == null) {
            onDiagnostic("carplay wireless: sem decoder/áudio do SessionManager ainda; adiando")
            return false
        }
        return synchronized(lock) {
            if (expectedRestart != null && (pendingWirelessRestart !== expectedRestart ||
                    coordinator !== expectedRestart.owner)) return false
            if (coordinator?.isRunning == true) {
                onDiagnostic("carplay wireless: já há sessão CarPlay rodando")
                return false
            }
            failuresThisPlug = 0
            stoppedCleanWhilePresent = false
            lastStatus = onStatus
            val (rectW, rectH, panelDpi) = renderSize()
            val dpi = com.leaplink.app.video.CarPlayVideoSettings.effectiveDpi(panelDpi)
            com.leaplink.app.video.ProjectionDensity.publish(dpi)
            val (videoW, videoH) = planVideo(rectW, rectH, wireless = true)
            onDiagnostic("carplay wireless: montando video=${videoW}x$videoH dpi=$dpi")
            lateinit var newStack: CarPlayWirelessStack
            newStack = CarPlayWirelessStack(
                context = appContext,
                displayWidthPixels = videoW,
                displayHeightPixels = videoH,
                panelDpi = dpi,
                sinkFactory = { requestKeyFrame, onFirstFrame, onFatalVideo ->
                    CarPlayMediaBridge(
                        decoder = currentDecoder(decoder),
                        audio = currentAudio(audio),
                        widthPixels = videoW,
                        heightPixels = videoH,
                        onDiagnostic = onDiagnostic,
                        requestKeyFrame = requestKeyFrame,
                        onFirstFrameRendered = onFirstFrame,
                        onFatalVideoError = onFatalVideo,
                        onFatalAudioError = onFatalVideo,
                        microphoneContext = appContext,
                        wireless = true,
                    )
                },
                androidAutoActive = androidAutoActive,
                onStatus = onStatus,
                onDiagnostic = onDiagnostic,
                touchRect = { drawRect },
                requestedBluetoothAddress = bluetoothAddress,
                connectionTrace = trace ?: com.leaplink.app.diagnostics.WirelessConnectionTrace("automatic_carplay"),
                onAudioRouteEvent = { event -> onWirelessAudioEvent(newStack, event) },
                prepareAudioRoute = {
                    audio.prepareWirelessCarPlayAudio(!newStack.bluetoothAudio)
                    AutoCloseable { audio.prepareWirelessCarPlayAudio(false) }
                },
            )
            val reservation = com.leaplink.app.session.ProjectionArbiter.tryAcquire(
                com.leaplink.app.session.ProjectionArbiter.Owner.CARPLAY,
                othersActive = androidAutoActive,
            ) ?: run {
                onDiagnostic("carplay wireless: o Android Auto tem a projeção; não monta")
                return false
            }
            wirelessStack = newStack
            pendingWirelessRestart = null
            wirelessAudioPacketsSeen = false
            _wirelessAudioStatus.value = if (newStack.bluetoothAudio)
                "Bluetooth selecionado; aguardando a fonte de áudio da central."
                else "Wi-Fi selecionado; aguardando áudio do iPhone."
            stack = null
            val created = CarPlaySessionCoordinator(
                stack = newStack,
                onState = ::onState,
                onDiagnostic = onDiagnostic,
                onFinished = { com.leaplink.app.session.ProjectionArbiter.release(reservation) },
            ).also { this.coordinator = it }
            created.start().also { started ->
                if (!started) created.releaseIfIdle()
            }
        }
    }

    /**
     * Cabo chegou com o sem fio ainda montando (sem imagem): o cabo assume. Para o sem
     * fio e espera o desmonte até [timeoutMs]. `true` se parou algo. Bloqueia.
     */
    fun yieldWirelessForCable(timeoutMs: Long): Boolean {
        val current = synchronized(lock) {
            if (stack != null || wirelessStack == null) return false
            val state = _state.value
            if (state is CarPlaySessionState.Active && state.media == CarPlayMediaProgress.PROJECTING) return false
            pendingWirelessRestart = null
            coordinator
        } ?: return false
        if (!current.isRunning) return false
        onDiagnostic("carplay auto: cabo chegou com o sem fio montando; o cabo assume")
        current.stop()
        val stopped = current.awaitStopped(timeoutMs)
        synchronized(lock) {
            stoppedCleanWhilePresent = false
            failuresThisPlug = 0
            notBeforeMs = 0L
        }
        onDiagnostic("carplay auto: sem fio parado=$stopped")
        return true
    }

    /** A sessão atual (ou a última) é a do sem fio. */
    val isWirelessSession: Boolean get() = synchronized(lock) { stack == null && wirelessStack != null }

    val usesBluetoothAudio: Boolean
        get() = synchronized(lock) { stack == null && wirelessStack?.bluetoothAudio == true }

    internal val mediaPath: com.leaplink.app.media.LeapOsMediaPolicy.Path
        get() = synchronized(lock) {
            com.leaplink.app.media.LeapOsMediaPolicy.path(
                wireless = stack == null && wirelessStack != null,
                bluetoothAudio = wirelessStack?.bluetoothAudio == true)
        }

    internal fun inputSessionToken(): Any? = synchronized(lock) { liveSession() }

    /**
     * Pausa a música do iPhone com a tecla PAUSE (não alterna), para a prioridade da
     * música da projeção ([com.leaplink.app.audio.MediaPriority]). `false` sem sessão.
     */
    fun pauseMedia(reason: String): Boolean {
        if (!CarPlayUiState.isProjecting(_state.value)) return false
        val target = liveSession() ?: return false
        runCatching {
            commandExecutor.execute {
                if (liveSession() === target) runCatching { target.sendMediaKey(CarPlayKeys.PAUSE) }
            }
        }.onFailure { return false }
        onDiagnostic("carplay media pause reason=$reason transport=${if (isWirelessSession) "wcp" else "usb"}")
        return true
    }

    /** O sem fio está projetando agora? */
    val wirelessProjecting: Boolean
        get() = synchronized(lock) { stack == null && wirelessStack != null } &&
            (_state.value as? CarPlaySessionState.Active)?.media == CarPlayMediaProgress.PROJECTING

    /** Preserve the stack's bounded Bluetooth-to-Wi-Fi handoff even before first video. */
    val wirelessHandoffInProgress: Boolean
        get() = synchronized(lock) { wirelessStack?.wifiHandoffInProgress == true }

    // A varredura chama a cada segundo: a recusa só vai ao registro quando muda.
    private var lastCableRefusal: String? = null

    private fun refuseCable(reason: String): Boolean {
        if (reason != lastCableRefusal) {
            lastCableRefusal = reason
            onDiagnostic("carplay: iPhone no cabo não montado: $reason")
        }
        return false
    }

    /** O iPhone saiu do barramento (ou nunca esteve): os freios voltam a zero. */
    fun onIphoneAbsent() {
        synchronized(lock) {
            lastCableRefusal = null
            failuresThisPlug = 0
            stoppedCleanWhilePresent = false
            notBeforeMs = 0L
        }
    }

    /** Resultado da tela de consentimento de VPN que a UI abriu. */
    fun onVpnConsentResult(granted: Boolean) {
        _vpnConsent.value = null
        val device = synchronized(lock) { lastDevice } ?: return
        if (!granted) {
            onDiagnostic("carplay: consentimento de VPN recusado")
            synchronized(lock) { stoppedCleanWhilePresent = true }
            lastStatus("CarPlay: sem a autorização de conexão o CarPlay não abre — toque no iPhone na lista para pedir de novo")
            return
        }
        onIphonePresent(device, userRequested = true, onStatus = lastStatus)
    }

    /**
     * Com o áudio principal na central, o iPhone ignora o play pelo HID do AirPlay
     * (teste103 a 105): o play vai pelo controle remoto do iAP2, que segue para o app que
     * tocou por último. No resto, o HID do AirPlay, como sempre.
     */
    private fun sendMedia(session: CarPlayWiredStack.Session, index: Int) {
        val remote = com.leaplink.app.transport.usb.carplay.iap2.Iap2MediaRemote
        if (index == CarPlayKeys.PLAY &&
            remote.mainAudioEntity == com.leaplink.app.transport.usb.carplay.airplay.AirPlayAudioRoute.ENTITY_ACCESSORY) {
            val link = remote.press(remote.PLAY)
            onDiagnostic("carplay play com o áudio na central: controle remoto iAP2 " +
                (link?.let { "enviado link=$it" } ?: "indisponível; usando o HID do AirPlay"))
            if (link != null) return
        }
        session.sendMediaKey(index)
    }

    /** O índice do HID de mídia: play/pausa escolhido pelo estado do iPhone; ver [CarPlayKeys.resolvePlayPause]. */
    private fun mediaIndexFor(action: CarPlayKeys.Action, status: Int?): Int = when {
        action !is CarPlayKeys.Action.Media -> 0
        action.index == CarPlayKeys.PLAY_PAUSE -> CarPlayKeys.resolvePlayPause(status)
        else -> action.index
    }

    /** Para o log: o estado do iPhone e o comando que saiu, só no play/pausa. */
    private fun mediaDetail(action: CarPlayKeys.Action, status: Int?, mediaIndex: Int): String =
        if (action is CarPlayKeys.Action.Media && action.index == CarPlayKeys.PLAY_PAUSE) {
            " playbackStatus=${status ?: "unknown"} sent=" + when (mediaIndex) {
                CarPlayKeys.PLAY -> "play"
                CarPlayKeys.PAUSE -> "pause"
                else -> "toggle"
            }
        } else ""

    /**
     * Tecla física com o CarPlay projetando. `true` se a tecla é dele (consumida,
     * inclusive o ACTION_UP); `false` deixa seguir para o Android Auto ou o sistema.
     */
    fun onKeyEvent(event: android.view.KeyEvent): Boolean {
        if (!CarPlayUiState.isProjecting(_state.value)) return false
        val action = CarPlayKeys.actionFor(event.keyCode) ?: return false
        if (event.action != android.view.KeyEvent.ACTION_DOWN && event.action != android.view.KeyEvent.ACTION_UP) return false
        val target = liveSession() ?: return false
        // O HID manda "aperta e solta" num só gesto: só o primeiro DOWN dispara.
        if (event.action != android.view.KeyEvent.ACTION_DOWN || event.repeatCount > 0) return true
        val status = CarPlayNowPlaying.playbackStatus
        val mediaIndex = mediaIndexFor(action, status)
        runCatching {
            commandExecutor.execute {
                if (!CarPlayUiState.isProjecting(_state.value) || liveSession() !== target) return@execute
                val session = target
                runCatching {
                    when (action) {
                        is CarPlayKeys.Action.Media -> sendMedia(session, mediaIndex)
                        CarPlayKeys.Action.Siri -> session.invokeSiri()
                    }
                }
            }
        }
        onDiagnostic("carplay key source=activity keycode=${event.keyCode} -> $action${mediaDetail(action, status, mediaIndex)} " +
            "atNs=${System.nanoTime()} transport=${if (wirelessProjecting) "wcp" else "usb"}")
        return true
    }

    /**
     * Um comando de mídia que não veio como `KeyEvent` da Activity — a `MediaSession`
     * do sistema (volante com o app em segundo plano, painel da LeapOS). `true` se o
     * CarPlay está projetando e a tecla é dele.
     */
    fun sendKeyCode(keyCode: Int, source: String = "external"): Boolean {
        if (!CarPlayUiState.isProjecting(_state.value)) return false
        val action = CarPlayKeys.actionFor(keyCode) ?: return false
        val target = liveSession() ?: return false
        val status = CarPlayNowPlaying.playbackStatus
        val mediaIndex = mediaIndexFor(action, status)
        runCatching {
            commandExecutor.execute {
                if (!CarPlayUiState.isProjecting(_state.value) || liveSession() !== target) return@execute
                val session = target
                runCatching {
                    when (action) {
                        is CarPlayKeys.Action.Media -> sendMedia(session, mediaIndex)
                        CarPlayKeys.Action.Siri -> session.invokeSiri()
                    }
                }
            }
        }
        onDiagnostic("carplay media command source=$source keycode=$keyCode -> $action${mediaDetail(action, status, mediaIndex)} " +
            "atNs=${System.nanoTime()} transport=${if (wirelessProjecting) "wcp" else "usb"}")
        return true
    }

    /**
     * "Reconectar" com o CarPlay na tela: derruba e monta de novo, sem esperar o
     * cabo sair. Não bloqueia.
     */
    fun restart() {
        if (requestWirelessRestart("user_reconnect", audioChangeOnly = false)) return
        val current = synchronized(lock) {
            restartRequested = true
            failuresThisPlug = 0
            stoppedCleanWhilePresent = false
            notBeforeMs = System.currentTimeMillis() + RESTART_DELAY_MS
            coordinator
        }
        current?.stop()
    }

    /** Called after the preference commits. Never reconnect USB or another phone. */
    fun applyWirelessAudioPreference(): Boolean = requestWirelessRestart("audio_toggle", audioChangeOnly = true)

    /** Buffered audio is negotiated at session setup, for the current cable or wireless phone. */
    fun applyBufferedAudioPreference(): Boolean = restartForPreference("main_buffered_toggle", "buffered audio")

    /** O HEVC mudou: o anúncio só vale numa sessão nova, então reconecta a atual. */
    fun applyVideoCodecPreference(): Boolean = restartForPreference("hevc_toggle", "video codec")

    /** Resolução, FPS ou vídeo suave mudaram: o /info e a sessão de vídeo só leem numa sessão nova. */
    fun applyVideoFormatPreference(): Boolean = restartForPreference("video_format", "video format")

    /** O ALAC mudou: o anúncio de áudio só vale numa sessão nova. */
    fun applyAlacPreference(): Boolean = restartForPreference("alac_toggle", "audio codec")

    private fun restartForPreference(reason: String, label: String): Boolean {
        if (requestWirelessRestart(reason, audioChangeOnly = false)) return true
        val current = synchronized(lock) {
            val wired = coordinator?.takeIf { stack != null && it.isRunning } ?: return false
            restartRequested = true
            failuresThisPlug = 0
            stoppedCleanWhilePresent = false
            notBeforeMs = System.currentTimeMillis() + RESTART_DELAY_MS
            wired
        }
        onDiagnostic("carplay $label preference changed; restarting wired session")
        current.stop()
        return true
    }

    private fun requestWirelessRestart(reason: String, audioChangeOnly: Boolean): Boolean {
        val request = synchronized(lock) {
            val wireless = wirelessStack ?: return false
            val current = coordinator ?: return false
            val previous = pendingWirelessRestart
            if (stack != null || (!current.isRunning && previous == null)) return false
            val enabled = com.leaplink.app.transport.usb.carplay.wireless.CarPlayWirelessPreferences(appContext).bluetoothAudio
            if (audioChangeOnly && previous == null && enabled == wireless.bluetoothAudio) return false
            WirelessRestart(current, previous?.address ?: wireless.selectedPhoneAddress,
                previous?.status ?: lastStatus, reason).also {
                pendingWirelessRestart = it
                _wirelessAudioStatus.value = "Reconectando o CarPlay para aplicar a rota de áudio…"
            }
        }
        onDiagnostic("wcp audio reconnect requested reason=$reason preferenceOnly=false")
        restartExecutor.execute {
            try {
                if (synchronized(lock) { pendingWirelessRestart !== request }) return@execute
                request.owner.stop()
                if (!request.owner.awaitStopped(8_000)) {
                    synchronized(lock) {
                        if (pendingWirelessRestart === request) {
                            pendingWirelessRestart = null
                            _wirelessAudioStatus.value = "A sessão anterior ainda não encerrou. Reconecte para aplicar o áudio."
                        }
                    }
                    onDiagnostic("wcp audio reconnect failed reason=teardown_timeout")
                    return@execute
                }
                Thread.sleep(RESTART_DELAY_MS) // IO worker; allows the phone to retire the old session.
                if (synchronized(lock) { pendingWirelessRestart !== request }) return@execute
                val started = startWirelessInternal(request.status, request.address,
                    com.leaplink.app.diagnostics.WirelessConnectionTrace("wcp_${request.reason}"), request)
                onDiagnostic("wcp audio reconnect start=$started reason=${request.reason}")
            } catch (error: Exception) {
                if (error is InterruptedException) Thread.currentThread().interrupt()
                onDiagnostic("wcp audio reconnect failed failureClass=${error.javaClass.simpleName}")
            } finally {
                synchronized(lock) {
                    if (pendingWirelessRestart === request) {
                        pendingWirelessRestart = null
                        _wirelessAudioStatus.value = "Não foi possível reconectar. Toque em Conectar para tentar novamente."
                    }
                }
            }
        }
        return true
    }

    private fun onWirelessAudioEvent(sender: CarPlayWirelessStack, event: WirelessAudioRouteEvent) {
        synchronized(lock) {
            if (wirelessStack !== sender || stack != null || pendingWirelessRestart != null) return
            when (event) {
                WirelessAudioRouteEvent.MEDIA_SESSION_STARTED -> {
                    wirelessAudioPacketsSeen = false
                    _wirelessAudioStatus.value = if (sender.bluetoothAudio)
                        "Bluetooth selecionado; aguardando a fonte de áudio da central."
                        else "Wi-Fi selecionado; aguardando áudio do iPhone."
                }
                WirelessAudioRouteEvent.FIRST_PACKET -> {
                    wirelessAudioPacketsSeen = true
                    _wirelessAudioStatus.value = "Áudio recebido pelo Wi-Fi do CarPlay."
                }
                WirelessAudioRouteEvent.SETUP_OPENED, WirelessAudioRouteEvent.WAITING_FOR_AUDIO -> {
                    if (wirelessAudioPacketsSeen) return@synchronized
                    _wirelessAudioStatus.value = if (event == WirelessAudioRouteEvent.SETUP_OPENED)
                        "Fluxo de áudio Wi-Fi aberto; aguardando os pacotes."
                        else "Wi-Fi selecionado; o iPhone ainda não enviou áudio ao CarPlay."
                }
            }
        }
        onDiagnostic("wcp audio route event=$event requested=${if (sender.bluetoothAudio) "native_bt" else "airplay"}")
    }

    internal fun onNativeAudioSourceObserved(path: com.leaplink.app.media.LeapOsMediaPolicy.Path,
        type: Int?, playing: Boolean?) {
        synchronized(lock) {
            if (!isWirelessSession || mediaPath != path || coordinator?.isRunning != true || pendingWirelessRestart != null) return
            if (type == 2 && playing == true) {
                _wirelessAudioStatus.value = when {
                    usesBluetoothAudio -> "Bluetooth: reprodução informada pela central."
                    wirelessAudioPacketsSeen -> "Áudio Wi-Fi recebido; a central também informa Bluetooth ativo."
                    else -> "Wi-Fi selecionado, mas a central ainda informa áudio Bluetooth."
                }
            } else if (usesBluetoothAudio) {
                _wirelessAudioStatus.value = "Bluetooth selecionado; reprodução ainda não confirmada pela central."
            } else {
                _wirelessAudioStatus.value = if (wirelessAudioPacketsSeen) "Áudio recebido pelo Wi-Fi do CarPlay."
                    else "Wi-Fi selecionado; aguardando áudio do iPhone."
            }
        }
    }

    /** Encerra a sessão (troca de protocolo, app saindo). Não bloqueia; ver [stopAndAwait]. */
    fun stop() {
        val current = synchronized(lock) {
            pendingWirelessRestart = null
            // Parar o sem fio não freia o cabo: o iPhone plugado depois monta (teste57).
            if (stack != null) stoppedCleanWhilePresent = true
            coordinator
        }
        current?.stop()
    }

    private fun isProjectingOrActive(): Boolean = _state.value is CarPlaySessionState.Active

    @android.annotation.SuppressLint("MissingPermission") // Optional name lookup is contained by runCatching.
    private fun onState(next: CarPlaySessionState) {
        _state.value = next
        val trackOwnershipChanged = synchronized(lock) {
            val owned = stack == null && wirelessStack != null && wirelessStack?.bluetoothAudio != true && CarPlayUiState.isProjecting(next)
            if (owned == wirelessTrackControlOwned) null else owned.also { wirelessTrackControlOwned = it }
        }
        trackOwnershipChanged?.let { owned ->
            onDiagnostic("carplay wheel track control=${if (owned) "acquired" else "released"} " +
                "transport=wcp keys=next,previous nativeBluetoothBlocked=false")
        }
        if (next is CarPlaySessionState.Active && next.media == CarPlayMediaProgress.PROJECTING) {
            val wireless = synchronized(lock) { if (stack == null) wirelessStack else null }
            com.leaplink.app.session.AutoConnect.recordProjecting(
                appContext,
                if (wireless != null) com.leaplink.app.session.AutoConnect.TRANSPORT_WIRELESS
                else com.leaplink.app.session.AutoConnect.TRANSPORT_USB,
                wireless?.iphoneAddress,
            )
            wireless?.iphoneAddress?.let { address ->
                val name = runCatching { appContext.getSystemService(android.bluetooth.BluetoothManager::class.java)
                    ?.adapter?.getRemoteDevice(address)?.name }.getOrNull().orEmpty()
                runCatching { com.leaplink.app.data.WirelessPhonesStore.get(appContext).record(address, name,
                    com.leaplink.app.protocol.ProtocolKind.CARPLAY) }
                    .onFailure { onDiagnostic("wireless history failed=${it.javaClass.simpleName}") }
            }
        }
        val status = synchronized(lock) {
            // Falha ou parada do sem fio não freia o cabo: os freios são do cabo plugado.
            val wirelessSession = stack == null && wirelessStack != null
            if (wirelessSession && (next is CarPlaySessionState.Failed || next == CarPlaySessionState.Stopped)) {
                restartRequested = false
                if (pendingWirelessRestart == null)
                    _wirelessAudioStatus.value = "CarPlay encerrado; nenhuma rota de áudio ativa no LeapLink."
                return@synchronized lastStatus
            }
            when (next) {
                is CarPlaySessionState.Failed -> {
                    if (next.failureClass == "UserDeniedPairing") {
                        // O usuario recusou "Confiar" no iPhone: insistir sozinho so
                        // repete o prompt. Para limpo e pede uma acao explicita.
                        stoppedCleanWhilePresent = true
                        lastStatus("CarPlay: toque em \"Confiar\" no iPhone e selecione o LeapLink na lista")
                    } else {
                        failuresThisPlug++
                        notBeforeMs = System.currentTimeMillis() + RETRY_COOLDOWN_MS
                    }
                }
                // Parada pedida pelo "reconectar" não conta como parada limpa: a
                // próxima varredura monta de novo.
                CarPlaySessionState.Stopped ->
                    if (restartRequested) restartRequested = false else stoppedCleanWhilePresent = true
                CarPlaySessionState.AwaitingVpnConsent -> _vpnConsent.value = CarPlayVpnService.prepare(appContext)
                is CarPlaySessionState.Active -> if (next.media == CarPlayMediaProgress.PROJECTING) failuresThisPlug = 0
                else -> Unit
            }
            lastStatus
        }
        if (next is CarPlaySessionState.Active) scheduleNightMode()
        val retrying = synchronized(lock) { failuresThisPlug <= MAX_AUTO_RETRIES }
        statusText(next, retrying)?.let(status)
    }

    private fun statusText(state: CarPlaySessionState, retrying: Boolean): String? = when (state) {
        CarPlaySessionState.Starting -> "CarPlay: conectando ao iPhone…"
        CarPlaySessionState.AwaitingVpnConsent -> "CarPlay: autorize a conexão do CarPlay na tela da central"
        is CarPlaySessionState.Blocked -> state.reason
        is CarPlaySessionState.Active -> when (state.media) {
            CarPlayMediaProgress.CONTROL_ONLY -> "CarPlay: aguardando o iPhone abrir a projeção…"
            CarPlayMediaProgress.AIRPLAY_PAIRED, CarPlayMediaProgress.MEDIA_NEGOTIATED -> "CarPlay: abrindo a imagem…"
            CarPlayMediaProgress.PROJECTING -> "CarPlay"
            CarPlayMediaProgress.RECONNECTING -> "Tentando reconectar…"
        }
        is CarPlaySessionState.Failed -> if (retrying) {
            "CarPlay: a conexão caiu (${state.stage.name.lowercase()}) — tentando de novo"
        } else {
            "CarPlay: não foi possível conectar — tire e ponha o cabo, ou toque no iPhone na lista"
        }
        CarPlaySessionState.Stopped -> "CarPlay encerrado"
        CarPlaySessionState.Idle -> null
    }

    companion object {
        private const val TAG = "CarPlayController"

        /** Tentativas automáticas depois de uma falha, por plugada. */
        const val MAX_AUTO_RETRIES = 2

        /** Espera entre o "reconectar" e a nova montagem: o fechamento corre antes. */
        const val RESTART_DELAY_MS = 1_000L

        /** Pausa entre uma falha e a próxima tentativa automática. */
        const val RETRY_COOLDOWN_MS = 3_000L

        /**
         * Carência da permissão implícita do iPhone antes de abrir o diálogo. Maior que
         * a do AA (1,5 s): no C10 o intent de attach do iPhone chegou 2,6 s e 4,7 s
         * depois da enumeração (10/10, 12:51 e 12:53), e com 1,5 s o app pedia na mão,
         * a cada plugada, o que o sistema ia conceder sozinho logo depois.
         */
        private const val IMPLICIT_PERMISSION_GRACE_MS = 5_000L
    }
}
